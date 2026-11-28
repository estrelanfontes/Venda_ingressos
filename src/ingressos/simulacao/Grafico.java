package ingressos.simulacao;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Gráfico de linhas com barras de erro, desenhado com Java2D (sem bibliotecas externas).
 * Devolve uma {@link BufferedImage} no tamanho pedido: a interface gráfica a exibe na tela
 * (redesenhando quando a janela é redimensionada) e {@link #salvar} grava em PNG.
 * O eixo X é categórico (1, 2, 4, 8... threads, igualmente espaçados).
 */
public final class Grafico {
    private Grafico() { }

    /** Uma linha do gráfico. {@code erro} pode ser null; {@code tracejada} serve para a referência ideal. */
    public record Linha(String nome, int corIndice, double[] y, double[] erro, boolean tracejada) { }

    private static final Color[] CORES = {
            new Color(0x1F77B4), new Color(0xD62728), new Color(0x7F7F7F), new Color(0x2CA02C)
    };

    public static void salvar(BufferedImage imagem, Path arquivo) throws IOException {
        ImageIO.write(imagem, "png", arquivo.toFile());
    }

    public static BufferedImage renderizar(String titulo, String subtitulo, String eixoY, List<String> rotulosX,
                                           List<Linha> linhas, int w, int h) {
        w = Math.max(w, 360);
        h = Math.max(h, 260);
        // tudo é proporcional à largura: gráficos pequenos na tela ficam legíveis, os de 960 px têm tamanho cheio
        final float esc = Math.max(0.7f, Math.min(1f, w / 960f));
        final int esq = Math.round(90 * esc), dir = Math.round(40 * esc), topo = Math.round(90 * esc), base = Math.round(80 * esc);
        final int tTitulo = Math.round(22 * esc), tTexto = Math.round(13 * esc), tLegenda = Math.round(14 * esc);

        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, w, h);

            int x0 = esq, x1 = w - dir, y0 = h - base, y1 = topo; // y0 = eixo X (embaixo), y1 = topo da área

            // escala Y: de 0 até um "número redondo" acima do maior valor (incluindo a barra de erro)
            double max = 0;
            for (Linha l : linhas) {
                for (int i = 0; i < l.y().length; i++) {
                    max = Math.max(max, l.y()[i] + (l.erro() == null ? 0 : l.erro()[i]));
                }
            }
            if (max <= 0) max = 1;
            double passo = passoBonito(max);
            int divisoes = (int) Math.ceil(max / passo);
            double topoY = passo * divisoes;

            // título e subtítulo
            g.setColor(new Color(0x222222));
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, tTitulo));
            g.drawString(titulo, esq, Math.round(38 * esc));
            g.setColor(new Color(0x666666));
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, tTexto));
            g.drawString(ajustar(subtitulo, g.getFontMetrics(), x1 - esq), esq, Math.round(60 * esc));

            // grade horizontal e rótulos do eixo Y
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, tTexto));
            FontMetrics fm = g.getFontMetrics();
            for (int i = 0; i <= divisoes; i++) {
                double v = passo * i;
                int y = (int) Math.round(y0 - (v / topoY) * (y0 - y1));
                g.setColor(i == 0 ? new Color(0x888888) : new Color(0xE3E3E3));
                g.drawLine(x0, y, x1, y);
                g.setColor(new Color(0x444444));
                String r = formatar(v);
                g.drawString(r, x0 - 10 - fm.stringWidth(r), y + fm.getAscent() / 2 - 2);
            }

            // eixo X
            int n = rotulosX.size();
            for (int i = 0; i < n; i++) {
                int x = posX(i, n, x0, x1);
                g.setColor(new Color(0x888888));
                g.drawLine(x, y0, x, y0 + 5);
                g.setColor(new Color(0x444444));
                String r = rotulosX.get(i);
                g.drawString(r, x - fm.stringWidth(r) / 2, y0 + Math.round(22 * esc));
            }
            String eixoX = "Número de threads";
            g.drawString(eixoX, (x0 + x1) / 2 - fm.stringWidth(eixoX) / 2, h - Math.round(22 * esc));

            // título do eixo Y (girado)
            Graphics2D gr = (Graphics2D) g.create();
            gr.rotate(-Math.PI / 2);
            gr.setColor(new Color(0x444444));
            String eixoYAjustado = ajustar(eixoY, fm, y0 - y1);
            gr.drawString(eixoYAjustado, -((y0 + y1) / 2 + fm.stringWidth(eixoYAjustado) / 2), Math.round(24 * esc));
            gr.dispose();

            // linhas, barras de erro e marcadores
            int raio = Math.max(4, Math.round(5 * esc));
            for (Linha l : linhas) {
                Color cor = CORES[l.corIndice() % CORES.length];
                g.setColor(cor);
                g.setStroke(l.tracejada()
                        ? new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10f, new float[] {7f, 6f}, 0f)
                        : new BasicStroke(2.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                int px = 0, py = 0;
                for (int i = 0; i < l.y().length; i++) {
                    int x = posX(i, n, x0, x1);
                    int y = (int) Math.round(y0 - (l.y()[i] / topoY) * (y0 - y1));
                    if (i > 0) g.drawLine(px, py, x, y);
                    px = x;
                    py = y;
                }
                g.setStroke(new BasicStroke(1.8f));
                for (int i = 0; i < l.y().length; i++) {
                    int x = posX(i, n, x0, x1);
                    int y = (int) Math.round(y0 - (l.y()[i] / topoY) * (y0 - y1));
                    if (l.erro() != null && l.erro()[i] > 0) {
                        int ya = (int) Math.round(y0 - ((l.y()[i] + l.erro()[i]) / topoY) * (y0 - y1));
                        int yb = (int) Math.round(y0 - (Math.max(0, l.y()[i] - l.erro()[i]) / topoY) * (y0 - y1));
                        g.drawLine(x, ya, x, yb);
                        g.drawLine(x - raio, ya, x + raio, ya);
                        g.drawLine(x - raio, yb, x + raio, yb);
                    }
                    if (!l.tracejada()) {
                        g.setColor(Color.WHITE);
                        g.fillOval(x - raio, y - raio, 2 * raio, 2 * raio);
                        g.setColor(cor);
                        g.drawOval(x - raio, y - raio, 2 * raio, 2 * raio);
                    }
                }
            }

            // legenda em uma linha, no cabeçalho (não cobre nenhuma curva)
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, tLegenda));
            fm = g.getFontMetrics();
            int amostra = Math.round(28 * esc), folga = Math.round(10 * esc), entre = Math.round(26 * esc);
            int total = 0;
            for (Linha l : linhas) total += amostra + folga + fm.stringWidth(l.nome()) + entre;
            int lx = x1 - total + entre, ly = Math.round(34 * esc);
            for (Linha l : linhas) {
                Color cor = CORES[l.corIndice() % CORES.length];
                g.setColor(cor);
                g.setStroke(l.tracejada()
                        ? new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10f, new float[] {6f, 4f}, 0f)
                        : new BasicStroke(2.6f));
                g.drawLine(lx, ly - 5, lx + amostra, ly - 5);
                g.setColor(new Color(0x222222));
                g.drawString(l.nome(), lx + amostra + folga, ly);
                lx += amostra + folga + fm.stringWidth(l.nome()) + entre;
            }
        } finally {
            g.dispose();
        }
        return img;
    }

    private static int posX(int i, int n, int x0, int x1) {
        if (n == 1) return (x0 + x1) / 2;
        int margem = 50; // afasta o primeiro/último ponto das bordas
        return x0 + margem + (int) Math.round((double) i * (x1 - x0 - 2 * margem) / (n - 1));
    }

    /** Corta o texto com reticências se ele não couber na largura disponível. */
    private static String ajustar(String texto, FontMetrics fm, int largura) {
        if (fm.stringWidth(texto) <= largura) return texto;
        String t = texto;
        while (t.length() > 1 && fm.stringWidth(t + "…") > largura) t = t.substring(0, t.length() - 1);
        return t + "…";
    }

    /** 1, 2, 5 x 10^k, de modo que haja ~5 divisões. */
    private static double passoBonito(double max) {
        double bruto = max / 5.0;
        double mag = Math.pow(10, Math.floor(Math.log10(bruto)));
        double f = bruto / mag;
        double m = f <= 1 ? 1 : f <= 2 ? 2 : f <= 5 ? 5 : 10;
        return m * mag;
    }

    private static String formatar(double v) {
        return Math.abs(v - Math.rint(v)) < 1e-9 ? String.format(Locale.ROOT, "%.0f", v) : String.format(Locale.ROOT, "%.1f", v);
    }
}
