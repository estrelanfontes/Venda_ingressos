package ingressos.ui;

import ingressos.modelo.NegocioException;
import ingressos.simulacao.Benchmark;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.text.NumberFormat;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Aba "Benchmark" da janela principal: compara as versões Locks e Akka variando o número de threads.
 *
 * <p>Toda a medição está em {@link Benchmark}; esta classe só cuida da tela: formulário, progresso,
 * cancelamento, tabela, gráficos e exportação. O benchmark roda numa {@link SwingWorker} (a janela
 * continua responsiva) e usa repositórios próprios e isolados, então os eventos e vendas que o usuário
 * vê nas outras abas não são afetados.
 */
@SuppressWarnings("serial")
public final class PainelBenchmark extends JPanel {

    private static final Locale PT_BR = Locale.forLanguageTag("pt-BR");

    private final JTextField campoOps = new JTextField(String.valueOf(Benchmark.Config.PADRAO.totalOps()), 8);
    private final JTextField campoRep = new JTextField(String.valueOf(Benchmark.Config.PADRAO.repeticoes()), 3);
    private final JTextField campoAquec = new JTextField(String.valueOf(Benchmark.Config.PADRAO.aquecimento()), 3);
    private final JTextField campoThreads = new JTextField("1,2,4,8", 10);
    private final JTextField campoCusto = new JTextField(String.valueOf(Benchmark.Config.PADRAO.custoUs()), 4);

    private final JButton bExecutar = new JButton("Executar benchmark");
    private final JButton bCancelar = new JButton("Cancelar");
    private final JButton bExportar = new JButton("Exportar…");
    private final JProgressBar barra = new JProgressBar(0, 100);
    private final JLabel status = new JLabel("Pronto. Configure e clique em Executar.");

    private final ModeloResultados modelo = new ModeloResultados();
    private final PainelGrafico graficoTempo = new PainelGrafico();
    private final PainelGrafico graficoSpeedup = new PainelGrafico();
    private final JTabbedPane abas = new JTabbedPane();
    private final JLabel notas = new JLabel();

    private final AtomicBoolean ocupado;
    private final Runnable aoIniciar;
    private final Runnable aoTerminar;
    private final Consumer<String> logger;

    private final AtomicBoolean cancelar = new AtomicBoolean(false);
    private Benchmark.Resultado ultimo;

    /**
     * @param ocupado    sinalizador compartilhado com a aba Simulação: só uma carga pesada por vez,
     *                   senão uma mede a outra
     * @param aoIniciar  chamado ao começar (a janela pausa o auto-refresh da tabela, para não gerar ruído)
     * @param aoTerminar chamado ao terminar, com sucesso, cancelamento ou erro
     * @param logger     recebe uma linha para a aba Log
     */
    public PainelBenchmark(AtomicBoolean ocupado, Runnable aoIniciar, Runnable aoTerminar, Consumer<String> logger) {
        super(new BorderLayout(6, 6));
        this.ocupado = ocupado;
        this.aoIniciar = aoIniciar;
        this.aoTerminar = aoTerminar;
        this.logger = logger;
        setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

        add(montarTopo(), BorderLayout.NORTH);
        add(montarCentro(), BorderLayout.CENTER);

        bCancelar.setEnabled(false);
        bExportar.setEnabled(false);
        bExecutar.addActionListener(e -> executar());
        bCancelar.addActionListener(e -> {
            cancelar.set(true);
            bCancelar.setEnabled(false);
            status.setText("Cancelando… (a execução em andamento termina primeiro)");
        });
        bExportar.addActionListener(e -> exportar());
        mostrarNotas(null);
    }

    // ------------------------------------------------------------- construção da tela

    private JComponent montarTopo() {
        campoOps.setToolTipText("Total de operações (buscar, comprar, cancelar, listar), dividido entre as threads. Fixo: só o nº de threads varia.");
        campoRep.setToolTipText("Execuções medidas por configuração; a média e o desvio usam só estas (mínimo 2).");
        campoAquec.setToolTipText("Execuções iniciais descartadas, para o JIT da JVM otimizar o código antes de medir.");
        campoThreads.setToolTipText("Números de threads a testar, separados por vírgula. O primeiro é a base do speedup: T(base)/T(N).");
        campoCusto.setToolTipText("Microssegundos de CPU gastos pelo cliente em cada operação, fora da seção crítica "
                + "(ex.: validar um pagamento). 0 = só sincronização pura, onde quase nada escala.");

        JPanel linha1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        linha1.add(new JLabel("Operações totais:"));
        linha1.add(campoOps);
        linha1.add(new JLabel("Repetições:"));
        linha1.add(campoRep);
        linha1.add(new JLabel("Aquecimento:"));
        linha1.add(campoAquec);
        linha1.add(new JLabel("Threads:"));
        linha1.add(campoThreads);
        linha1.add(new JLabel("Custo/op (µs):"));
        linha1.add(campoCusto);

        barra.setStringPainted(true);
        barra.setPreferredSize(new Dimension(320, 22));
        JPanel linha2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        linha2.add(bExecutar);
        linha2.add(bCancelar);
        linha2.add(bExportar);
        linha2.add(barra);
        linha2.add(status);

        JPanel topo = new JPanel();
        topo.setLayout(new BoxLayout(topo, BoxLayout.Y_AXIS));
        topo.add(linha1);
        topo.add(linha2);
        return topo;
    }

