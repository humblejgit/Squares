package cz.humblej.squares.ui;

import cz.humblej.squares.app.Diagnostics;
import cz.humblej.identity.client.AuthenticationException;
import cz.humblej.identity.client.LoginAttempt;
import cz.humblej.identity.model.InstallationInfo;
import cz.humblej.squares.auth.OnlineAccount;
import cz.humblej.squares.auth.OnlineAccountService;
import cz.humblej.squares.auth.OnlinePlayer;
import cz.humblej.squares.auth.SyncRestriction;
import cz.humblej.squares.auth.RecoveryContext;
import cz.humblej.squares.auth.RecoveryResult;
import cz.humblej.squares.model.PlayerProfile;
import cz.humblej.squares.persistence.PlayerIdentityStore;
import cz.humblej.squares.persistence.ProfileServerLink;
import cz.humblej.squares.persistence.StorageException;
import cz.humblej.squares.persistence.SyncSummary;
import cz.humblej.squares.sync.GameResultSyncService;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.SwingWorker;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.Locale;
import java.util.concurrent.ExecutionException;

public final class OnlineAccountDialog {
    private enum Operation { LOAD, LOGIN, LOGOUT, LINK, MANUAL }

    private Object displayedSession;
    private ProfileServerLink link;
    private SyncSummary syncSummary;
    private String syncWarning;
    private final JDialog dialog;
    private final OnlineAccountService service;
    private final PlayerProfile localProfile;
    private final PlayerIdentityStore identityStore;
    private final InstallationInfo installation;
    private final GameResultSyncService syncService;
    private final JPanel root = new JPanel(new BorderLayout(10, 10));

    private OnlineAccountDialog(JFrame parent, OnlineAccountService service,
                                PlayerProfile localProfile,
                                PlayerIdentityStore identityStore,
                                InstallationInfo installation,
                                GameResultSyncService syncService) {
        this.service = service;
        this.localProfile = localProfile;
        this.identityStore = identityStore;
        this.installation = installation;
        this.syncService = syncService;
        this.dialog = new JDialog(parent, Messages.ONLINE_ACCOUNT_TITLE, true);
        root.setBorder(BorderFactory.createEmptyBorder(14, 14, 14, 14));
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        dialog.setContentPane(root);
    }

    public static void show(JFrame parent, OnlineAccountService service,
                            PlayerProfile localProfile,
                            PlayerIdentityStore identityStore,
                            InstallationInfo installation,
                            GameResultSyncService syncService) {
        OnlineAccountDialog accountDialog = new OnlineAccountDialog(
                parent, service, localProfile, identityStore, installation, syncService);
        accountDialog.open();
        accountDialog.dialog.setVisible(true);
    }

