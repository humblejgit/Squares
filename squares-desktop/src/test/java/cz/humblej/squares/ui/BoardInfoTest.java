package cz.humblej.squares.ui;

import org.junit.Test;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.text.Utilities;
import java.awt.*;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class BoardInfoTest {
    private static final String WIDE = "WWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWW";
    private static final String CZECH = "Žluťoučký kůň úpěl ďábelské ódy Řehoř ě";

    private static SquaresPanel board(int n) {
        SquaresPanel p = new SquaresPanel(n, n);
        p.setClockEnabled(false);
        return p;
    }

    private static JScrollPane scroll(SquaresPanel p) {
        for (Component child : p.getComponents()) {
            if (child instanceof JScrollPane) return (JScrollPane) child;
        }
        throw new AssertionError();
    }

    private static JTextArea area(SquaresPanel p) {
        return (JTextArea) scroll(p).getViewport().getView();
    }

    private static void layout(Container c) {
        c.doLayout();
        for (Component child : c.getComponents()) {
            if (child instanceof Container) layout((Container) child);
        }
    }

    private static BufferedImage render(SquaresPanel p) {
        layout(p);
        BufferedImage image = new BufferedImage(p.getWidth(), p.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        p.printAll(g);
        g.dispose();
        return image;
    }

    private static void verify(SquaresPanel p, String text, String name) {
        try {
            BufferedImage image = render(p);
            JScrollPane pane = scroll(p);
            JTextArea a = area(p);
            assertEquals(text, a.getText());
            assertFalse(name, pane.getHorizontalScrollBar().isVisible());
            assertFalse(name, pane.getVerticalScrollBar().isVisible());
            Rectangle view = pane.getViewport().getViewRect();
            assertEquals(0, view.y);
            assertEquals(0, view.x);
            int gridBottom = 90 + p.boardRows() * 48;
            assertTrue(pane.getY() > gridBottom + 2);
            assertTrue(pane.getY() + pane.getHeight() <= p.getHeight());
            assertEquals(24, pane.getX());
            assertEquals(p.getWidth() - 24, pane.getX() + pane.getWidth());
            int lines = 0;
            for (int i = 0; i < text.length();) {
                int end = Utilities.getRowEnd(a, i);
                assertTrue(end >= i);
                Rectangle start = a.modelToView(i);
                Rectangle last = a.modelToView(end);
                assertTrue(name + last, last.y + last.height <= view.height);
                assertTrue(last.x <= view.width);
                int ink = 0;
                for (int y = start.y; y < start.y + start.height; y++) {
                    for (int x = 0; x < view.width; x++) {
                        if (image.getRGB(pane.getX() + x, pane.getY() + y) != a.getBackground().getRGB()) ink++;
                    }
                }
                assertTrue(name + " empty row " + i, ink > 0);
                assertFalse(end < text.length() && Character.isHighSurrogate(text.charAt(end)));
                lines++;
                i = end + 1;
            }
            // Compare every row with the same view painted without the viewport clip.
            BufferedImage full = new BufferedImage(view.width + 32, view.height + 64, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = full.createGraphics();
            g.setColor(a.getBackground());
            g.fillRect(0, 0, full.getWidth(), full.getHeight());
            a.printAll(g);
            g.dispose();
            for (int y = 0; y < full.getHeight(); y++) {
                for (int x = 0; x < full.getWidth(); x++) {
                    if (full.getRGB(x, y) != a.getBackground().getRGB()) {
                        assertTrue(view.contains(x, y));
                        assertEquals(full.getRGB(x, y), image.getRGB(pane.getX() + x, pane.getY() + y));
                    }
                }
            }
            Rectangle end = a.modelToView(text.length());
            assertTrue(end.y + end.height <= view.height && end.x <= view.width);
            assertTrue(a.modelToView(text.length() - 1).x < view.width);
            File dir = new File("target/board-previews");
            dir.mkdirs();
            ImageIO.write(image, "png", new File(dir, name + ".png"));
            System.out.println(name + " " + p.getWidth() + "x" + p.getHeight() + " rows=" + lines
                    + " view=" + view.width + "x" + view.height + " last=" + end);
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
    }

    @Test public void allBoardsAndLongNames() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Messages.Language old = Messages.language();
            try {
                for (String lang : new String[]{"cs", "en"}) {
                    Messages.useLanguageForTests(lang.equals("cs") ? Messages.Language.CZECH : Messages.Language.ENGLISH);
                    for (int scale : new int[]{100, 125, 150}) {
                        for (int n = 5; n <= 10; n++) {
                            SquaresPanel p = board(n);
                            area(p).setFont(area(p).getFont().deriveFont(13f * scale / 100));
                            String id = lang + "-" + n + "-font" + scale + "-after";
                            String text = Messages.localInfo(n, n, "mango", Messages.text("PLAYER_GUEST"));
                            p.setNetworkInfo(text);
                            p.setSize(p.getPreferredSize());
                            verify(p, text, id);
                            if (n == 5) {
                                text = Messages.localInfo(n, n, WIDE, CZECH);
                                p.setNetworkInfo(text);
                                p.setSize(p.getPreferredSize());
                                verify(p, text, id + "-long");
                            }
                        }
                    }
                }
            } finally {
                Messages.useLanguageForTests(old);
            }
        });
    }

    @Test public void limitedHeightAndWidthChanges() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            SquaresPanel p = board(5);
            p.setSize(p.getPreferredSize());
            String text = Messages.localInfo(5, 5, WIDE + WIDE + WIDE, CZECH + " \uD83D\uDE03");
            p.setNetworkInfo(text);
            render(p);
            JScrollBar bar = scroll(p).getVerticalScrollBar();
            assertTrue(bar.isVisible());
            bar.setValue(bar.getMaximum());
            assertTrue(scroll(p).getViewport().getViewPosition().y > 0);
            assertEquals(area(p).getHeight(), scroll(p).getViewport().getViewRect().getMaxY(), 0);
            bar.setValue(0);
            p.setSize(p.getPreferredSize());
            verify(p, text, "narrow-unicode");
            p.setSize(520, p.getPreferredSize().height);
            verify(p, text, "wide-unicode");
            p.setNetworkInfo("OK");
            p.setSize(288, 426);
            verify(p, "OK", "short");
        });
    }

    @Test public void boardGeometryAndRestart() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            boolean sound = SoundPlayer.isEnabled();
            SoundPlayer.setEnabled(false);
            try {
                checkGeometry(board(5));
            } finally {
                SoundPlayer.setEnabled(sound);
            }
        });
    }

    private static void checkGeometry(SquaresPanel p) {
        List<String> moves = new ArrayList<>();
        p.setMoveHandler((h, r, c) -> moves.add(h + ":" + r + ":" + c));
        for (int n : new int[]{5, 10, 5}) {
            p.resizeBoard(n, n);
            p.setNetworkInfo(Messages.localInfo(n, n, WIDE, CZECH));
            p.setSize(p.getPreferredSize());
            BufferedImage img = render(p);
            JButton restart = (JButton) p.getComponent(0);
            assertEquals(24 + n * 24, restart.getX() + restart.getWidth() / 2);
            assertTrue(restart.getY() + restart.getHeight() < 60);
            assertEquals(new Color(228, 80, 58).getRGB(), img.getRGB(35, 40));
            assertEquals(new Color(52, 116, 224).getRGB(), img.getRGB(24 + 48 * n - 10, 40));
            for (int x : new int[]{64, 24 + n * 24, 24 + n * 48 - 40}) {
                int ink = 0;
                for (int y = 62; y < 77; y++) for (int i = x - 18; i <= x + 18; i++) {
                    if (img.getRGB(i, y) != p.getBackground().getRGB()) ink++;
                }
                assertTrue(ink > 0);
            }
            for (int[] pos : new int[][]{{0,1},{n-1,n-1},{2,2}}) {
                int c = pos[0], r = pos[1];
                click(p, 24 + 48*c + 24, 90 + 48*r);
                assertEquals("true:" + r + ":" + c, moves.remove(0));
                click(p, 24 + 48*r, 90 + 48*c + 24);
                assertEquals("false:" + c + ":" + r, moves.remove(0));
            }
            click(p, 24, 114);
            click(p, 48, 90);
            assertTrue(moves.isEmpty());
            String before = p.networkInfo();
            p.resetGame();
            assertEquals(before, p.networkInfo());
        }
    }

    private static void click(SquaresPanel p, int x, int y) {
        p.dispatchEvent(new MouseEvent(p, MouseEvent.MOUSE_PRESSED, 0, 0, x, y, 1, false));
    }

    @Test public void computerAndChat() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            SquaresPanel p = board(5);
            String cpu = Messages.computerInfo(5, 5, WIDE, Messages.DIFFICULTY_HARD);
            p.setNetworkInfo(cpu);
            p.setSize(p.getPreferredSize());
            verify(p, cpu, "cpu");
            JPanel content = new JPanel(new BorderLayout(10, 0));
            ChatPanel chat = new ChatPanel("Chat", Color.RED, Color.BLUE, s -> fail());
            content.add(chat, BorderLayout.EAST);
            content.add(p, BorderLayout.CENTER);
            for (String address : new String[]{Messages.hostInfo("192.0.2.1", 5555, 5, 5),
                    Messages.clientInfo("example.invalid", 5555, 5, 5)}) {
                String text = address + "\n" + Messages.networkPlayersStatus(WIDE, CZECH);
                p.setNetworkInfo(text);
                content.setSize(content.getPreferredSize());
                layout(content);
                assertEquals(p.getWidth() + 10, chat.getX());
                verify(p, text, "network-" + address.length());
            }
        });
    }
}
