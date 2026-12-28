package cz.humblej.squares.ui;

import cz.humblej.identity.client.LoginAttempt;

import javax.swing.*;
import java.awt.BorderLayout;
import java.awt.event.ActionEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.function.Predicate;

final class LoginPanel extends JPanel {
    final JButton cancel = new JButton(Messages.text("SYNC_RECOVERY_CANCEL"));
    final LoginAttempt attempt;
    final WindowAdapter closing = new WindowAdapter() {
        @Override public void windowClosing(WindowEvent event) { attempt.closeWindow(); }
        @Override public void windowClosed(WindowEvent event) { attempt.closeWindow(); }
    };
    private final JTextArea message = new JTextArea(Messages.ONLINE_BROWSER_WAIT, 0, 36);

    LoginPanel(Predicate<LoginPanel> current, Runnable resize) {
        super(new BorderLayout(8, 12));
        attempt = new LoginAttempt(
                () -> SwingUtilities.invokeLater(() -> waiting(current, resize)),
                () -> SwingUtilities.invokeLater(() -> finishing(current, resize)));
        cancel.setEnabled(false);
        cancel.setVisible(false);
        cancel.setFocusPainted(true);
        cancel.getAccessibleContext().setAccessibleDescription(Messages.text("ONLINE_CANCEL_TAB"));
        cancel.addActionListener(event -> attempt.cancel());
        getInputMap(WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke("ESCAPE"), "cancel");
        getActionMap().put("cancel", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent event) {
                attempt.cancel();
            }
        });
        message.setEditable(false);
        message.setFocusable(false);
        message.setFont(new JLabel().getFont());
        message.setOpaque(false);
        message.setLineWrap(true);
        message.setWrapStyleWord(true);
        message.setSize(message.getPreferredSize().width, Short.MAX_VALUE);
        add(message, BorderLayout.NORTH);
        JProgressBar busy = new JProgressBar();
        busy.setIndeterminate(true);
        add(busy, BorderLayout.CENTER);
        add(cancel, BorderLayout.SOUTH);
    }

    // A queued completion cannot transfer a previous account's notice to a new login.
    static void returnAfterCancel(Object initial, Object current, Runnable dispose, Runnable render) {
        if (initial == current) {
            render.run();
        } else {
            dispose.run();
        }
    }

    private void waiting(Predicate<LoginPanel> current, Runnable resize) {
        if (!current.test(this)) {
            attempt.cancel();
        } else if (attempt.isWaiting()) {
            message.setText(Messages.ONLINE_BROWSER_WAIT + "\n" + Messages.text("ONLINE_CANCEL_TAB"));
            cancel.setEnabled(true);
            cancel.setVisible(true);
            resize.run();
            cancel.requestFocusInWindow();
        }
    }

    private void finishing(Predicate<LoginPanel> current, Runnable resize) {
        if (current.test(this)) {
            cancel.setEnabled(false);
            cancel.setVisible(false);
            message.setText(Messages.text(attempt.isCancelled()
                    ? "ONLINE_LOGIN_CANCELLED" : "ONLINE_LOGIN_FINISHING"));
            resize.run();
        }
    }
}