    private JComponent montarCentro() {
        JTable tabela = new JTable(modelo);
        tabela.setRowHeight(24);
        tabela.setFillsViewportHeight(true);
        tabela.getTableHeader().setReorderingAllowed(false);
        DefaultCentralizado.aplicar(tabela);

        JPanel resultados = new JPanel(new BorderLayout(6, 6));
        resultados.add(new JScrollPane(tabela), BorderLayout.CENTER);
        notas.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
        resultados.add(notas, BorderLayout.SOUTH);

        abas.addTab("Resultados", resultados);
        abas.addTab("Tempo × threads", graficoTempo);
        abas.addTab("Speedup × threads", graficoSpeedup);
        return abas;
    }

    // ------------------------------------------------------------- execução

    private void executar() {
        final Benchmark.Config cfg;
        try {
            cfg = new Benchmark.Config(
                    Integer.parseInt(campoOps.getText().trim()),
                    Benchmark.Config.lerThreads(campoThreads.getText()),
                    Integer.parseInt(campoAquec.getText().trim()),
                    Integer.parseInt(campoRep.getText().trim()),
                    Benchmark.Config.PADRAO.seed(),
                    Integer.parseInt(campoCusto.getText().trim())).validada();
        } catch (NumberFormatException ex) {
            aviso("Valor numérico inválido. Use apenas números inteiros.");
            return;
        } catch (NegocioException ex) {
            aviso(ex.getMessage());
            return;
        }
        if (!ocupado.compareAndSet(false, true)) {
            aviso("Já existe uma simulação ou um benchmark em execução. Aguarde terminar.");
            return;
        }

        cancelar.set(false);
        aoIniciar.run();
        definirExecutando(true);
        barra.setValue(0);
        barra.setString("0%");
        status.setText("Iniciando… (" + cfg.totalExecucoes() + " execuções)");
        logger.accept("Benchmark iniciado: " + cfg.totalOps() + " operações, threads "
                + java.util.Arrays.toString(cfg.threads()) + ", custo " + cfg.custoUs() + " us/op.");

        new SwingWorker<Benchmark.Resultado, Void>() {
            @Override
            protected Benchmark.Resultado doInBackground() throws Exception {
                return Benchmark.executar(cfg,
                        (feitas, total, desc) -> SwingUtilities.invokeLater(() -> mostrarProgresso(feitas, total, desc)),
                        cancelar::get);
            }

            @Override
            protected void done() {
                try {
                    mostrarResultado(get());
                } catch (ExecutionException ex) {
                    Throwable causa = ex.getCause();
                    if (causa instanceof CancellationException) {
                        status.setText("Cancelado.");
                        logger.accept("Benchmark cancelado.");
                    } else {
                        status.setText("Erro no benchmark.");
                        logger.accept("Erro no benchmark: " + causa);
                        JOptionPane.showMessageDialog(PainelBenchmark.this, "Erro no benchmark: " + causa,
                                "Erro", JOptionPane.ERROR_MESSAGE);
                    }
                    barra.setValue(0);
                    barra.setString("");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    definirExecutando(false);
                    ocupado.set(false);
                    aoTerminar.run();
                }
            }
        }.execute();
    }

    private void mostrarProgresso(int feitas, int total, String descricao) {
        int pct = total == 0 ? 0 : (int) Math.round(100.0 * feitas / total);
        barra.setValue(pct);
        barra.setString(pct + "%");
        status.setText(descricao);
    }

    private void mostrarResultado(Benchmark.Resultado r) {
        ultimo = r;
        modelo.setResultado(r);
        graficoTempo.definir((w, h) -> Benchmark.graficoTempo(r, w, h));
        graficoSpeedup.definir((w, h) -> Benchmark.graficoSpeedup(r, w, h));
        mostrarNotas(r);
        barra.setValue(100);
        barra.setString("100%");
        status.setText(String.format(PT_BR, "Concluído em %.1f s.", r.duracaoMs() / 1000.0));
        bExportar.setEnabled(true);
        abas.setSelectedIndex(0);
        logger.accept(String.format(PT_BR, "Benchmark concluído em %.1f s.", r.duracaoMs() / 1000.0));
    }

    private void definirExecutando(boolean executando) {
        bExecutar.setEnabled(!executando);
        bCancelar.setEnabled(executando);
        bExportar.setEnabled(!executando && ultimo != null);
        for (JTextField c : new JTextField[] {campoOps, campoRep, campoAquec, campoThreads, campoCusto}) {
            c.setEnabled(!executando);
        }
    }

