package cz.humblej.squares.ui;

import cz.humblej.squares.app.Diagnostics;
import cz.humblej.identity.client.AuthenticationException;
import cz.humblej.identity.model.InstallationInfo;
import cz.humblej.squares.auth.OnlineAccount;
import cz.humblej.squares.auth.OnlineAccountService;
import cz.humblej.squares.auth.OnlinePlayer;
import cz.humblej.squares.auth.SyncRestriction;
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
        String warning = service.consumeRestorationWarning();
        if (warning != null) {
            JOptionPane.showMessageDialog(parent,
                    Messages.ONLINE_SESSION_RESTORE_FAILED,
                    Messages.ONLINE_ACCOUNT_TITLE,
                    JOptionPane.WARNING_MESSAGE);
        }

        if (service.hasSession()) {
            accountDialog.loadAccount();
        } else {
            accountDialog.showSignedOut(service.restrictionMessage());
        }
        accountDialog.dialog.setVisible(true);
    }

    private void loadAccount() {
        runTask(Operation.LOAD, Messages.ONLINE_LOADING, service::getMe, this::showAccount);
    }

    private void login() {
        runTask(Operation.LOGIN, Messages.ONLINE_BROWSER_WAIT, service::login, this::showAccount);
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
        root.removeAll();
        String message = information == null
                ? Messages.ONLINE_SIGNED_OUT
                : information + "\n\n" + Messages.ONLINE_SIGNED_OUT;
        message += "\n\n" + Messages.ONLINE_LOCAL_PROFILE + " " + localProfile.displayName()
                + "\n" + Messages.ONLINE_INSTALLATION_ID + " " + installation.installationId();
        root.add(new JLabel(toHtml(message), SwingConstants.CENTER), BorderLayout.CENTER);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton login = new JButton(Messages.ONLINE_LOGIN);
        JButton close = new JButton(Messages.ONLINE_CLOSE);
        login.addActionListener(event -> login());
        close.addActionListener(event -> dialog.dispose());
        buttons.add(login);
        buttons.add(close);
        root.add(buttons, BorderLayout.SOUTH);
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
        Object initial = syncService.sessionIdentity();
        if (displayedSession != null && displayedSession != initial) {
            dialog.dispose();
            return;
        }
        showBusy(busyMessage);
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
                        showUnavailable(service.restrictionMessage());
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
        String message = exception.httpStatus() == 403 && service.restrictionMessage() != null
                ? service.restrictionMessage()
                : exception.sessionExpired()
                ? Messages.ONLINE_SESSION_EXPIRED
                : exception.getMessage();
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
        fit(dialog, java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds());
        dialog.setLocationRelativeTo(dialog.getParent());
    }

    static void fit(JDialog dialog, java.awt.Rectangle available) {
        dialog.setMinimumSize(null);
        dialog.pack();
        int width = Math.min(dialog.getWidth(), available.width);
        int height = Math.min(dialog.getHeight(), available.height);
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
