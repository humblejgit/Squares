package cz.humblej.squares.ui;

import cz.humblej.identity.client.AuthenticationException;
import cz.humblej.squares.auth.OnlineAccountService;
import cz.humblej.squares.auth.RecoveryContext;
import cz.humblej.squares.auth.RecoveryResult;
import cz.humblej.squares.persistence.StorageException;
import cz.humblej.squares.sync.GameResultSyncService;

import javax.swing.SwingWorker;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class RecoveryFlow {
    // EDT only. Observers receive completion, never the owner's result or identity.
    private static final Map<GameResultSyncService, List<Runnable>> active = new IdentityHashMap<>();

    static boolean running(GameResultSyncService sync) {
        return active.containsKey(sync);
    }

    static boolean observe(GameResultSyncService sync, Runnable listener) {
        List<Runnable> listeners = active.get(sync);
        if (listeners == null) {
            return false;
        }
        listeners.add(listener);
        return true;
    }

    static void detach(GameResultSyncService sync, Runnable listener) {
        List<Runnable> listeners = active.get(sync);
        if (listeners != null) {
            listeners.remove(listener);
        }
    }

    interface Continuation {
        boolean run(RecoveryContext context) throws AuthenticationException, StorageException;
    }

    static final class Outcome {
        final RecoveryResult result;
        final String transfer;

        Outcome(RecoveryResult result, String transfer) {
            this.result = result;
            this.transfer = transfer;
        }

        String message() {
            return RecoveryPanel.text(result.name())
                    + (transfer == null ? "" : " " + RecoveryPanel.text(transfer));
        }
    }

    static void bind(RecoveryPanel panel, RecoveryContext context, OnlineAccountService account,
                     GameResultSyncService sync, BooleanSupplier confirm, Runnable busy,
                     Continuation continuation, BooleanSupplier visible, Consumer<Outcome> finish) {
        panel.proceed.addActionListener(event -> {
            if (running(sync) || !panel.proceed.isEnabled()) {
                return;
            }
            panel.proceed.setEnabled(false);
            if (!confirm.getAsBoolean() || running(sync)) {
                panel.proceed.setEnabled(true);
                return;
            }
            active.put(sync, new ArrayList<>());
            busy.run();
            new SwingWorker<Outcome, Void>() {
                @Override protected Outcome doInBackground() {
                    RecoveryResult result = account.verifyRecovery(context);
                    if (result != RecoveryResult.RESTORED) {
                        return new Outcome(result, null);
                    }
                    try {
                        return new Outcome(result, continuation.run(context) ? "DONE" : "SKIPPED");
                    } catch (AuthenticationException | StorageException failure) {
                        return new Outcome(result, "FAILED");
                    }
                }

                @Override protected void done() {
                    for (Runnable listener : active.remove(sync)) {
                        listener.run();
                    }
                    Outcome outcome;
                    try {
                        outcome = get();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        outcome = new Outcome(RecoveryResult.UNVERIFIED, null);
                    } catch (ExecutionException failure) {
                        outcome = new Outcome(RecoveryResult.UNVERIFIED, null);
                    }
                    if (visible.getAsBoolean()) {
                        finish.accept(outcome);
                    }
                }
            }.execute();
        });
    }
}
