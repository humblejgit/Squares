package cz.humblej.squares.sync;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.UUID;

import cz.humblej.squares.app.Diagnostics;
import cz.humblej.identity.client.AuthenticationException;
import cz.humblej.identity.model.InstallationInfo;
import cz.humblej.squares.auth.GameSubmissionStatus;
import cz.humblej.squares.auth.OnlineAccount;
import cz.humblej.squares.auth.OnlineAccountService;
import cz.humblej.squares.auth.SyncRestriction;
import cz.humblej.squares.codec.GameResultCodec;
import cz.humblej.squares.model.GameResult;
import cz.humblej.squares.model.PlayerResult;
import cz.humblej.squares.persistence.GameSyncStore;
import cz.humblej.squares.persistence.OutboxEvent;
import cz.humblej.squares.persistence.SqliteGameStore;
import cz.humblej.squares.persistence.StorageException;
import cz.humblej.squares.persistence.SyncSummary;

public final class GameResultSyncService {
    private static final long MAX_RETRY_SECONDS = 3600L;
    private static final long ACCESS_CHECK_SECONDS = 300L;

    private final AccountGateway accountService;
    private final GameSyncStore store;
    private final InstallationInfo installation;
    private final Clock clock;
    private final ScheduledExecutorService executor;
    private ScheduledFuture<?> wakeup;
    private int transientFailures;
    private volatile SyncRestriction paused;
    private volatile long pauseVersion;
    private long timerGeneration;
    private final Object timerLock = new Object();
    private final AtomicBoolean backgroundRunning = new AtomicBoolean();
    private final AtomicReference<Object> backgroundRequested = new AtomicReference<>();
    private volatile Object session = new Object();

    // Called with the account service locked. A new login must not inherit the
    // old login's pause, backoff, queued worker or scheduled retry.
    private void sessionChanged() {
        synchronized (timerLock) {
            session = new Object();
            paused = null;
            transientFailures = 0;
            backgroundRequested.set(null);
            scheduleWakeup(null);
        }
    }

    // Called from personal requests too. Never acquire the batch monitor here:
    // an active batch may already be waiting for the account service.
    private void pause(SyncRestriction reason) {
        synchronized (timerLock) {
            paused = reason;
            pauseVersion++;
            backgroundRequested.set(null);
            scheduleWakeup(reason == SyncRestriction.BLOCKED
                    ? clock.instant().plusSeconds(ACCESS_CHECK_SECONDS) : null);
        }
    }

    public GameResultSyncService(OnlineAccountService accountService,
                                 SqliteGameStore store,
                                 InstallationInfo installation) {
        this(accountService, store, installation, Clock.systemUTC(), newExecutor());
    }

    public GameResultSyncService(OnlineAccountService accountService, SqliteGameStore store,
                                 InstallationInfo installation, Clock clock, ScheduledExecutorService executor) {
        this(new OnlineAccountGateway(accountService), store, installation, clock, executor);
        accountService.configureSync(store.accessStore(), installation.installationId(),
                () -> pause(accountService.restriction()), this::sessionChanged);
    }

    GameResultSyncService(AccountGateway accountService,
                          GameSyncStore store,
                          InstallationInfo installation,
                          Clock clock) {
        this(accountService, store, installation, clock, newExecutor());
    }

