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
                            scaleFonts(notice, scale);
                            notice.setSize(notice.getPreferredSize());
                            layout(notice);
                            check(notice);
                            render(notice, lang + "-" + scale + "-" + state);
                        }
                        for (String state : new String[]{"revoked", "confirm", "storage", "denied", "short", "reopened"}) {
                            String warning = state.equals("storage") ? RecoveryPanel.text("STORAGE_ERROR")
                                    + "\n" + Messages.text("SYNC_REVOCATION_SAVE_FAILED") : null;
                            if (state.equals("denied")) {
                                warning = RecoveryPanel.text("REVOKED") + "\n" + Messages.text("SYNC_REVOCATION_SAVE_FAILED");
                            }
                            boolean limited = state.equals("short");
                            boolean confirm = limited || state.equals("confirm") || state.equals("reopened");
                            RecoveryPanel panel = new RecoveryPanel(PLAYER, DEVICE, confirm, warning, id -> {});
                            scaleFonts(panel, scale);
                            panel.setBorder(BorderFactory.createEmptyBorder(14, 14, 14, 14));
                            Dimension size = panel.getPreferredSize();
                            panel.setSize(size.width, Math.min(limited ? 210 : 1040, size.height));
                            layout(panel);
                            check(panel);
                            String name = lang + "-" + scale + "-" + state;
                            render(panel, name);
                            JScrollBar bar = panel.scroll.getVerticalScrollBar();
                            JViewport view = panel.scroll.getViewport();
                            assertFalse(panel.scroll.getHorizontalScrollBar().isVisible());
                            assertEquals(view.getExtentSize().width, view.getViewSize().width);
                            assertEquals(limited, bar.isVisible());
                            int range = Math.max(0, bar.getMaximum() - bar.getVisibleAmount() - bar.getMinimum());
                            assertEquals(limited, range > 0);
                            assertEquals(range, panel.verticalOverflow());
                            assertEquals(range, view.getViewSize().height - view.getExtentSize().height);
                            assertTrue(panel.getVisibleRect().contains(SwingUtilities.convertRectangle(
                                    panel.proceed.getParent(), panel.proceed.getBounds(), panel)));
                            if (confirm) {
                                assertTrue(panel.getVisibleRect().contains(SwingUtilities.convertRectangle(
                                        panel.cancel.getParent(), panel.cancel.getBounds(), panel)));
                                Container body = (Container) view.getView();
                                assertEquals(PLAYER.toString(), ((JTextField) body.getComponent(3)).getText());
                                assertEquals(DEVICE.toString(), panel.installation.getText());
                            }
                            if (limited) {
                                bar.setValue(bar.getMaximum());
                                assertEquals(range, view.getViewPosition().y);
                                assertTrue(view.getViewRect().contains(panel.installation.getBounds()));
                                render(panel, name + "-bottom");
                                bar.setValue(0);
                                assertEquals(0, view.getViewPosition().y);
                            }
                        }
                    }
                }
            } finally {
                Messages.useLanguageForTests(original);
            }
        });
    }

    @Test
    public void recoversOnlyMissingViewportHeight() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            RecoveryPanel panel = new RecoveryPanel(PLAYER, DEVICE, true, null, null);
            Dimension size = panel.getPreferredSize();
            panel.setSize(size.width, size.height - 7);
            layout(panel);
            assertEquals(7, panel.verticalOverflow());
            panel.setSize(size.width, panel.getHeight() + panel.verticalOverflow());
            layout(panel);
            assertEquals(0, panel.verticalOverflow());
            assertFalse(panel.scroll.getVerticalScrollBar().isVisible());
        });
    }

    @Test
    public void explicitConfirmationRunsOnce() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            RecoveryPanel panel = new RecoveryPanel(PLAYER, DEVICE, true, null, null);
            int[] accepted = {0};
            panel.bindConfirmation(new JRootPane(), () -> accepted[0]++, () -> fail("Unexpected dismissal"));
            panel.proceed.doClick(0);
            assertEquals(1, accepted[0]);
        });
    }

    private static void scaleFonts(Component component, int percent) {
        if (percent == 100) return;
        Font font = component.getFont();
        component.setFont(font.deriveFont(font.getSize2D() * percent / 100f));
        if (component instanceof Container) {
            for (Component child : ((Container) component).getComponents()) scaleFonts(child, percent);
        }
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

    private static void render(JPanel panel, String name) {
        BufferedImage image = new BufferedImage(panel.getWidth(), panel.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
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
