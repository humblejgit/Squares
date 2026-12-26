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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import cz.humblej.squares.app.Diagnostics;
import cz.humblej.identity.client.AuthenticationException;
import cz.humblej.identity.model.InstallationInfo;
import cz.humblej.squares.auth.GameSubmissionStatus;
import cz.humblej.squares.auth.OnlineAccount;
import cz.humblej.squares.auth.OnlineAccountService;
import cz.humblej.squares.auth.RecoveryContext;
import cz.humblej.squares.auth.SyncRestriction;
import cz.humblej.squares.codec.GameResultCodec;
import cz.humblej.squares.model.GameResult;
import cz.humblej.squares.model.PlayerResult;
import cz.humblej.squares.persistence.GameSyncStore;
import cz.humblej.squares.persistence.GameSyncStore.TimeIssue;
import cz.humblej.squares.persistence.OutboxEvent;
import cz.humblej.squares.persistence.SqliteGameStore;
import cz.humblej.squares.persistence.StorageException;
import cz.humblej.squares.persistence.SyncSummary;
import cz.humblej.squares.ui.Messages;

public final class GameResultSyncService {
    private static final long MAX_RETRY_SECONDS = 3600L;
    private static final long ACCESS_CHECK_SECONDS = 300L;

    private final AccountGateway accountService;
    private final GameSyncStore store;
    private final InstallationInfo installation;
    private final Clock clock;
    private final ScheduledExecutorService executor;
    private ScheduledFuture<?> wakeup;
    private Instant wakeupAt;
    private int transientFailures;
    private volatile SyncRestriction paused;
    private volatile long pauseVersion;
    private volatile RecoveryContext continuation;
    private volatile long recoveryVersion;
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
            continuation = null;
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
            continuation = null;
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
                () -> pause(accountService.restriction()), this::sessionChanged, this::sessionIdentity, this::recovered);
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

    // Called with the account monitor held. Never take the batch monitor from this callback.
    private void recovered(RecoveryContext context) {
        synchronized (timerLock) {
            continuation = context;
            recoveryVersion++;
            pauseVersion++;
            paused = null;
            transientFailures = 0;
            backgroundRequested.set(null);
            scheduleWakeup(null);
        }
    }

    /** Consume the release once, then run ordinary preflight without forcing deferred submissions. */
    public synchronized boolean continueRecovery(RecoveryContext context)
            throws AuthenticationException, StorageException {
        Object initial;
        synchronized (timerLock) {
            if (context == null || context != continuation) {
                return false;
            }
            initial = session;
            continuation = null;
        }
        synchronize(null, false, initial);
        return true;
    }

    public void synchronizeInBackground() {
        synchronized (timerLock) {
            if (paused != null || continuation != null || !accountService.hasSession()) {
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
        return synchronizeNow(includeDeferred, session);
    }

    public SyncSummary synchronizeNow(boolean includeDeferred, Object initial)
            throws AuthenticationException, StorageException {
        long recovery = recoveryVersion;
        long requested = pauseVersion;
        synchronized (this) {
            if (recovery != recoveryVersion) {
                throw SyncRestriction.REVOKED.failure();
            }
            SyncRestriction stopped = paused;
            if (stopped != null && requested != pauseVersion) {
                throw stopped.failure();
            }
            return synchronize(null, includeDeferred, initial);
        }
    }

    public void synchronizeVerified(OnlineAccount account) throws AuthenticationException, StorageException {
        synchronizeVerified(account, session);
    }

    public void synchronizeVerified(OnlineAccount account, Object initial)
            throws AuthenticationException, StorageException {
        long recovery = recoveryVersion;
        synchronized (this) {
            if (recovery != recoveryVersion) {
                throw SyncRestriction.REVOKED.failure();
            }
            synchronize(account, false, initial);
        }
    }

    private synchronized SyncSummary synchronize(OnlineAccount verified, boolean includeDeferred, Object initial)
            throws AuthenticationException, StorageException {
        long before = pauseVersion;
        try {
            UUID playerId;
            synchronized (accountService.sessionLock()) {
                requireSession(initial);
                if (continuation != null) {
                    throw SyncRestriction.REVOKED.failure();
                }
                if (verified != null && !verified.belongsTo(initial)) {
                    throw new AuthenticationException(Messages.ONLINE_SESSION_EXPIRED, null, true);
                }
                if (paused == SyncRestriction.REVOKED) {
                    accountService.checkRevocation();
                }
                playerId = verified == null ? accountService.getPlayerId() : verified.playerId();
                accountService.registerFor(playerId, installation);
                accountService.requireOwner(playerId);
                paused = null;
            }
            SyncSummary summary = synchronizeOnce(playerId, includeDeferred, initial);
            Instant next = nextWakeup(summary);
            synchronized (timerLock) {
                requireSession(initial);
                if (paused == null) {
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
                if (initial == session && before == pauseVersion && continuation == null) {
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

    private Instant nextWakeup(SyncSummary summary) {
        Instant retry = summary.nextRetry();
        Instant peer = summary.nextPeer();
        Instant now = clock.instant();
        // Drain a backlog in bounded batches without a burst of immediate callbacks.
        if (peer != null && !peer.isAfter(now)) {
            peer = now.plusSeconds(30);
        }
        return peer != null && (retry == null || peer.isBefore(retry)) ? peer : retry;
    }

    public Object sessionIdentity() {
        return session;
    }

    private void scheduleWakeup(Instant next) {
        synchronized (timerLock) {
            long generation = ++timerGeneration;
            if (wakeup != null) {
                wakeup.cancel(false);
                wakeup = null;
            }
            wakeupAt = next;
            if (next != null) {
                long delay = Math.max(1000L, next.toEpochMilli() - clock.millis());
                wakeup = executor.schedule(() -> {
                    synchronized (GameResultSyncService.this) {
                        synchronized (timerLock) {
                            if (generation != timerGeneration) {
                                return;
                            }
                            // Consume this generation before the worker chooses its next deadline.
                            scheduleWakeup(null);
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

    private void requireSession(Object initial) throws AuthenticationException {
        if (initial != session) {
            throw new AuthenticationException(
                    Messages.ONLINE_SESSION_EXPIRED, null, true);
        }
    }

    private SyncSummary synchronizeOnce(UUID playerId, boolean includeDeferred, Object initial)
            throws AuthenticationException, StorageException {
        synchronized (accountService.sessionLock()) {
            requireSession(initial);
            accountService.requireOwner(playerId);
            store.recoverInterruptedSync(playerId);
        }

        Set<UUID> attempted = new HashSet<>();
        while (true) {
            // Keep the existing personal-request lock through local completion.
            // Release it between games so login changes need not wait for the full batch.
            synchronized (accountService.sessionLock()) {
                requireSession(initial);
                accountService.requireOwner(playerId);
                OutboxEvent event = store.claimNext(playerId, clock.instant(), includeDeferred, attempted);
                if (event == null) {
                    break;
                }
                if (!attempted.add(event.eventId())) {
                    throw new StorageException(Messages.SYNC_STATE_LOAD_FAILED);
                }
                submit(playerId, event, initial);
            }
        }
        long before = pauseVersion;
        List<UUID> peers;
        synchronized (accountService.sessionLock()) {
            requireSession(initial);
            accountService.requireOwner(playerId);
            peers = store.peerBatch(playerId, clock.instant(), includeDeferred, attempted, 25);
        }
        for (UUID gameId : peers) {
            synchronized (accountService.sessionLock()) {
                requireSession(initial);
                accountService.requireOwner(playerId);
                try {
                    if (!store.beginPeerCheck(playerId, gameId, clock.instant(), includeDeferred)) {
                        continue;
                    }
                    GameSubmissionStatus status = accountService.getGameSubmission(gameId);
                    requireSession(initial);
                    accountService.requireOwner(playerId);
                    store.markSent(playerId, gameId, status, clock.instant(), true);
                } catch (AuthenticationException failure) {
                    if (isPermanent(failure) && !failure.sessionExpired()) {
                        preserveRetry(playerId, initial, before, failure);
                    }
                    throw failure;
                } catch (StorageException failure) {
                    preserveRetry(playerId, initial, before, failure);
                    throw failure;
                }
            }
        }
        synchronized (accountService.sessionLock()) {
            requireSession(initial);
            accountService.requireOwner(playerId);
            return store.summary(playerId, clock.instant());
        }
    }

    // Preserve committed PUTs and other due peers. An interrupted GET cannot wake itself.
    private void preserveRetry(UUID playerId, Object initial, long before, Exception failure) {
        try {
            Instant retry = nextWakeup(store.summary(playerId, clock.instant()));
            synchronized (timerLock) {
                if (retry != null && initial == session && before == pauseVersion && paused == null
                        && (wakeupAt == null || retry.isBefore(wakeupAt))) {
                    scheduleWakeup(retry);
                }
            }
        } catch (StorageException | java.util.concurrent.RejectedExecutionException secondary) {
            failure.addSuppressed(secondary);
        }
    }

    private void submit(UUID playerId, OutboxEvent event, Object initial)
            throws AuthenticationException, StorageException {
        UUID id = event.eventId();
        GameResult game;
        try {
            game = GameResultCodec.decode(event.payload());
            if (!id.equals(game.gameId())) {
                throw new IOException("Game ID mismatch");
            }
        } catch (IOException exception) {
            Diagnostics.failure(Diagnostics.Event.SYNC_DECODE);
            store.markDead(playerId, id, "Invalid result");
            return;
        }

        GameSubmissionStatus status;
        try {
            status = accountService.submitGame(game, event.submittedBySeat(), playerId,
                    installation.installationId(), event.coreVersion());
        } catch (AuthenticationException exception) {
            int http = exception.httpStatus();
            if (http == 403) {
                // DELETED discards this session inside the locked request. The claim still belongs to it.
                store.markRetry(playerId, id, SyncRestriction.from(exception).name(), clock.instant(), null);
                throw exception;
            }
            requireSession(initial);
            if (http == 429 && "submission-deferred".equals(exception.problemCode())) {
                Instant retry = deferredUntil(exception.retryAfter(), event.attempts());
                store.markRetry(playerId, id, "HTTP 429", retry, TimeIssue.DEFERRED);
                return;
            }
            if (http == 429 && "submission-clock-skew".equals(exception.problemCode())) {
                store.markRetry(playerId, id, "HTTP 429", null, TimeIssue.CLOCK_SKEW);
                return;
            }
            if (isPermanent(exception)) {
                Diagnostics.failure(Diagnostics.Event.SUBMISSION_REJECTED, exception);
                store.markDead(playerId, id, "HTTP " + http);
                return;
            }
            store.markRetry(playerId, id, http == 0 ? "Request failed" : "HTTP " + http,
                    nextAttempt(event.attempts()), null);
            throw exception;
        }
        requireSession(initial);
        accountService.requireOwner(playerId);
        store.markSent(playerId, id, status, clock.instant(), false);
    }

    private Instant deferredUntil(String value, int attempts) {
        if (value != null && value.matches("0*[0-9]{1,3}")) {
            int seconds = Integer.parseInt(value);
            if (seconds >= 1 && seconds <= 300) {
                return clock.instant().plusSeconds(seconds);
            }
        }
        return nextAttempt(attempts);
    }

    public SyncSummary summary(OnlineAccount account) throws StorageException {
        return store.summary(account.playerId(), clock.instant());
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

        default void checkRevocation() throws AuthenticationException {
            throw SyncRestriction.REVOKED.failure();
        }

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
        public void checkRevocation() throws AuthenticationException {
            service.checkRevocation();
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