    private static ScheduledExecutorService newExecutor() {
        return Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "squares-result-sync");
            thread.setDaemon(true);
            return thread;
        });
    }

    GameResultSyncService(AccountGateway accountService, GameSyncStore store,
                          InstallationInfo installation, Clock clock,
                          ScheduledExecutorService executor) {
        this.accountService = accountService;
        this.store = store;
        this.installation = installation;
        this.clock = clock;
        this.executor = executor;
    }

    public void synchronizeInBackground() {
        synchronized (timerLock) {
            if (paused != null || !accountService.hasSession()) {
                return;
            }
            backgroundRequested.set(session);
        }
        startBackgroundWorker();
    }

    private void startBackgroundWorker() {
        if (!backgroundRunning.compareAndSet(false, true)) {
            return;
        }
        executor.execute(() -> {
            try {
                while (true) {
                    try {
                        synchronized (this) {
                            Object requested = backgroundRequested.getAndSet(null);
                            if (requested == null) {
                                return;
                            }
                            if (requested == session && paused == null && accountService.hasSession()) {
                                synchronize(null, false, requested);
                            }
                        }
                    } catch (AuthenticationException | StorageException ignored) {
                        // synchronizeNow records failures for manual and background runs.
                    }
                }
            } finally {
                backgroundRunning.set(false);
                if (backgroundRequested.get() != null) {
                    startBackgroundWorker();
                }
            }
        });
    }

    public SyncSummary synchronizeNow(boolean includeDeferred)
            throws AuthenticationException, StorageException {
        Object initial = session;
        long requested = pauseVersion;
        synchronized (this) {
            SyncRestriction stopped = paused;
            if (stopped != null && requested != pauseVersion) {
                throw stopped.failure();
            }
            return synchronize(null, includeDeferred, initial);
        }
    }

    public void synchronizeVerified(OnlineAccount account) throws AuthenticationException, StorageException {
        synchronize(account, false, session);
    }

    private synchronized SyncSummary synchronize(OnlineAccount verified, boolean includeDeferred, Object initial)
            throws AuthenticationException, StorageException {
        long before = pauseVersion;
        try {
            UUID playerId;
            synchronized (accountService.sessionLock()) {
                if (initial != session) {
                    throw new AuthenticationException(
                            cz.humblej.squares.ui.Messages.ONLINE_SESSION_EXPIRED, null, true);
                }
                if (paused == SyncRestriction.REVOKED && accountService.revoked()) {
                    throw SyncRestriction.REVOKED.failure();
                }
                playerId = verified == null ? accountService.getPlayerId() : verified.playerId();
                accountService.registerFor(playerId, installation);
                accountService.requireOwner(playerId);
                paused = null;
            }
            SyncSummary summary = synchronizeOnce(playerId, includeDeferred);
            Instant next = summary.nextRetry();
            if (summary.pendingPeer() > 0) {
                Instant peerCheck = clock.instant().plusSeconds(300);
                if (next == null || peerCheck.isBefore(next)) {
                    next = peerCheck;
                }
            }
            synchronized (timerLock) {
                if (initial == session && paused == null) {
                    transientFailures = 0;
                    scheduleWakeup(next);
                }
            }
            return summary;
        } catch (StorageException failure) {
            Diagnostics.failure(Diagnostics.Event.SYNC_STORAGE);
            throw failure;
        } catch (AuthenticationException failure) {
            Diagnostics.failure(Diagnostics.Event.SYNC_REQUEST, failure);
            synchronized (timerLock) {
                // A personal request can already have installed its own restriction
                // (including a legacy HTTP 200). Never overwrite that decision.
                if (initial == session && before == pauseVersion) {
                    if (failure.httpStatus() == 403) {
                        pause(SyncRestriction.from(failure));
                    } else if (!failure.sessionExpired() && !isPermanent(failure)
                            && failure.httpStatus() != 401) {
                        // Coalesce triggers queued during the failed manual attempt.
                        backgroundRequested.set(null);
                        scheduleWakeup(nextAttempt(++transientFailures));
                    }
                }
            }
            throw failure;
        }
    }

    private void scheduleWakeup(Instant next) {
        synchronized (timerLock) {
            long generation = ++timerGeneration;
            if (wakeup != null) {
                wakeup.cancel(false);
                wakeup = null;
            }
            if (next != null) {
                long delay = Math.max(1000L, next.toEpochMilli() - clock.millis());
                wakeup = executor.schedule(() -> {
                    synchronized (GameResultSyncService.this) {
                        synchronized (timerLock) {
                            if (generation != timerGeneration) {
                                return;
                            }
                            // Only a current timer (access check or transient retry)
                            // can reopen the gate. Every attempt starts with /me.
                            paused = null;
                            synchronizeInBackground();
                        }
                    }
                }, delay, TimeUnit.MILLISECONDS);
            }
        }
    }

    private SyncSummary synchronizeOnce(UUID playerId, boolean includeDeferred)
            throws AuthenticationException, StorageException {
        store.recoverInterruptedSync(playerId);

        while (true) {
            accountService.requireOwner(playerId);
            OutboxEvent event = store.claimNext(
                    playerId, Instant.now(clock), includeDeferred);
            if (event == null) {
                break;
            }

            GameResult game;
            try {
                game = GameResultCodec.decode(event.payload());
            } catch (IOException exception) {
                Diagnostics.failure(Diagnostics.Event.SYNC_DECODE);
                store.markDead(event.eventId(), "Invalid result");
                continue;
            }

            try {
                GameSubmissionStatus status = accountService.submitGame(
                        game, event.submittedBySeat(), playerId,
                        installation.installationId(), event.coreVersion());
                store.markSent(event.eventId(), status, Instant.now(clock));
            } catch (AuthenticationException exception) {
                if (exception.httpStatus() == 403) {
                    store.markRetry(event.eventId(), SyncRestriction.from(exception).name(), clock.instant());
                    throw exception;
                }
                if (isPermanent(exception)) {
                    Diagnostics.failure(Diagnostics.Event.SUBMISSION_REJECTED, exception);
                    store.markDead(event.eventId(), "HTTP " + exception.httpStatus());
                    continue;
                }
                store.markRetry(event.eventId(), exception.httpStatus() == 0
                                ? "Request failed" : "HTTP " + exception.httpStatus(),
                        nextAttempt(event.attempts()));
                throw exception;
            }
        }
        for (UUID gameId : store.findPendingPeerSubmissions(playerId, 25)) {
            accountService.requireOwner(playerId);
            GameSubmissionStatus status = accountService.getGameSubmission(gameId);
            store.markSent(gameId, status, Instant.now(clock));
        }
        return store.summary(playerId);
    }

    public SyncSummary summary(OnlineAccount account) throws StorageException {
        return store.summary(account.playerId());
    }

    private Instant nextAttempt(int attempts) {
        int exponent = Math.max(0, Math.min(attempts - 1, 6));
        long seconds = Math.min(MAX_RETRY_SECONDS, 60L << exponent);
        return Instant.now(clock).plusSeconds(seconds);
    }

    private static boolean isPermanent(AuthenticationException exception) {
        int status = exception.httpStatus();
        return status >= 400 && status < 500 && status != 408 && status != 429
                && status != 401 && status != 403;
    }

    interface AccountGateway {
        boolean hasSession();

        default Object sessionLock() { return this; }

        default boolean revoked() { return true; }

        default void requireOwner(UUID playerId) throws AuthenticationException { }

        UUID getPlayerId() throws AuthenticationException;

        void registerFor(UUID playerId, InstallationInfo installation)
                throws AuthenticationException;

        GameSubmissionStatus submitGame(GameResult game,
                                        PlayerResult.Seat submittedBySeat,
                                        UUID playerId, UUID installationId, String coreVersion)
                throws AuthenticationException;

        GameSubmissionStatus getGameSubmission(UUID gameId)
                throws AuthenticationException;
    }

    private static final class OnlineAccountGateway implements AccountGateway {
        private final OnlineAccountService service;
        private UUID owner;

        @Override
        public Object sessionLock() {
            return service;
        }

        @Override
        public boolean revoked() {
            return service.restriction() == SyncRestriction.REVOKED;
        }

        @Override
        public void requireOwner(UUID playerId) throws AuthenticationException {
            service.requireOwner(playerId);
        }

        private OnlineAccountGateway(OnlineAccountService service) {
            this.service = service;
        }

        @Override
        public boolean hasSession() {
            return service.hasSession();
        }

        @Override
        public UUID getPlayerId() throws AuthenticationException {
            return service.getMe().playerId();
        }

        @Override
        public void registerFor(UUID playerId, InstallationInfo installation) throws AuthenticationException {
            synchronized (service) {
                owner = playerId;
                service.checkPlayer(owner);
                service.registerInstallation(installation);
            }
        }

        @Override
        public GameSubmissionStatus submitGame(
                GameResult game,
                PlayerResult.Seat submittedBySeat,
                UUID playerId, UUID installationId, String coreVersion) throws AuthenticationException {
            return service.submitGame(game, submittedBySeat, playerId, installationId, coreVersion);
        }

        @Override
        public GameSubmissionStatus getGameSubmission(UUID gameId)
                throws AuthenticationException {
            synchronized (service) {
                service.requireOwner(owner);
                return service.getGameSubmission(gameId);
            }
        }
    }
}
