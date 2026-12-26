package cz.humblej.squares.ui;

import cz.humblej.squares.auth.RecoveryResult;
import org.junit.Test;
import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class RecoveryPanelTest {
    private static final UUID PLAYER = UUID.fromString("12345678-9abc-4def-8123-456789abcdef");
    private static final UUID DEVICE = UUID.fromString("abcdef01-2345-4678-9abc-def012345678");

    @Test
    public void clipboardAndFallback() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            AtomicReference<String> clipboard = new AtomicReference<>();
            RecoveryPanel panel = new RecoveryPanel(PLAYER, DEVICE, false, null, value -> {
                if (!clipboard.compareAndSet(null, value)) {
                    throw new IllegalStateException();
                }
            });
            panel.copy.doClick(0);
            assertEquals(DEVICE.toString(), clipboard.get());
            assertEquals(RecoveryPanel.text("COPIED"), panel.feedback.getText());
            panel.copy.doClick(0);
            assertEquals(RecoveryPanel.text("SELECT"), panel.feedback.getText());
            assertEquals(DEVICE.toString(), panel.installation.getSelectedText());
        });
    }

    @Test
    public void safeDefaultAndEscape() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            RecoveryPanel panel = new RecoveryPanel(PLAYER, DEVICE, true, null, null);
            JRootPane root = new JRootPane();
            root.setContentPane(panel);
            int[] cancelled = {0};
            panel.bindConfirmation(root, () -> fail("Unexpected acceptance"), () -> cancelled[0]++);
            assertSame(panel.cancel, root.getDefaultButton());
            root.getDefaultButton().doClick(0);
            Object key = root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).get(KeyStroke.getKeyStroke("ESCAPE"));
            root.getActionMap().get(key).actionPerformed(null);
            panel.cancel.doClick(0);
            panel.confirmationWindow().windowClosing(null);
            assertEquals(4, cancelled[0]);
        });
    }

    @Test
    public void renderBothLanguagesAndScales() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Messages.Language original = Messages.language();
            try {
                for (String lang : new String[]{"cs", "en"}) {
                    Messages.useLanguageForTests(lang.equals("cs") ? Messages.Language.CZECH : Messages.Language.ENGLISH);
                    for (RecoveryResult result : RecoveryResult.values()) {
                        assertFalse(RecoveryPanel.text(result.name()).trim().isEmpty());
                    }
                    for (int scale : new int[]{100, 150}) {
                        for (String state : new String[]{"login", "finished"}) {
                            Runnable action = state.equals("login") ? () -> {} : null;
                            JPanel notice = OnlineAccountDialog.recoveryNotice(action == null ? "FINISHED" : "LOGIN_REQUIRED",
                                    null, action, action, () -> {});
                            notice.setBorder(BorderFactory.createEmptyBorder(14, 14, 14, 14));
                            notice.setSize(notice.getPreferredSize());
                            layout(notice);
                            check(notice);
                            render(notice, scale, lang + "-" + scale + "-" + state);
                        }
                        for (String state : new String[]{"revoked", "confirm", "storage"}) {
                            String warning = state.equals("storage") ? RecoveryPanel.text("STORAGE_ERROR")
                                    + "\n" + Messages.text("SYNC_REVOCATION_SAVE_FAILED") : null;
                            RecoveryPanel panel = new RecoveryPanel(PLAYER, DEVICE, state.equals("confirm"), warning, id -> {});
                            panel.setBorder(BorderFactory.createEmptyBorder(14, 14, 14, 14));
                            Dimension size = panel.getPreferredSize();
                            panel.setSize(Math.min(80000 / scale, size.width), Math.min(54000 / scale, size.height));
                            layout(panel);
                            check(panel);
                            String name = lang + "-" + scale + "-" + state;
                            render(panel, scale, name);
                            JScrollBar bar = panel.scroll.getVerticalScrollBar();
                            if (bar.isVisible()) {
                                bar.setValue(bar.getMaximum());
                                render(panel, scale, name + "-bottom");
                            }
                        }
                    }
                }
            } finally {
                Messages.useLanguageForTests(original);
            }
        });
    }

    private static void layout(Container c) {
        c.doLayout();
        for (Component child : c.getComponents()) {
            if (child instanceof Container) {
                layout((Container) child);
            }
        }
    }

    private static void check(Container c) {
        for (Component child : c.getComponents()) {
            if (child instanceof JTextField || child instanceof JButton || child instanceof JLabel) {
                assertTrue(child.getClass().getName(), child.getWidth() >= child.getPreferredSize().width);
                assertTrue(child.getHeight() >= child.getPreferredSize().height);
            }
            if (child instanceof JTextArea) {
                JTextArea area = (JTextArea) child;
                assertTrue(area.getLineWrap());
                assertTrue(area.getHeight() >= area.getUI().getPreferredSize(area).height);
            }
            if (child instanceof Container && !(child instanceof JScrollBar)) {
                check((Container) child);
            }
        }
    }

    private static void render(JPanel panel, int percent, String name) {
        double scale = percent / 100.0;
        BufferedImage image = new BufferedImage((int) Math.ceil(panel.getWidth() * scale),
                (int) Math.ceil(panel.getHeight() * scale), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.scale(scale, scale);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            panel.printAll(g);
            File dir = new File("target/recovery-previews");
            dir.mkdirs();
            ImageIO.write(image, "png", new File(dir, name + ".png"));
        } catch (IOException error) {
            throw new AssertionError(error);
        } finally {
            g.dispose();
        }
    }
}
