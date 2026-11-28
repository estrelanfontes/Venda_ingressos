# Venda de Ingressos (Java 17+)

Menu de console para gerenciar eventos e vender ingressos, com salvamento em arquivo e
simulação de N usuários simultâneos usando locks.

## Como usar

```bash
./compilar.sh                      # javac -> ./out
./executar.sh                      # menu interativo
./executar.sh --simular 50 300     # simulação direta: 50 usuários x 300 operações
./executar.sh --gui                # janela (use --akka para a versão com atores)
```

Em um terminal sem tela, acrescente `-Djava.awt.headless=true` ao comando `java` se a gravação de
gráficos (menu, opção 10) reclamar do display.

Os dados ficam em `dados/ingressos.csv` (carregado automaticamente na abertura).

## Benchmark (Locks x Akka)

Compara as duas versões variando o número de threads, com o mesmo trabalho total: tempo médio e
desvio, speedup T(1)/T(N) e razão Akka/Locks, com gráficos. Está na interface do programa, não é um
modo à parte:

- **Janela:** aba **Benchmark** (formulário, barra de progresso, cancelar, tabela, gráficos
  *Tempo × threads* e *Speedup × threads*, botão **Exportar…** para CSV e PNG).
- **Menu de console:** opção **10**.

Cada configuração roda `aquecimento + repetições` vezes e as primeiras (aquecimento do JIT) são
descartadas. O benchmark usa repositórios próprios e isolados: os eventos e vendas do programa não
são alterados. O campo *custo/op* simula trabalho do cliente fora da seção crítica; com 0, quase
nada escala (é só sincronização).

## Estrutura

```
src/ingressos/
  Main.java                          menu de console
  modelo/       Evento, Venda, EventoDados (snapshot imutável), exceções de negócio
  servico/      IngressoService        fachada thread-safe (locks do catálogo)
  persistencia/ ArmazenamentoCsv       salvar/carregar (escrita atômica)
  simulacao/    Simulador              N threads + verificação de invariantes
                Benchmark, Grafico     comparação Locks x Akka (núcleo, sem tela) e gráficos Java2D
  ui/           JanelaPrincipal        janela Swing (abas); PainelBenchmark = aba do benchmark
```

## Concorrência

| Nível | Lock | Protege | Quem usa |
|---|---|---|---|
| Catálogo | `ReentrantReadWriteLock` (justo) | estrutura do mapa de eventos | leitura: buscar, listar, comprar, cancelar, exportar; escrita: adicionar, remover, importar |
| Evento | `ReentrantLock` (um por evento) | estoque e vendas do evento | `reservar`, `cancelar`, `snapshot` |
| Arquivo | `ReentrantLock` | acesso ao arquivo | `salvar`, `carregar` |

Ordem de aquisição sempre **catálogo -> evento**; nunca o inverso (sem deadlock).
O I/O de disco acontece fora dos locks do domínio.
