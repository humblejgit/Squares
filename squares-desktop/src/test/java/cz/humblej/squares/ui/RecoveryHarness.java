package cz.humblej.squares.ui;

import cz.humblej.squares.auth.OnlineAccountService;
import cz.humblej.squares.auth.RecoveryContext;
import cz.humblej.squares.sync.GameResultSyncService;
import javax.swing.SwingUtilities;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public final class RecoveryHarness {
    public final CountDownLatch beforeContinue = new CountDownLatch(1);
    public final CountDownLatch release = new CountDownLatch(1);
    public final CountDownLatch done = new CountDownLatch(1);
    public final AtomicInteger starts = new AtomicInteger();
    public volatile String result;
    public volatile boolean closed;
    public volatile boolean painted;

    public void click(OnlineAccountService service, GameResultSyncService sync, boolean accept) throws Exception {
        RecoveryContext context = service.recoveryContext();
        assertNotNull(context);
        SwingUtilities.invokeAndWait(() -> {
            RecoveryPanel panel = new RecoveryPanel(context.playerId(), context.installationId(), false, null, x -> {});
            panel.close.addActionListener(e -> closed = true);
            RecoveryFlow.bind(panel, context, service, sync, () -> accept, starts::incrementAndGet, confirmed -> {
                assertSame(context, confirmed);
                assertFalse(SwingUtilities.isEventDispatchThread());
                beforeContinue.countDown();
                try {
                    assertTrue(release.await(15, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                    throw new AssertionError(error);
                }
                return sync.continueRecovery(confirmed);
            }, () -> {
                if (closed) {
                    done.countDown();
                }
                return !closed;
            }, outcome -> {
                assertTrue(SwingUtilities.isEventDispatchThread());
                result = outcome.result + "/" + outcome.transfer;
                painted = true;
                done.countDown();
            });
            close = panel.close;
            panel.proceed.doClick(0);
            panel.proceed.doClick(0);
        });
    }

    private javax.swing.JButton close;
    private javax.swing.JPanel view;
    private Runnable listener;
    private int changes;

    public void inspectLogin(OnlineAccountService account, cz.humblej.squares.model.PlayerProfile profile,
                             cz.humblej.identity.model.InstallationInfo installation, boolean retained) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Messages.Language original = Messages.language();
            try {
                for (Messages.Language language : new Messages.Language[]{Messages.Language.CZECH, Messages.Language.ENGLISH}) {
                    Messages.useLanguageForTests(language);
                    AtomicInteger login = new AtomicInteger();
                    AtomicInteger logout = new AtomicInteger();
                    view = OnlineAccountDialog.loginRequired(account, profile, installation,
                            login::incrementAndGet, logout::incrementAndGet, () -> {});
                    String text = contents();
                    assertTrue(text, text.contains(RecoveryPanel.text("LOGIN_REQUIRED")));
                    assertEquals(text, !retained, text.contains(Messages.ONLINE_SIGNED_OUT));
                    button(Messages.ONLINE_LOGIN).doClick(0);
                    assertEquals(1, login.get());
                    assertNotNull(button(Messages.ONLINE_CLOSE));
                    assertEquals(text, retained, text.contains("[" + Messages.ONLINE_LOGOUT + "]"));
                    if (retained) {
                        button(Messages.ONLINE_LOGOUT).doClick(0);
                        assertEquals(1, logout.get());
                    }
                }
            } finally {
                Messages.useLanguageForTests(original);
            }
        });
    }

    private javax.swing.JButton button(String label) {
        for (java.awt.Component item : view.getComponents()) {
            if (item instanceof javax.swing.JPanel) {
                for (java.awt.Component child : ((javax.swing.JPanel) item).getComponents()) {
                    if (child instanceof javax.swing.JButton && label.equals(((javax.swing.JButton) child).getText())) {
                        return (javax.swing.JButton) child;
                    }
                }
            }
        }
        throw new AssertionError(label);
    }

    public void reopen(GameResultSyncService sync, boolean dismiss) throws Exception {
        java.util.concurrent.FutureTask<Void> task = new java.util.concurrent.FutureTask<>(() -> {
            listener = OnlineAccountDialog.observeRecovery(sync, () -> RecoveryFlow.detach(sync, listener), panel -> {
                assertTrue(SwingUtilities.isEventDispatchThread());
                changes++;
                view = panel;
            });
            assertNotNull(listener);
            assertTrue(contents(), contents().contains(RecoveryPanel.text("BUSY")));
            if (dismiss) button(Messages.ONLINE_CLOSE).doClick(0);
            return null;
        });
        SwingUtilities.invokeLater(task);
        task.get(5, TimeUnit.SECONDS);
    }

    private String contents() {
        StringBuilder text = new StringBuilder();
        collect(view, text);
        return text.toString();
    }

    private void collect(java.awt.Container parent, StringBuilder text) {
        for (java.awt.Component child : parent.getComponents()) {
            if (child instanceof javax.swing.JLabel) text.append(((javax.swing.JLabel) child).getText());
            if (child instanceof javax.swing.JButton) text.append("[").append(((javax.swing.JButton) child).getText()).append("]");
            if (child instanceof javax.swing.JTextArea) text.append(((javax.swing.JTextArea) child).getText());
            if (child instanceof java.awt.Container) collect((java.awt.Container) child, text);
        }
    }

    public void checkFinished(boolean dismissed) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            assertEquals(dismissed ? 1 : 2, changes);
            if (!dismissed) {
                assertEquals(RecoveryPanel.text("FINISHED") + "[" + Messages.ONLINE_CLOSE + "]", contents());
            }
        });
    }

    public void closeDuringWork(GameResultSyncService sync) throws Exception {
        java.util.concurrent.FutureTask<Boolean> ping = new java.util.concurrent.FutureTask<>(() -> {
            close.doClick(0);
            return RecoveryFlow.running(sync);
        });
        SwingUtilities.invokeLater(ping);
        assertTrue(ping.get(5, TimeUnit.SECONDS));
    }

    public void await(String expected) throws Exception {
        assertTrue(done.await(30, TimeUnit.SECONDS));
        assertEquals(1, starts.get());
        assertEquals(closed ? null : expected, result);
        assertEquals(!closed, painted);
    }
}
