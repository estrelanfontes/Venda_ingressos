package ingressos.simulacao;

import ingressos.modelo.EventoDados;
import ingressos.modelo.NegocioException;
import ingressos.modelo.Venda;
import ingressos.persistencia.ArmazenamentoCsv;
import ingressos.servico.IngressoService;
import ingressos.servico.Repositorio;
import ingressos.servico.RepositorioAkka;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Benchmark comparativo: versão com locks ({@link IngressoService}) x versão com atores
 * ({@link RepositorioAkka}), variando o número de threads.
 *
 * <p>Esta classe é o <b>núcleo</b>: não tem tela nem menu. A interface gráfica
 * ({@code ui.PainelBenchmark}) e o menu de console ({@code Main}) chamam {@link #executar}, recebem o
 * {@link Resultado} e o mostram como quiserem ({@link #imprimir}, {@link #graficoTempo}, {@link #exportar}).
 *
 * <h2>Método</h2>
 * <ul>
 *   <li><b>Trabalho total fixo</b> ({@code totalOps}): com N threads, cada uma executa
 *       {@code totalOps / N} operações. Assim T(1) / T(N) é o speedup (escalabilidade forte).</li>
 *   <li><b>Cronômetro</b>: {@link System#nanoTime()}, só em volta da parte paralela (largada das
 *       threads até o último {@code join}). Criar repositório, popular eventos, conferir resultado
 *       e apagar arquivos ficam FORA da medição.</li>
 *   <li><b>JIT</b>: cada configuração roda {@code aquecimento + repeticoes} vezes; as primeiras
 *       {@code aquecimento} são descartadas. Média e desvio-padrão amostral usam só as demais.</li>
 *   <li><b>Justiça</b>: cada execução usa um repositório novo e isolado (os dados reais do programa
 *       nunca são tocados); as duas versões se alternam dentro de cada rodada, com a ordem invertida
 *       a cada rodada.</li>
 *   <li><b>Validade</b>: depois de cada execução confere-se que vendidos = comprados - cancelados
 *       e que nenhuma thread falhou; senão o benchmark aborta.</li>
 * </ul>
 */
public final class Benchmark {

    private Benchmark() { }

    private static final int EVENTOS = 5;

    // ----------------------------------------------------------------- configuração e resultados

    /**
     * @param custoUs microssegundos de CPU gastos pelo cliente antes de cada operação, FORA da seção crítica
     *                (simula, por exemplo, validar um pagamento). 0 = só sincronização pura.
     */
    public record Config(int totalOps, int[] threads, int aquecimento, int repeticoes, long seed, int custoUs) {

        public static final Config PADRAO = new Config(20_000, new int[] {1, 2, 4, 8}, 2, 5, 42L, 50);

        /** Lança {@link NegocioException} com mensagem legível se algum valor for inválido. */
        public Config validada() {
            if (totalOps < 1_000) throw new NegocioException("Operações totais deve ser pelo menos 1000.");
            if (totalOps > 5_000_000) throw new NegocioException("Operações totais: máximo de 5.000.000.");
            if (repeticoes < 2) throw new NegocioException("Repetições medidas deve ser pelo menos 2 (para calcular o desvio).");
            if (aquecimento < 0) throw new NegocioException("Aquecimento não pode ser negativo.");
            if (custoUs < 0) throw new NegocioException("Custo por operação não pode ser negativo.");
            if (threads == null || threads.length == 0) throw new NegocioException("Informe ao menos um número de threads.");
            if (Arrays.stream(threads).anyMatch(n -> n < 1 || n > 256)) {
                throw new NegocioException("O número de threads deve estar entre 1 e 256.");
            }
            int[] ordenadas = Arrays.stream(threads).distinct().sorted().toArray();
            return new Config(totalOps, ordenadas, aquecimento, repeticoes, seed, custoUs);
        }

        /** Converte "1, 2, 4, 8" em {1,2,4,8}. */
        public static int[] lerThreads(String texto) {
            try {
                return Arrays.stream(texto.split("[,;\\s]+")).filter(s -> !s.isBlank())
                        .mapToInt(s -> Integer.parseInt(s.trim())).toArray();
            } catch (NumberFormatException e) {
                throw new NegocioException("Lista de threads inválida: use números separados por vírgula (ex.: 1,2,4,8).");
            }
        }

        /** Quantidade total de execuções que o benchmark fará (usada para a barra de progresso). */
        public int totalExecucoes() {
            return threads.length * (aquecimento + repeticoes) * VERSOES.size();
        }
    }

    public record Estat(double media, double desvio) {
        static Estat de(List<Double> v) {
            double m = v.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double d = v.size() < 2 ? 0
                    : Math.sqrt(v.stream().mapToDouble(x -> (x - m) * (x - m)).sum() / (v.size() - 1));
            return new Estat(m, d);
        }
    }

    /** Resultado de uma versão com um certo número de threads. */
    public record Ponto(int threads, Estat tempoMs, double speedup, double speedupDesvio,
                        double eficiencia, int amostras) {}

    public record Serie(String nome, List<Ponto> pontos) {}

    /** Tudo o que a interface precisa para mostrar: configuração usada, as séries e a duração total. */
    public record Resultado(Config config, List<Serie> series, long duracaoMs, int nucleos) {
        public Serie serie(String nome) {
            return series.stream().filter(s -> s.nome().equals(nome)).findFirst().orElseThrow();
        }
    }

    /** Recebe o andamento: {@code feitas} de {@code total} execuções, com uma descrição legível. */
    @FunctionalInterface
    public interface Progresso {
        void atualizar(int feitas, int total, String descricao);
    }

    /** Como criar e encerrar cada versão. */
    private record Versao(String nome, java.util.function.Function<ArmazenamentoCsv, Repositorio> criar,
                          Consumer<Repositorio> encerrar) {}

    private static final List<Versao> VERSOES = List.of(
            new Versao("Locks", IngressoService::new, r -> { }),
            new Versao("Akka", RepositorioAkka::new, r -> ((RepositorioAkka) r).encerrar()));

    // ----------------------------------------------------------------- execução

    /**
     * Executa o benchmark (bloqueante: chame de uma thread de fundo, nunca da thread da interface).
     *
     * @param progresso  notificado a cada execução concluída (pode ser null)
     * @param cancelado  consultado entre execuções; se devolver true, lança {@link CancellationException}
     *                   (a execução em andamento termina antes de o cancelamento ser percebido)
     */
    public static Resultado executar(Config entrada, Progresso progresso, BooleanSupplier cancelado) throws Exception {
        Config cfg = entrada.validada();
        long inicio = System.nanoTime();
        int total = cfg.totalExecucoes();
        int feitas = 0;

        // tempos[versão][índice da configuração] = amostras em ms (sem as de aquecimento)
        List<List<List<Double>>> tempos = new ArrayList<>();
        for (int v = 0; v < VERSOES.size(); v++) {
            List<List<Double>> porConfig = new ArrayList<>();
            for (int i = 0; i < cfg.threads().length; i++) porConfig.add(new ArrayList<>());
            tempos.add(porConfig);
        }

        for (int c = 0; c < cfg.threads().length; c++) {
            int n = cfg.threads()[c];
            int rodadas = cfg.aquecimento() + cfg.repeticoes();
            for (int rodada = 0; rodada < rodadas; rodada++) {
                boolean medida = rodada >= cfg.aquecimento();
                for (int k = 0; k < VERSOES.size(); k++) {
                    if (cancelado != null && cancelado.getAsBoolean()) throw new CancellationException("Benchmark cancelado.");
                    int v = (rodada % 2 == 0) ? k : VERSOES.size() - 1 - k; // alterna a ordem
                    if (progresso != null) {
                        progresso.atualizar(feitas, total, String.format(Locale.ROOT, "%s · %d thread(s) · %s %d/%d",
                                VERSOES.get(v).nome(), n, medida ? "medição" : "aquecimento", rodada + 1, rodadas));
                    }
                    System.gc(); // reduz a chance de uma coleta cair no meio da medição seguinte
                    double ms = medirUmaVez(VERSOES.get(v), n, cfg) / 1_000_000.0;
                    if (medida) tempos.get(v).get(c).add(ms);
                    feitas++;
                }
            }
        }
        if (progresso != null) progresso.atualizar(total, total, "Concluído");

        List<Serie> series = new ArrayList<>();
        for (int v = 0; v < VERSOES.size(); v++) {
            Estat base = Estat.de(tempos.get(v).get(0));
            List<Ponto> pontos = new ArrayList<>();
            for (int c = 0; c < cfg.threads().length; c++) {
                int n = cfg.threads()[c];
                Estat e = Estat.de(tempos.get(v).get(c));
                double s = base.media() / e.media();
                // o ponto-base é T(base)/T(base) = 1 exato; para os demais, propagação de erro de um quociente
                double ds = c == 0 ? 0 : s * Math.sqrt(Math.pow(base.desvio() / base.media(), 2) + Math.pow(e.desvio() / e.media(), 2));
                double eficiencia = s / ((double) n / cfg.threads()[0]);
                pontos.add(new Ponto(n, e, s, ds, eficiencia, tempos.get(v).get(c).size()));
            }
            series.add(new Serie(VERSOES.get(v).nome(), pontos));
        }
        return new Resultado(cfg, series, (System.nanoTime() - inicio) / 1_000_000, Runtime.getRuntime().availableProcessors());
    }

    /** Uma execução completa; devolve o tempo da parte paralela em nanossegundos. */
    private static long medirUmaVez(Versao versao, int nThreads, Config cfg) throws Exception {
        Path pasta = Files.createTempDirectory("bench-ingressos");
        Repositorio repo = versao.criar().apply(new ArmazenamentoCsv(pasta.resolve("ingressos.csv")));
        try {
            // ---- preparação (fora da medição)
            int capacidade = Math.max(1_000, cfg.totalOps() * 4); // ninguém esgota: mede só sincronização
            long[] ids = new long[EVENTOS];
            for (int i = 0; i < EVENTOS; i++) {
                ids[i] = repo.adicionarEvento("Evento Bench " + (i + 1), "Arena " + (i + 1),
                        BigDecimal.valueOf(50L * (i + 1)), capacidade).id();
            }

            long[] comprados = new long[nThreads];
            long[] cancelados = new long[nThreads];
            long[] sumidouro = new long[nThreads]; // impede o JIT de descartar as leituras
            AtomicReference<Throwable> falha = new AtomicReference<>();
            CountDownLatch prontos = new CountDownLatch(nThreads);
            CountDownLatch largada = new CountDownLatch(1);
            Thread[] ts = new Thread[nThreads];
            final long custoNs = cfg.custoUs() * 1_000L;

            for (int u = 0; u < nThreads; u++) {
                final int uid = u;
                final int ops = cfg.totalOps() / nThreads + (u < cfg.totalOps() % nThreads ? 1 : 0);
                ts[u] = new Thread(() -> {
                    try {
                        Random rnd = new Random(cfg.seed() + uid);
                        Deque<Venda> minhas = new ArrayDeque<>();
                        long comp = 0, canc = 0, sink = 0;
                        prontos.countDown();
                        largada.await();
                        for (int i = 0; i < ops; i++) {
                            if (custoNs > 0) gastarCpu(custoNs); // trabalho do cliente (ex.: validar pagamento), paralelizável
                            int s = rnd.nextInt(100);
                            if (s < 30) {
                                sink += repo.buscarPorNome("Evento Bench " + (1 + rnd.nextInt(EVENTOS))).size();
                            } else if (s < 80) {
                                int qtd = 1 + rnd.nextInt(4);
                                minhas.addLast(repo.comprar(ids[rnd.nextInt(EVENTOS)], "usuario-" + uid, qtd));
                                comp += qtd;
                            } else if (s < 95) {
                                Venda v = minhas.pollFirst();
                                if (v != null) {
                                    repo.cancelarCompra(v.eventoId(), v.id());
                                    canc += v.quantidade();
                                }
                            } else {
                                sink += repo.listar().size();
                            }
                        }
                        comprados[uid] = comp;
                        cancelados[uid] = canc;
                        sumidouro[uid] = sink;
                    } catch (Throwable t) {
                        falha.compareAndSet(null, t);
                    }
                }, "bench-" + uid);
                ts[u].setDaemon(true);
                ts[u].start();
            }

            prontos.await();
            long t0 = System.nanoTime();   // ---- início da parte medida
            largada.countDown();
            for (Thread t : ts) t.join();
            long dt = System.nanoTime() - t0; // ---- fim da parte medida

            // ---- conferência (fora da medição)
            if (falha.get() != null) {
                throw new IllegalStateException("Thread falhou durante o benchmark (" + versao.nome() + ")", falha.get());
            }
            long vendidos = repo.exportar().stream().mapToLong(EventoDados::vendidos).sum();
            long esperado = Arrays.stream(comprados).sum() - Arrays.stream(cancelados).sum();
            if (vendidos != esperado) {
                throw new IllegalStateException("Resultado inválido (" + versao.nome() + "): vendidos=" + vendidos
                        + " esperado=" + esperado);
            }
            return dt;
        } finally {
            versao.encerrar().accept(repo);
            apagar(pasta);
        }
    }

    // ----------------------------------------------------------------- apresentação

    /** Tabelas em texto (console). */
    public static void imprimir(Resultado r, PrintStream out) {
        Config cfg = r.config();
        out.printf(Locale.ROOT, "%n%d operações | custo %d us/op | %d aquecimento(s) descartado(s) + %d medição(ões) | %d núcleo(s) | duração %.1f s%n",
                cfg.totalOps(), cfg.custoUs(), cfg.aquecimento(), cfg.repeticoes(), r.nucleos(), r.duracaoMs() / 1000.0);
        out.println();
        out.println("=== Tempo e speedup por versão (speedup = T(" + cfg.threads()[0] + ") / T(N), mesma versão) ===");
        out.printf(Locale.ROOT, "%-6s %8s %14s %12s %10s %12s%n",
                "Versão", "Threads", "Tempo (ms)", "Desvio (ms)", "Speedup", "Eficiência");
        for (Serie s : r.series()) {
            for (Ponto p : s.pontos()) {
                out.printf(Locale.ROOT, "%-6s %8d %14.1f %12.1f %10.2f %11.0f%%%n",
                        s.nome(), p.threads(), p.tempoMs().media(), p.tempoMs().desvio(), p.speedup(), p.eficiencia() * 100);
            }
        }
        out.println();
        out.println("=== Locks x Akka, mesmo número de threads (razão < 1 = Akka mais rápido) ===");
        out.printf(Locale.ROOT, "%8s %14s %14s %14s%n", "Threads", "Locks (ms)", "Akka (ms)", "Akka / Locks");
        Serie locks = r.serie("Locks"), akka = r.serie("Akka");
        for (int i = 0; i < locks.pontos().size(); i++) {
            double l = locks.pontos().get(i).tempoMs().media(), a = akka.pontos().get(i).tempoMs().media();
            out.printf(Locale.ROOT, "%8d %14.1f %14.1f %14.2f%n", locks.pontos().get(i).threads(), l, a, a / l);
        }
    }

    /** Gráfico "tempo x threads" (com barras de erro = desvio), no tamanho pedido. */
    public static BufferedImage graficoTempo(Resultado r, int largura, int altura) {
        List<Grafico.Linha> linhas = new ArrayList<>();
        for (int k = 0; k < r.series().size(); k++) {
            Serie s = r.series().get(k);
            linhas.add(new Grafico.Linha(s.nome(), k,
                    s.pontos().stream().mapToDouble(p -> p.tempoMs().media()).toArray(),
                    s.pontos().stream().mapToDouble(p -> p.tempoMs().desvio()).toArray(), false));
        }
        return Grafico.renderizar("Tempo de execução x número de threads", subtitulo(r.config()),
                "Tempo (ms) — menor é melhor", rotulos(r.config()), linhas, largura, altura);
    }

    /** Gráfico "speedup x threads", com a linha do speedup ideal (linear). */
    public static BufferedImage graficoSpeedup(Resultado r, int largura, int altura) {
        int base = r.config().threads()[0];
        List<Grafico.Linha> linhas = new ArrayList<>();
        for (int k = 0; k < r.series().size(); k++) {
            Serie s = r.series().get(k);
            linhas.add(new Grafico.Linha(s.nome(), k,
                    s.pontos().stream().mapToDouble(Ponto::speedup).toArray(),
                    s.pontos().stream().mapToDouble(Ponto::speedupDesvio).toArray(), false));
        }
        linhas.add(new Grafico.Linha("Ideal (linear)", 2,
                Arrays.stream(r.config().threads()).mapToDouble(n -> (double) n / base).toArray(), null, true));
        return Grafico.renderizar("Speedup x número de threads", subtitulo(r.config()),
                "Speedup T(" + base + ")/T(N) — maior é melhor", rotulos(r.config()), linhas, largura, altura);
    }

    /** Grava benchmark.csv, benchmark_tempo.png e benchmark_speedup.png em {@code pasta}. */
    public static void exportar(Resultado r, Path pasta) throws IOException {
        Files.createDirectories(pasta);
        List<String> linhas = new ArrayList<>();
        linhas.add("versao;threads;tempo_medio_ms;tempo_desvio_ms;speedup;speedup_desvio;eficiencia;amostras");
        for (Serie s : r.series()) {
            for (Ponto p : s.pontos()) {
                linhas.add(String.format(Locale.ROOT, "%s;%d;%.3f;%.3f;%.4f;%.4f;%.4f;%d", s.nome(), p.threads(),
                        p.tempoMs().media(), p.tempoMs().desvio(), p.speedup(), p.speedupDesvio(), p.eficiencia(), p.amostras()));
            }
        }
        Files.write(pasta.resolve("benchmark.csv"), linhas, StandardCharsets.UTF_8);
        Grafico.salvar(graficoTempo(r, 960, 600), pasta.resolve("benchmark_tempo.png"));
        Grafico.salvar(graficoSpeedup(r, 960, 600), pasta.resolve("benchmark_speedup.png"));
    }

    private static String subtitulo(Config c) {
        return String.format(Locale.ROOT,
                "%d operações no total, %d us de CPU/op fora da seção crítica; média ± desvio de %d execuções (+%d de aquecimento)",
                c.totalOps(), c.custoUs(), c.repeticoes(), c.aquecimento());
    }

    private static List<String> rotulos(Config c) {
        return Arrays.stream(c.threads()).mapToObj(String::valueOf).toList();
    }

    // ----------------------------------------------------------------- utilidades

    /** Espera ocupada (consome CPU de verdade, ao contrário de sleep) por 'nanos' nanossegundos. */
    private static void gastarCpu(long nanos) {
        long fim = System.nanoTime() + nanos;
        while (System.nanoTime() < fim) Thread.onSpinWait();
    }

    private static void apagar(Path pasta) {
        try (var arquivos = Files.walk(pasta)) {
            arquivos.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (Exception ignorada) {
            // limpeza best-effort
        }
    }
}
