package cz.humblej.squares.persistence;

import cz.humblej.squares.app.Diagnostics;
import cz.humblej.squares.model.GameResult;
import cz.humblej.squares.ui.Messages;

import javax.swing.JFrame;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import java.awt.SecondaryLoop;
import java.awt.Toolkit;
import java.util.concurrent.CompletableFuture;

public final class GameResultRecorder {
    private final JFrame parent;
    private final GameStore store;
    private final Runnable savedCallback;

    public GameResultRecorder(JFrame parent, GameStore store) {
        this(parent, store, null);
    }

    public GameResultRecorder(JFrame parent, GameStore store, Runnable savedCallback) {
        this.parent = parent;
        this.store = store;
        this.savedCallback = savedCallback;
    }

    public void record(GameResult result) {
        if (!SwingUtilities.isEventDispatchThread()) {
            save(result);
            return;
        }

        // Local and hosted games must finish the commit before offering another
        // game. Keep dispatching Swing events while the worker performs SQLite I/O.
        SecondaryLoop loop = Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
        boolean disable = parent != null && parent.isEnabled();
        if (disable) {
            parent.setEnabled(false);
        }
        CompletableFuture<Void> saved = CompletableFuture.runAsync(() -> save(result));
        saved.whenComplete((ignored, error) ->
                SwingUtilities.invokeLater(() -> {
                    if (disable) {
                        parent.setEnabled(true);
                    }
                    loop.exit();
                }));
        loop.enter();
        saved.join();
    }

    private void save(GameResult result) {
        try {
            if (store.save(result) && savedCallback != null) {
                savedCallback.run();
            }
        } catch (StorageException exception) {
            Diagnostics.failure(Diagnostics.Event.DATABASE_SAVE);
            Runnable warning = () -> JOptionPane.showMessageDialog(parent,
                    Messages.databaseSaveFailed(exception.getMessage()),
                    Messages.DATABASE_ERROR_TITLE,
                    JOptionPane.WARNING_MESSAGE);

            if (SwingUtilities.isEventDispatchThread()) {
                warning.run();
            } else {
                SwingUtilities.invokeLater(warning);
            }
        }
    }
}