    private void exportar() {
        if (ultimo == null) return;
        JFileChooser fc = new JFileChooser(new File("."));
        fc.setDialogTitle("Escolha a pasta onde gravar o CSV e os gráficos (PNG)");
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setSelectedFile(new File("resultados"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path pasta = fc.getSelectedFile().toPath();
        try {
            Benchmark.exportar(ultimo, pasta);
            logger.accept("Benchmark exportado para " + pasta.toAbsolutePath());
            JOptionPane.showMessageDialog(this,
                    "Gravados em " + pasta.toAbsolutePath() + ":\nbenchmark.csv, benchmark_tempo.png, benchmark_speedup.png",
                    "Exportado", JOptionPane.INFORMATION_MESSAGE);
        } catch (IOException ex) {
            aviso("Não foi possível gravar: " + ex.getMessage());
        }
    }

    private void aviso(String mensagem) {
        JOptionPane.showMessageDialog(this, mensagem, "Benchmark", JOptionPane.WARNING_MESSAGE);
    }

    private void mostrarNotas(Benchmark.Resultado r) {
        String base = "<b>Speedup</b> = T(" + (r == null ? "base" : String.valueOf(r.config().threads()[0]))
                + ") / T(N) da <i>própria</i> versão; para comparar uma versão com a outra, use a coluna "
                + "<b>Akka / Locks</b> (abaixo de 1 = Akka mais rápido).<br>"
                + "O benchmark usa repositórios próprios e isolados: seus eventos e vendas não são alterados.";
        if (r == null) {
            notas.setText("<html>" + base + "<br>Cada versão é medida várias vezes; as primeiras execuções (aquecimento da JVM) "
                    + "são descartadas e a tabela mostra média e desvio-padrão.</html>");
        } else {
            notas.setText(String.format(PT_BR, "<html>%s<br>Este computador tem <b>%d</b> núcleo(s): o speedup dificilmente passa desse valor.</html>",
                    base, r.nucleos()));
        }
    }

    // ------------------------------------------------------------- tabela

    private static final class ModeloResultados extends AbstractTableModel {
        private final String[] colunas = {"Threads", "Locks (ms)", "± Locks", "Speedup Locks",
                "Akka (ms)", "± Akka", "Speedup Akka", "Akka / Locks"};
        private final NumberFormat um = NumberFormat.getNumberInstance(PT_BR);
        private final NumberFormat dois = NumberFormat.getNumberInstance(PT_BR);
        private Benchmark.Resultado r;

        ModeloResultados() {
            um.setMinimumFractionDigits(1);
            um.setMaximumFractionDigits(1);
            dois.setMinimumFractionDigits(2);
            dois.setMaximumFractionDigits(2);
        }

        void setResultado(Benchmark.Resultado novo) {
            this.r = novo;
            fireTableDataChanged();
        }

        @Override public int getRowCount() { return r == null ? 0 : r.config().threads().length; }
        @Override public int getColumnCount() { return colunas.length; }
        @Override public String getColumnName(int c) { return colunas[c]; }
        @Override public boolean isCellEditable(int row, int c) { return false; }

        @Override
        public Object getValueAt(int row, int c) {
            Benchmark.Ponto l = r.serie("Locks").pontos().get(row);
            Benchmark.Ponto a = r.serie("Akka").pontos().get(row);
            return switch (c) {
                case 0 -> l.threads();
                case 1 -> um.format(l.tempoMs().media());
                case 2 -> um.format(l.tempoMs().desvio());
                case 3 -> dois.format(l.speedup()) + "×";
                case 4 -> um.format(a.tempoMs().media());
                case 5 -> um.format(a.tempoMs().desvio());
                case 6 -> dois.format(a.speedup()) + "×";
                case 7 -> dois.format(a.tempoMs().media() / l.tempoMs().media());
                default -> "";
            };
        }
    }

    /** Centraliza o conteúdo das células. */
    private static final class DefaultCentralizado {
        static void aplicar(JTable t) {
            var render = new javax.swing.table.DefaultTableCellRenderer();
            render.setHorizontalAlignment(SwingConstants.CENTER);
            t.setDefaultRenderer(Object.class, render);
            t.setDefaultRenderer(Integer.class, render);
        }
    }

    // ------------------------------------------------------------- gráfico

    /** Mostra o gráfico gerado por {@link Benchmark}, redesenhando no tamanho atual do painel. */
    private static final class PainelGrafico extends JPanel {
        private BiFunction<Integer, Integer, BufferedImage> gerador;
        private BufferedImage cache;
        private int largura = -1, altura = -1;

        PainelGrafico() {
            setBackground(Color.WHITE);
            setPreferredSize(new Dimension(800, 450));
        }

        void definir(BiFunction<Integer, Integer, BufferedImage> novo) {
            this.gerador = novo;
            this.cache = null;
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            if (gerador == null) {
                g.setColor(Color.GRAY);
                String msg = "Execute o benchmark para ver o gráfico.";
                g.drawString(msg, (getWidth() - g.getFontMetrics().stringWidth(msg)) / 2, getHeight() / 2);
                return;
            }
            if (cache == null || getWidth() != largura || getHeight() != altura) {
                largura = getWidth();
                altura = getHeight();
                cache = gerador.apply(largura, altura);
            }
            g.drawImage(cache, 0, 0, null);
        }
    }
}