    private boolean observeRecovery() {
        Runnable completed = observeRecovery(syncService, dialog::dispose, panel -> {
            // The first synchronous BUSY render precedes pack(). Never repack a closed window.
            if (root.getComponentCount() == 0 || dialog.isDisplayable()) {
                display(panel);
            }
        });
        if (completed == null) {
            return false;
        }
        dialog.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosed(java.awt.event.WindowEvent event) {
                RecoveryFlow.detach(syncService, completed);
            }
        });
        return true;
    }

    static Runnable observeRecovery(GameResultSyncService sync, Runnable close,
                                    java.util.function.Consumer<JPanel> display) {
        Runnable completed = () -> display.accept(recoveryNotice("FINISHED", null, null, null, close));
        if (!RecoveryFlow.observe(sync, completed)) {
            return null;
        }
        display.accept(recoveryNotice("BUSY", null, null, null, close));
        return completed;
    }

    private void open() {
        if (observeRecovery()) {
            return;
        }
        showBusy(Messages.ONLINE_LOADING);
        Object initial = syncService.sessionIdentity();
        new SwingWorker<String, Void>() {
            @Override protected String doInBackground() {
                return service.consumeRestorationWarning();
            }

            @Override protected void done() {
                if (!dialog.isDisplayable() || initial != syncService.sessionIdentity()) {
                    dialog.dispose();
                    return;
                }
                try {
                    if (get() != null) {
                        JOptionPane.showMessageDialog(dialog, Messages.ONLINE_SESSION_RESTORE_FAILED,
                                Messages.ONLINE_ACCOUNT_TITLE, JOptionPane.WARNING_MESSAGE);
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    dialog.dispose();
                    return;
                } catch (ExecutionException failed) {
                    showNotice(Messages.ONLINE_SESSION_RESTORE_FAILED);
                    return;
                }
                if (!dialog.isDisplayable() || initial != syncService.sessionIdentity()) {
                    dialog.dispose();
                } else if (observeRecovery()) {
                    return;
                } else if (service.hasSession()) {
                    loadAccount();
                } else {
                    showSignedOut(service.restrictionMessage());
                }
            }
        }.execute();
    }

    private void loadAccount() {
        runTask(Operation.LOAD, Messages.ONLINE_LOADING, service::getMe, this::showAccount);
    }

    private void login() {
        if (root.getComponentCount() == 1 && root.getComponent(0) instanceof LoginPanel) {
            return;
        }
        LoginPanel panel = new LoginPanel(view -> dialog.isDisplayable() && view.getParent() == root,
                this::refreshDialog);
        runTask(Operation.LOGIN, null, () -> service.login(panel.attempt), this::showAccount, panel);
    }

    private void saveProfile(JTextField handleField, JTextField displayNameField) {
        String handle = handleField.getText().trim().toLowerCase(Locale.ROOT);
        String displayName = displayNameField.getText().trim();
        runTask(Operation.LOAD, Messages.ONLINE_PROFILE_SAVING, () -> {
            service.putProfile(handle, displayName);
            return service.getMe();
        }, this::showAccount);
    }

    private void linkProfile(OnlineAccount account) {
        runTask(Operation.LINK, Messages.ONLINE_LINKING_PROFILE, () -> {
            try {
                service.requireOwner(account.playerId());
                identityStore.link(localProfile.id(), account.playerId(), installation.installationId());
            } catch (StorageException exception) {
                throw new AuthenticationException(exception.getMessage(), exception);
            }
            syncService.synchronizeInBackground();
            return account;
        }, this::showAccount);
    }

    private void unlinkProfile(OnlineAccount account) {
        int choice = JOptionPane.showConfirmDialog(dialog,
                Messages.ONLINE_UNLINK_CONFIRM,
                Messages.ONLINE_ACCOUNT_TITLE,
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE);
        if (choice != JOptionPane.YES_OPTION) {
            return;
        }
        runTask(Operation.LINK, Messages.ONLINE_UNLINKING_PROFILE, () -> {
            try {
                service.requireOwner(account.playerId());
                identityStore.unlink(localProfile.id());
            } catch (StorageException exception) {
                throw new AuthenticationException(exception.getMessage(), exception);
            }
            return account;
        }, this::showAccount);
    }

    private void logout() {
        runTask(Operation.LOGOUT, Messages.ONLINE_LOGGING_OUT, () -> {
            service.logout();
            return null;
        }, ignored -> showSignedOut(Messages.ONLINE_LOGGED_OUT));
    }

    private void showSignedOut(String information) {
        display(signedOut(information, localProfile, installation, this::login, dialog::dispose));
    }

    private static JPanel signedOut(String information, PlayerProfile profile, InstallationInfo installation,
                                    Runnable login, Runnable close) {
        String message = information == null
                ? Messages.ONLINE_SIGNED_OUT
                : information + "\n\n" + Messages.ONLINE_SIGNED_OUT;
        message += "\n\n" + Messages.ONLINE_LOCAL_PROFILE + " " + profile.displayName()
                + "\n" + Messages.ONLINE_INSTALLATION_ID + " " + installation.installationId();
        JPanel panel = new JPanel(new BorderLayout(10, 10));
        panel.add(new JLabel(toHtml(message), SwingConstants.CENTER), BorderLayout.CENTER);
        panel.add(actions(login, null, close), BorderLayout.SOUTH);
        return panel;
    }

    private void display(JPanel panel) {
        root.removeAll();
        root.add(panel);
        refreshDialog();
    }

    private void showAccount(OnlineAccount account) {
        root.removeAll();
        OnlinePlayer player = account.player();

        boolean here = link != null && link.playerId().equals(account.playerId());
        AccountPanel panel = new AccountPanel(player == null ? "" : player.handle(),
                player == null ? "" : player.displayName(), localProfile.displayName(),
                account.playerId().toString(), installation.installationId().toString(),
                account.onboardingRequired(), link != null, here, syncSummary);
        if (syncWarning != null) {
            panel.showSyncWarning(syncWarning);
        }
        panel.save.addActionListener(event -> saveProfile(panel.handle, panel.displayName));
        if (link == null) {
            panel.link.addActionListener(event -> linkProfile(account));
        } else {
            panel.link.addActionListener(event -> unlinkProfile(account));
        }
        panel.logout.addActionListener(event -> logout());
        panel.sync.addActionListener(event -> synchronize(account));
        panel.close.addActionListener(event -> dialog.dispose());
        root.add(panel, BorderLayout.CENTER);
        refreshDialog();
    }

    private void synchronize(OnlineAccount account) {
        runTask(Operation.MANUAL, Messages.ONLINE_SYNCING, () -> account, this::showAccount);
    }

    private void showBusy(String message) {
        root.removeAll();
        JLabel label = new JLabel(toHtml(message), SwingConstants.CENTER);
        JProgressBar progress = new JProgressBar();
        progress.setIndeterminate(true);
        JPanel center = new JPanel(new BorderLayout(0, 10));
        center.add(label, BorderLayout.CENTER);
        center.add(progress, BorderLayout.SOUTH);
        root.add(center, BorderLayout.CENTER);
        refreshDialog();
    }

    private void runTask(Operation operation, String busyMessage, AccountTask task, AccountResult result) {
        runTask(operation, busyMessage, task, result, null);
    }

    private void runTask(Operation operation, String busyMessage, AccountTask task, AccountResult result,
                         LoginPanel login) {
        Object initial = syncService.sessionIdentity();
        if (displayedSession != null && displayedSession != initial) {
            dialog.dispose();
            return;
        }
        if (login == null) {
            showBusy(busyMessage);
        } else {
            dialog.addWindowListener(login.closing);
            display(login);
        }
        new SwingWorker<OnlineAccount, Void>() {
            private Object completed = initial;
            private ProfileServerLink loadedLink;
            private SyncSummary loadedSummary;
            private String warning;

            @Override
            protected OnlineAccount doInBackground() throws Exception {
                try {
                    OnlineAccount value;
                    // Never acquire the batch monitor while holding the personal-request lock.
                    if (operation == Operation.MANUAL) {
                        value = task.run();
                    } else {
                        synchronized (service) {
                            if (initial != syncService.sessionIdentity()) {
                                return null;
                            }
                            try {
                                value = task.run();
                            } finally {
                                if (operation == Operation.LOGIN || operation == Operation.LOGOUT) {
                                    completed = syncService.sessionIdentity();
                                }
                            }
                        }
                    }
                    try {
                        if (operation == Operation.LOAD || operation == Operation.LOGIN) {
                            syncService.synchronizeVerified(value, completed);
                        } else if (operation == Operation.MANUAL) {
                            syncService.synchronizeNow(true, initial);
                        }
                    } catch (AuthenticationException failure) {
                        if (!missingSubmission(failure)) {
                            throw failure;
                        }
                        warning = Messages.SYNC_STATE_LOAD_FAILED;
                    } catch (StorageException failure) {
                        // Only show a partial result if the owner and the committed summary
                        // can still be verified below. The service already logged the error.
                        warning = failure.getMessage();
                    }
                    if (value != null) {
                        synchronized (service) {
                            if (completed != syncService.sessionIdentity()) {
                                return null;
                            }
                            service.requireOwner(value.playerId());
                            loadedLink = identityStore.findLink(localProfile.id());
                            loadedSummary = syncService.summary(value);
                        }
                    }
                    return value;
                } finally {
                    if (!service.hasSession() && service.restriction() == SyncRestriction.DELETED) {
                        completed = syncService.sessionIdentity();
                    }
                }
            }

            @Override
            protected void done() {
                if (login != null) {
                    dialog.removeWindowListener(login.closing);
                    if (login.getParent() != root) {
                        return;
                    }
                }
                if (!dialog.isDisplayable() || completed != syncService.sessionIdentity()) {
                    dialog.dispose();
                    return;
                }
                displayedSession = completed;
                try {
                    OnlineAccount value = get();
                    if (value == null && operation != Operation.LOGOUT) {
                        dialog.dispose();
                        return;
                    }
                    if (value != null && service.restriction() != null) {
                        showRestriction(null);
                        return;
                    }
                    link = loadedLink;
                    syncSummary = loadedSummary;
                    syncWarning = warning;
                    result.accept(value);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    showFailure(new AuthenticationException("Operace byla přerušena.", exception));
                } catch (ExecutionException exception) {
                    Throwable cause = exception.getCause();
                    if (login != null && cause instanceof LoginAttempt.Cancelled) {
                        LoginPanel.returnAfterCancel(initial, syncService.sessionIdentity(), dialog::dispose,
                                () -> display(cancelled(service.hasSession(), service.restrictionMessage(),
                                        OnlineAccountDialog.this::login, OnlineAccountDialog.this::logout, dialog::dispose)));
                        return;
                    }
                    showFailure(cause instanceof AuthenticationException
                            ? (AuthenticationException) cause
                            : new AuthenticationException("Operace se nezdařila.", cause));
                }
            }
        }.execute();
    }

    static boolean missingSubmission(AuthenticationException failure) {
        return !failure.sessionExpired() && failure.httpStatus() == 404
                && "game-submission-not-found".equals(failure.problemCode());
    }

    private void showFailure(AuthenticationException exception) {
        Diagnostics.failure(Diagnostics.Event.ACCOUNT, exception);
        if (service.restriction() == SyncRestriction.REVOKED && service.hasSession()) {
            showRestriction(null);
            return;
        }
        String message = service.failureMessage(exception);
        JOptionPane.showMessageDialog(dialog, message,
                Messages.ONLINE_ACCOUNT_TITLE, JOptionPane.ERROR_MESSAGE);
        if (!dialog.isDisplayable() || displayedSession != syncService.sessionIdentity()) {
            dialog.dispose();
        } else if (service.hasSession()) {
            showUnavailable(message);
        } else {
            showSignedOut(message);
        }
    }

    private void showNotice(String message) {
        root.removeAll();
        root.add(new JLabel(toHtml(message), SwingConstants.CENTER), BorderLayout.CENTER);
        JButton close = new JButton(Messages.ONLINE_CLOSE);
        close.addActionListener(event -> dialog.dispose());
        root.add(close, BorderLayout.SOUTH);
        refreshDialog();
    }

    private void showRestriction(String notice) {
        Object initial = displayedSession;
        showBusy(Messages.ONLINE_LOADING);
        new SwingWorker<RecoveryContext, Void>() {
            @Override protected RecoveryContext doInBackground() {
                return service.recoveryContext();
            }

            @Override protected void done() {
                if (!dialog.isDisplayable() || initial != syncService.sessionIdentity()) {
                    dialog.dispose();
                    return;
                }
                try {
                    RecoveryContext context = get();
                    if (context == null || service.restriction() != SyncRestriction.REVOKED) {
                        String reason = service.restrictionMessage();
                        showUnavailable((notice == null ? "" : notice + "\n")
                                + (reason == null ? RecoveryPanel.text("STALE") : reason));
                        return;
                    }
                    String warning = service.revocationWarning();
                    showRecovery(context, warning == null ? notice : notice == null ? warning : notice + "\n" + warning);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    dialog.dispose();
                } catch (ExecutionException failure) {
                    showUnavailable(RecoveryPanel.text("UNVERIFIED"));
                }
            }
        }.execute();
    }

    private void showRecovery(RecoveryContext context, String notice) {
        RecoveryPanel panel = new RecoveryPanel(context.playerId(), context.installationId(),
                false, notice, RecoveryPanel::clipboard);
        panel.logout.addActionListener(event -> logout());
        panel.close.addActionListener(event -> dialog.dispose());
        RecoveryFlow.bind(panel, context, service, syncService, () -> confirm(context),
                () -> showNotice(RecoveryPanel.text("BUSY")), syncService::continueRecovery, dialog::isDisplayable, this::finished);
        root.removeAll();
        root.add(panel, BorderLayout.CENTER);
        refreshDialog();
    }

    private boolean confirm(RecoveryContext context) {
        if (displayedSession != syncService.sessionIdentity() || !dialog.isDisplayable()) {
            dialog.dispose();
            return false;
        }
        JDialog question = new JDialog(dialog, RecoveryPanel.text("CHECK"), true);
        question.setDefaultCloseOperation(JDialog.DO_NOTHING_ON_CLOSE);
        RecoveryPanel panel = new RecoveryPanel(context.playerId(), context.installationId(), true, null, null);
        panel.setBorder(BorderFactory.createEmptyBorder(14, 14, 14, 14));
        question.setContentPane(panel);
        boolean[] accepted = {false};
        panel.bindConfirmation(question.getRootPane(), () -> {
            accepted[0] = true;
            question.dispose();
        }, question::dispose);
        fitToOwner(question);
        question.addWindowListener(panel.confirmationWindow());
        question.setVisible(true);
        if (!dialog.isDisplayable() || displayedSession != syncService.sessionIdentity()) {
            dialog.dispose();
            return false;
        }
        return accepted[0];
    }

    private void finished(RecoveryFlow.Outcome outcome) {
        if (!dialog.isDisplayable()) {
            return;
        }
        if (displayedSession != syncService.sessionIdentity()) {
            if (!service.hasSession() && service.restriction() == SyncRestriction.DELETED) {
                displayedSession = syncService.sessionIdentity();
                showSignedOut(RecoveryPanel.text("DELETED") + "\n" + service.restrictionMessage());
            } else {
                dialog.dispose();
            }
            return;
        }
        if (outcome.result == RecoveryResult.LOGIN_REQUIRED) {
            display(loginRequired(service, localProfile, installation, this::login, this::logout, dialog::dispose));
        } else if (service.restriction() != null) {
            showRestriction(outcome.message());
        } else {
            showNotice(outcome.message());
        }
    }

    static JPanel loginRequired(OnlineAccountService service, PlayerProfile profile, InstallationInfo installation,
                                Runnable login, Runnable logout, Runnable close) {
        String warning = service.revocationWarning();
        if (service.hasSession()) {
            return recoveryNotice("LOGIN_REQUIRED", warning, login, logout, close);
        }
        String message = RecoveryPanel.text("LOGIN_REQUIRED") + (warning == null ? "" : "\n" + warning);
        return signedOut(message, profile, installation, login, close);
    }

    static JPanel recoveryNotice(String key, String warning, Runnable login, Runnable logout, Runnable close) {
        return notice(RecoveryPanel.text(key), warning, login, logout, close);
    }

    static JPanel cancelled(boolean retained, String warning, Runnable login, Runnable logout, Runnable close) {
        String message = Messages.text("ONLINE_LOGIN_CANCELLED");
        if (!retained) {
            message += "\n" + Messages.ONLINE_SIGNED_OUT;
        }
        return notice(message, warning, login, retained ? logout : null, close);
    }

    private static JPanel notice(String message, String warning, Runnable login, Runnable logout, Runnable close) {
        JPanel panel = new JPanel(new BorderLayout(10, 10));
        if (warning != null) {
            message += "\n" + warning;
        }
        javax.swing.JTextArea description = new javax.swing.JTextArea(message, 0, 34);
        description.setFont(new JLabel().getFont());
        description.setLineWrap(true);
        description.setWrapStyleWord(true);
        description.setEditable(false);
        description.setOpaque(false);
        description.setSize(description.getPreferredSize().width, Short.MAX_VALUE);
        panel.add(description, BorderLayout.CENTER);
        panel.add(actions(login, logout, close), BorderLayout.SOUTH);
        return panel;
    }

    private static JPanel actions(Runnable login, Runnable logout, Runnable close) {
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        if (login != null) {
            JButton signIn = new JButton(Messages.ONLINE_LOGIN);
            signIn.addActionListener(event -> login.run());
            buttons.add(signIn);
        }
        if (logout != null) {
            JButton signOut = new JButton(Messages.ONLINE_LOGOUT);
            signOut.addActionListener(event -> logout.run());
            buttons.add(signOut);
        }
        JButton dismiss = new JButton(Messages.ONLINE_CLOSE);
        dismiss.addActionListener(event -> close.run());
        buttons.add(dismiss);
        return buttons;
    }

    private void showUnavailable(String message) {
        root.removeAll();
        root.add(new JLabel(toHtml(message), SwingConstants.CENTER), BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton retry = new JButton(Messages.ONLINE_RETRY);
        JButton logout = new JButton(Messages.ONLINE_LOGOUT);
        JButton close = new JButton(Messages.ONLINE_CLOSE);
        retry.addActionListener(event -> loadAccount());
        logout.addActionListener(event -> logout());
        close.addActionListener(event -> dialog.dispose());
        buttons.add(retry);
        buttons.add(logout);
        buttons.add(close);
        root.add(buttons, BorderLayout.SOUTH);
        refreshDialog();
    }

    private void refreshDialog() {
        root.revalidate();
        root.repaint();
        fitToOwner(dialog);
    }

    private static void fitToOwner(JDialog dialog) {
        java.awt.Window owner = dialog.getOwner();
        java.awt.GraphicsConfiguration screen = owner.getGraphicsConfiguration();
        java.awt.Rectangle available = screen.getBounds();
        java.awt.Insets bars = owner.getToolkit().getScreenInsets(screen);
        available.x += bars.left;
        available.y += bars.top;
        available.width -= bars.left + bars.right;
        available.height -= bars.top + bars.bottom;
        fit(dialog, available);
        dialog.setLocationRelativeTo(owner);
        dialog.setLocation(
                Math.max(available.x, Math.min(dialog.getX(), available.x + available.width - dialog.getWidth())),
                Math.max(available.y, Math.min(dialog.getY(), available.y + available.height - dialog.getHeight())));
    }

    static void fit(JDialog dialog, java.awt.Rectangle available) {
        dialog.setMinimumSize(null);
        dialog.pack();
        int width = Math.min(dialog.getWidth(), available.width);
        int height = dialog.getHeight();
        if (dialog.getContentPane() instanceof RecoveryPanel) {
            // Account for any client height lost to native decoration after pack, before showing.
            RecoveryPanel panel = (RecoveryPanel) dialog.getContentPane();
            height += panel.verticalOverflow();
        }
        height = Math.min(height, available.height);
        dialog.setMinimumSize(new java.awt.Dimension(Math.min(width, 535), Math.min(height, 260)));
        dialog.setSize(width, height);
    }

    private static String toHtml(String text) {
        return "<html><div style='text-align:center'>"
                + text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\n", "<br>")
                + "</div></html>";
    }

    private interface AccountTask {
        OnlineAccount run() throws Exception;
    }

    private interface AccountResult {
        void accept(OnlineAccount value);
    }
}
