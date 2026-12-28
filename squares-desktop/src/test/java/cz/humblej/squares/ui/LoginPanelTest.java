package cz.humblej.squares.ui;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.imageio.ImageIO;
import javax.swing.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class LoginPanelTest {
    private static void edt(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<>(action, null);
        SwingUtilities.invokeLater(task);
        task.get(5, TimeUnit.SECONDS);
    }

    @Test public void closeDuringPreparationWins() throws Exception {
        edt(() -> {
            LoginPanel panel = new LoginPanel(p -> true, () -> {});
            panel.closing.windowClosing(null);
            assertFalse(panel.attempt.finish());
        });
    }

    @Test public void closeBeforeOpenNotificationWins() throws Exception {
        edt(() -> {
            LoginPanel panel = new LoginPanel(p -> false, () -> {});
            panel.closing.windowClosing(null);
            panel.attempt.browserOpened();
            assertFalse(panel.attempt.finish());
        });
    }

    @Test public void ownerDisposalDuringPreparationWins() throws Exception {
        edt(() -> {
            LoginPanel panel = new LoginPanel(p -> false, () -> {});
            panel.closing.windowClosed(null);
            panel.closing.windowClosed(null);
            assertFalse(panel.attempt.finish());
        });
    }

    @Test public void closeWhileWaitingAndAfterAcceptance() throws Exception {
        edt(() -> {
            LoginPanel first = new LoginPanel(p -> true, () -> {});
            first.attempt.browserOpened();
            first.closing.windowClosing(null);
            assertFalse(first.attempt.finish());
            LoginPanel next = new LoginPanel(p -> true, () -> {});
            assertTrue(next.attempt.finish());
            next.closing.windowClosing(null);
            next.closing.windowClosed(null);
            try {
                next.attempt.checkCancelled();
            } catch (Exception cancelled) {
                throw new AssertionError(cancelled);
            }
        });
    }

    @Test public void cancelledWhileWorkerStillCleaningUp() throws Exception {
        AtomicReference<LoginPanel> ref = new AtomicReference<>();
        edt(() -> {
            ref.set(new LoginPanel(p -> true, () -> {}));
            ref.get().attempt.browserOpened();
        });
        edt(() -> ref.get().cancel.doClick(0));
        edt(() -> {
            LoginPanel panel = ref.get();
            assertFalse(panel.cancel.isVisible());
            assertEquals(Messages.text("ONLINE_LOGIN_CANCELLED"), ((JTextArea) panel.getComponent(0)).getText());
        });
    }

    @Test public void buttonEscapeAndWindowCloseAreSingleUse() throws Exception {
        for (int action = 0; action < 3; action++) {
            AtomicReference<LoginPanel> ref = new AtomicReference<>();
            edt(() -> {
                LoginPanel panel = new LoginPanel(p -> true, () -> {});
                ref.set(panel);
                panel.cancel.doClick(0);
                assertFalse(panel.cancel.isEnabled());
                panel.attempt.browserOpened();
            });
            int choice = action;
            LoginPanel panel = ref.get();
            edt(() -> {
                assertTrue(panel.cancel.isEnabled() && panel.cancel.isVisible());
                assertTrue(panel.cancel.isFocusable() && panel.cancel.isFocusPainted());
                JRootPane root = new JRootPane();
                root.setContentPane(panel);
                assertNull(root.getDefaultButton());
                if (choice == 0) panel.cancel.doClick(0);
                if (choice == 1) {
                    Object key = panel.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).get(KeyStroke.getKeyStroke("ESCAPE"));
                    panel.getActionMap().get(key).actionPerformed(null);
                }
                if (choice == 2) panel.closing.windowClosing(null);
                assertFalse(panel.attempt.cancel());
                panel.cancel.doClick(0);
            });
            edt(() -> assertFalse(panel.cancel.isVisible()));
            try {
                panel.attempt.checkCancelled();
                fail();
            } catch (cz.humblej.identity.client.LoginAttempt.Cancelled expected) {
                assertFalse(panel.attempt.finish());
            }
        }
    }

    @Test public void cancelWhileWorkerHoldsMonitorAndRetryImmediately() throws Exception {
        Object monitor = new Object();
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicReference<LoginPanel> ref = new AtomicReference<>();
        edt(() -> ref.set(new LoginPanel(p -> true, waiting::countDown)));
        LoginPanel first = ref.get();
        FutureTask<Boolean> worker = new FutureTask<>(() -> {
            synchronized (monitor) {
                first.attempt.browserOpened();
                try {
                    first.attempt.timedOut(10000);
                    return false;
                } catch (cz.humblej.identity.client.LoginAttempt.Cancelled expected) {
                    return true;
                }
            }
        });
        new Thread(worker).start();
        assertTrue(waiting.await(5, TimeUnit.SECONDS));
        edt(() -> first.cancel.doClick(0));
        assertTrue(worker.get(3, TimeUnit.SECONDS));
        edt(() -> {
            LoginPanel second = new LoginPanel(p -> true, () -> {});
            second.attempt.browserOpened();
            first.closing.windowClosing(null);
            assertTrue(second.attempt.cancel());
        });
    }

    @Test public void stalePanelCannotReopenOrCancelReplacement() throws Exception {
        AtomicInteger paints = new AtomicInteger();
        AtomicReference<LoginPanel> next = new AtomicReference<>();
        edt(() -> {
            LoginPanel old = new LoginPanel(p -> false, paints::incrementAndGet);
            old.attempt.browserOpened();
            next.set(new LoginPanel(p -> true, () -> {}));
            next.get().attempt.browserOpened();
            old.closing.windowClosed(null);
        });
        edt(() -> {
            assertEquals(0, paints.get());
            assertTrue(next.get().attempt.isWaiting());
            assertTrue(next.get().attempt.finish());
            next.get().cancel.doClick(0);
        });
        edt(() -> assertFalse(next.get().cancel.isEnabled()));
        next.get().attempt.checkCancelled();
    }

    @Test public void queuedCancellationAfterGenerationChangeOnlyClosesOldDialog() throws Exception {
        Object original = new Object();
        AtomicReference<Object> generation = new AtomicReference<>(original);
        AtomicInteger disposed = new AtomicInteger();
        AtomicInteger painted = new AtomicInteger();
        edt(() -> {
            SwingUtilities.invokeLater(() -> LoginPanel.returnAfterCancel(original, generation.get(),
                    disposed::incrementAndGet, painted::incrementAndGet));
            generation.set(new Object()); // B
            generation.set(new Object()); // A again, with a different login
        });
        edt(() -> {
            assertEquals(1, disposed.get());
            assertEquals(0, painted.get());
            LoginPanel.returnAfterCancel(original, original, disposed::incrementAndGet, painted::incrementAndGet);
            assertEquals(1, painted.get());
        });
    }

    @Test public void localizedWaitingAndReturnActions() throws Exception {
        Messages.Language original = Messages.language();
        try {
            for (String lang : new String[]{"cs", "en"}) {
                AtomicReference<LoginPanel> ref = new AtomicReference<>();
                edt(() -> {
                    Messages.useLanguageForTests(lang.equals("cs") ? Messages.Language.CZECH : Messages.Language.ENGLISH);
                    LoginPanel panel = new LoginPanel(p -> true, () -> {});
                    ref.set(panel);
                    panel.attempt.browserOpened();
                });
                edt(() -> {
                    LoginPanel panel = ref.get();
                    assertEquals(lang.equals("cs") ? "Zrušit" : "Cancel", panel.cancel.getText());
                    render(panel, lang + "-waiting");
                    panel.cancel.doClick(0);
                    render(OnlineAccountDialog.cancelled(false, null, () -> {}, () -> {}, () -> {}),
                            lang + "-initial");
                    for (boolean retained : new boolean[]{true, false}) {
                        AtomicInteger retry = new AtomicInteger();
                        JPanel result = OnlineAccountDialog.cancelled(retained, Messages.text("SYNC_REVOKED"),
                                retry::incrementAndGet, () -> {}, () -> {});
                        JTextArea text = (JTextArea) result.getComponent(0);
                        assertTrue(text.getText().contains(lang.equals("cs") ? "Přihlášení bylo zrušeno." : "Sign-in was canceled."));
                        assertTrue(text.getText().contains(Messages.text("SYNC_REVOKED")));
                        assertEquals(!retained, text.getText().contains(Messages.ONLINE_SIGNED_OUT));
                        JPanel buttons = (JPanel) result.getComponent(1);
                        assertEquals(retained ? 3 : 2, buttons.getComponentCount());
                        JButton login = (JButton) buttons.getComponent(0);
                        assertEquals(Messages.ONLINE_LOGIN, login.getText());
                        assertEquals(Messages.ONLINE_CLOSE, ((JButton) buttons.getComponent(buttons.getComponentCount()-1)).getText());
                        if (retained) assertEquals(Messages.ONLINE_LOGOUT, ((JButton) buttons.getComponent(1)).getText());
                        login.doClick(0);
                        assertEquals(1, retry.get());
                        render(result, lang + (retained ? "-retained" : "-signed-out"));
                    }
                });
            }
        } finally {
            edt(() -> Messages.useLanguageForTests(original));
        }
    }

    private static void layout(Container c) {
        c.doLayout();
        for (Component child : c.getComponents()) {
            if (child instanceof Container) layout((Container) child);
        }
    }

    private static void scaleFonts(Component child, float scale) {
        child.setFont(child.getFont().deriveFont(child.getFont().getSize2D() * scale));
        if (child instanceof Container) {
            for (Component nested : ((Container) child).getComponents()) scaleFonts(nested, scale);
        }
    }

    private static void checkRows(JTextArea text, Graphics2D g) {
        try {
            FontMetrics metrics = g.getFontMetrics(text.getFont());
            int length = text.getDocument().getLength();
            for (int start = 0; start < length;) {
                int end = javax.swing.text.Utilities.getRowEnd(text, start);
                assertTrue(end >= start);
                int next = Math.min(end + 1, length);
                String line = text.getText(start, next - start).trim();
                assertTrue("Rendered line exceeds text area: " + line,
                        metrics.stringWidth(line) <= text.getWidth());
                start = next;
            }
            assertTrue(text.getHeight() >= text.getUI().getPreferredSize(text).height);
        } catch (javax.swing.text.BadLocationException error) {
            throw new AssertionError(error);
        }
    }

    private static void render(JPanel panel, String name) {
        panel.setBorder(BorderFactory.createEmptyBorder(14,14,14,14));
        panel.setSize(panel.getPreferredSize());
        layout(panel);
        for (Component child : panel.getComponents()) {
            if (child instanceof JTextArea) {
                JTextArea text = (JTextArea) child;
                assertTrue(text.getHeight() >= text.getUI().getPreferredSize(text).height);
            }
        }
        // Layout and paint with the same metrics. Scaling only printAll changes glyph
        // advances after Swing has already decided where to wrap the text.
        for (int percent : new int[]{100,150}) {
            if (percent == 150) {
                scaleFonts(panel, 1.5f);
                panel.setBorder(BorderFactory.createEmptyBorder(21,21,21,21));
                for (Component child : panel.getComponents()) {
                    if (child instanceof JTextArea) {
                        child.setSize(child.getPreferredSize().width, Short.MAX_VALUE);
                    }
                }
                panel.setSize(panel.getPreferredSize());
                layout(panel);
            }
            BufferedImage image = new BufferedImage(panel.getWidth(), panel.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = image.createGraphics();
            try {
                panel.printAll(g);
                for (Component child : panel.getComponents()) {
                    if (!(child instanceof JTextArea)) continue;
                    JTextArea text = (JTextArea) child;
                    checkRows(text, g);
                    int edge = text.getX() + text.getWidth() - 1;
                    for (int y = text.getY(); y < text.getY()+text.getHeight(); y++) {
                        assertEquals(name + " clipped at " + percent + "%", panel.getBackground().getRGB(),
                                image.getRGB(edge, y));
                    }
                }
                File folder = new File("target/login-previews");
                folder.mkdirs();
                ImageIO.write(image,"png",new File(folder,name+"-"+percent+".png"));
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            } finally {
                g.dispose();
            }
        }
    }
}
