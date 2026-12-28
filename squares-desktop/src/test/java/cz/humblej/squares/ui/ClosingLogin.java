package cz.humblej.squares.ui;

import cz.humblej.identity.client.LoginAttempt;

import javax.swing.SwingUtilities;

public final class ClosingLogin {
    private LoginPanel panel;

    public ClosingLogin() throws Exception {
        SwingUtilities.invokeAndWait(() -> panel = new LoginPanel(p -> true, () -> {}));
    }

    public LoginAttempt attempt() {
        return panel.attempt;
    }

    public void close() throws Exception {
        SwingUtilities.invokeAndWait(() -> panel.closing.windowClosing(null));
    }
}
