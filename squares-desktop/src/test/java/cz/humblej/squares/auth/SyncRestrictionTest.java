package cz.humblej.squares.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import cz.humblej.identity.client.AuthenticationException;
import cz.humblej.identity.client.LoginAttempt;
import cz.humblej.identity.desktop.DelayedBrowser;
import cz.humblej.squares.ui.ClosingLogin;
import cz.humblej.identity.client.HttpTransport;
import cz.humblej.identity.client.OidcConfiguration;
import cz.humblej.identity.client.TokenSet;
import cz.humblej.identity.client.TokenStore;
import cz.humblej.identity.client.OidcTokenClient;
import cz.humblej.identity.model.InstallationInfo;
import cz.humblej.squares.model.GameResult;
import cz.humblej.squares.model.PlayerProfile;
import cz.humblej.squares.model.PlayerResult;
import cz.humblej.squares.persistence.LocalDatabase;
import cz.humblej.squares.persistence.OutboxEvent;
import cz.humblej.squares.persistence.SyncSummary;
import cz.humblej.squares.persistence.SqliteGameStore;
import cz.humblej.squares.persistence.SqlitePlayerIdentityStore;
import cz.humblej.squares.persistence.SqliteProfileStore;
import cz.humblej.squares.persistence.SqliteStatisticsStore;
import cz.humblej.squares.sync.GameResultSyncService;
import cz.humblej.squares.codec.GameResultCodec;
import cz.humblej.squares.persistence.GameStore;
import cz.humblej.squares.persistence.GameResultRecorder;
import cz.humblej.squares.ui.Messages;
import cz.humblej.squares.ui.RecoveryHarness;
import javax.swing.SwingUtilities;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class SyncRestrictionTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private static final Instant NOW = Instant.parse("2026-09-10T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String[] PROBLEMS = {
            "account-blocked", "account-deleted", "installation-revoked",
            "installation-not-registered", "unknown", ""
    };
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> trace = new CopyOnWriteArrayList<>();
    private final List<String> accepted = new CopyOnWriteArrayList<>();
    private final List<String> submissions = new CopyOnWriteArrayList<>();
    private final List<UUID> games = new ArrayList<>();
    private final UUID owner = UUID.randomUUID();
    private volatile UUID current = owner;
    private UUID loginPlayer;
    private volatile String meBody;
    private final List<String> submittedIds = new CopyOnWriteArrayList<>();
    private volatile boolean unauthorizedOnce;
    private boolean cancelLogin;
    private volatile boolean failRefresh;
    private volatile String verificationBody;
    private volatile String verificationType = "application/json; charset=UTF-8";
    private volatile String verificationPath;
    private int refreshes;
    private volatile String deny;
    private volatile String problem;
    private volatile boolean peer;
    private volatile int deniedStatus = 403;
    private volatile CountDownLatch arrived;
    private final CountDownLatch release = new CountDownLatch(1);
    private final UUID other = UUID.randomUUID();
    private HttpServer server;
    private LocalDatabase db;
    private SqliteGameStore store;
    private SqlitePlayerIdentityStore links;
    private InstallationInfo installation;
    private PlayerProfile profile;
    private Tokens tokens;
    private OnlineAccountService account;
    private GameResultSyncService sync;
    private ScheduledThreadPoolExecutor executor;
    private volatile long scheduledMillis;

    @Before
    public void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/me", this::respond);
        server.start();
    }

    @After
    public void stop() {
        if (executor != null) {
            executor.shutdownNow();
        }
        server.stop(0);
    }

    private void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath().substring("/api/v1/me".length());
        String operation = path.isEmpty() ? "me" : path.substring(1).split("/")[0];
        String body;
        if ("game-submissions".equals(operation)) {
            String id = path.substring(path.lastIndexOf('/') + 1);
            if ("PUT".equals(exchange.getRequestMethod())) {
                operation = "put";
                submittedIds.add(id);
                submissions.add(mapper.readTree(exchange.getRequestBody()).toString());
            } else {
                operation = "status";
            }
            body = "{\"gameId\":\"" + id + "\",\"submissionStatus\":\""
                    + (peer ? "PENDING_PEER" : "ACCEPTED") + "\",\"verificationStatus\":\"UNVERIFIED\","
                    + "\"ranked\":false,\"receivedAt\":\"" + NOW + "\",\"updatedAt\":\"" + NOW + "\"}";
        } else if ("installations".equals(operation) && "GET".equals(exchange.getRequestMethod())) {
            operation = "verify";
            verificationPath = exchange.getRequestURI().toString();
            body = verificationBody == null ? allowedJson() : verificationBody;
            if (verificationType != null) {
                exchange.getResponseHeaders().add("Content-Type", verificationType);
            }
            if (deniedStatus == 302) {
                exchange.getResponseHeaders().add("Location", "/api/v1/me");
            }
        } else if ("installations".equals(operation)) {
            body = "{\"installationId\":\"" + installation.installationId() + "\"}";
        } else {
            body = "{\"accountStatus\":\"ACTIVE\",\"playerId\":\"" + current + "\"}";
        }
        if ("me".equals(operation) && meBody != null) {
            body = meBody;
        }
        requests.add(operation);
        trace.add((current.equals(owner) ? "A " : "B ") + exchange.getRequestMethod() + " "
                + ("put".equals(operation) || "status".equals(operation) ? "game-submissions" : operation));
        int status = "profile".equals(operation) ? 404 : 200;
        if (operation.equals(deny) && (!"put".equals(operation) || submissions.size() == 2)) {
            status = deniedStatus;
            body = problem;
            if (arrived != null) {
                arrived.countDown();
                try {
                    if (!release.await("verify".equals(operation) ? 35 : 10, TimeUnit.SECONDS)) {
                        throw new IOException("Timed out waiting for concurrent request");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
        }
        if (unauthorizedOnce && ("installations".equals(operation) || "verify".equals(operation))) {
            unauthorizedOnce = false;
            status = 401;
            body = "";
        }
        if ("put".equals(operation) && "hold-game".equals(deny)) {
            arrived.countDown();
            try {
                if (!release.await(15, TimeUnit.SECONDS)) {
                    throw new IOException("Game barrier timed out");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
        }
        if (status == 200 && "put".equals(operation)) {
            accepted.add(path.substring(path.lastIndexOf('/') + 1));
        }
        if (status == 0) {
            exchange.close();
            return;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (java.io.OutputStream stream = exchange.getResponseBody()) {
            stream.write(bytes);
        }
    }

    private void setupQueue() throws Exception {
        db = new LocalDatabase(folder.newFolder().toPath().resolve("test.db"));
        db.initialize();
        links = new SqlitePlayerIdentityStore(db);
        profile = new SqliteProfileStore(db).create("Test");
        installation = InstallationInfo.windows(links.getOrCreateInstallationId(), "4.7.1");
        links.link(profile.id(), owner, installation.installationId());
        tokens = new Tokens();
        current = owner;
        trace.clear();
        accepted.clear();
        requests.clear();
        submissions.clear();
        submittedIds.clear();
        games.clear();
        reopen();
        for (int index = 0; index < 3; index++) {
            save(profile, index);
        }
    }

    private void save(PlayerProfile local, int index) throws Exception {
        Instant end = NOW.minusSeconds(100 - index);
        UUID id = UUID.randomUUID();
        games.add(id);
        assertTrue(store.save(new GameResult(id, end.minusSeconds(120), end,
                GameResult.Mode.LOCAL, GameResult.FinishReason.BOARD_FULL, 5, 5, 120, 120,
                false, null, PlayerResult.forProfile(PlayerResult.Seat.RED, local,
                8, 50, PlayerResult.Outcome.WIN), PlayerResult.guest(PlayerResult.Seat.BLUE,
                "Guest", 4, 60, PlayerResult.Outcome.LOSS))));
    }

    private void reopen() throws Exception {
        if (executor != null) {
            executor.shutdownNow();
        }
        db = new LocalDatabase(db.path());
        db.initialize();
        store = new SqliteGameStore(db);
        executor = new ScheduledThreadPoolExecutor(1) {
            @Override
            public java.util.concurrent.ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
                if (delay > 0) {
                    scheduledMillis = unit.toMillis(delay);
                }
                return super.schedule(task, delay, unit);
            }
        };
        executor.setRemoveOnCancelPolicy(true);
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        OidcConfiguration configuration = new OidcConfiguration(
                base.resolve("/issuer"), base.resolve("/api/v1"), "squares-desktop");
        account = new OnlineAccountService(configuration, new Login(),
                tokens, new HttpTransport(), mapper, CLOCK);
        sync = new GameResultSyncService(account, store, installation, CLOCK, executor);
    }

    private void deny(String operation, String code) {
        deny = operation;
        problem = code.isEmpty() ? "" : "{\"code\":\"" + code + "\",\"detail\":\"PRIVATE_DETAIL\"}";
    }

    private AuthenticationException rejected() throws Exception {
        try {
            sync.synchronizeNow(true);
            throw new AssertionError("Expected restricted access");
        } catch (AuthenticationException e) {
            assertEquals(403, e.httpStatus());
            assertFalse(e.getMessage().contains("PRIVATE_DETAIL"));
            return e;
        }
    }

    private List<String> rows(String expression) throws Exception {
        List<String> result = new ArrayList<>();
        try (Connection connection = db.open(); Statement query = connection.createStatement();
             ResultSet rs = query.executeQuery("SELECT " + expression + " FROM outbox ORDER BY created_at")) {
            while (rs.next()) {
                result.add(rs.getString(1));
            }
        }
        return result;
    }

    private List<String> contents() throws Exception {
        return rows("event_id || aggregate_id || payload || core_version || created_at");
    }

    private void checkRows(String... expected) throws Exception {
        assertEquals(Arrays.asList(expected), rows("state || attempts"));
        assertFalse(rows("last_error").toString().contains("PRIVATE_DETAIL"));
        assertEquals(games.size(), store.countGames());
        assertEquals(installation.installationId(), links.getOrCreateInstallationId());
    }

    private void restart(boolean replace) throws Exception {
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        // LocalDatabase opens per operation. Only the DB file and synthetic persisted credentials survive.
        Tokens restored = new Tokens();
        if (replace) {
            current = other;
        } else {
            TokenSet saved = tokens.load();
            restored.value = new TokenSet(saved.getAccessToken(), null, null, NOW.plusSeconds(900));
        }
        tokens = restored;
        links = new SqlitePlayerIdentityStore(new LocalDatabase(db.path()));
        installation = InstallationInfo.windows(links.getOrCreateInstallationId(), "4.7.1");
        reopen();
    }

    private boolean revoked(UUID id) throws Exception {
        return store.accessStore().revoked(id, installation.installationId());
    }

    private void sql(String command) throws Exception {
        try (Connection c = db.open(); Statement s = c.createStatement()) {
            s.execute(command);
        }
    }

    @Test
    public void unresolvedManualRetryRequiresFreshIdentityAndRegistration() throws Exception {
        setupQueue();
        deny("me", "installation-revoked");
        rejected();
        sync.synchronizeInBackground();
        executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(Arrays.asList("me"), requests);
        assertFalse(revoked(null));
        deny("installations", "installation-revoked");
        rejected();
        assertEquals(Arrays.asList("me", "me", "profile", "installations"), requests);
        assertTrue(revoked(owner));
        assertTrue(submissions.isEmpty());
        deny = null;
        meBody = statusBody("DELETED");
        try {
            account.getMe();
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(200, expected.httpStatus());
            assertEquals(SyncRestriction.DELETED, account.restriction());
        }
        assertFalse(account.hasSession());
        assertTrue(revoked(owner));
        checkRows("PENDING0", "PENDING0", "PENDING0");
    }

    @Test
    public void unresolvedReplacement() throws Exception { unresolved("replacement"); }
    @Test
    public void unresolvedSame() throws Exception { unresolved("same"); }
    @Test
    public void unresolvedLogin() throws Exception { unresolved("login"); }
    @Test
    public void unresolvedOffline() throws Exception { unresolved("offline"); }

    private void unresolved(String mode) throws Exception {
        setupQueue();
        deny("me", "installation-revoked");
        rejected();
        assertFalse(revoked(null));
        assertEquals(SyncRestriction.REVOKED, account.restriction());
        checkRows("PENDING0", "PENDING0", "PENDING0");
        deny = null;
        if ("login".equals(mode)) {
            account.login();
        } else {
            restart(!"same".equals(mode));
            if ("offline".equals(mode)) {
                deny("me", "");
                deniedStatus = 503;
                try {
                    sync.synchronizeNow(true);
                    fail();
                } catch (AuthenticationException expected) {
                    assertEquals(503, expected.httpStatus());
                }
                assertTrue(submissions.isEmpty());
                deniedStatus = 403;
                deny = null;
                restart(false);
            }
        }
        sync.synchronizeNow(true);
        assertTrue(trace.contains("A GET me"));
        assertTrue(trace.contains((current.equals(owner) ? "A" : "B") + " PUT installations"));
        assertFalse(revoked(current));
        assertFalse(revoked(null));
        if (current.equals(owner)) {
            checkRows("SENT1", "SENT1", "SENT1");
        } else {
            checkRows("PENDING0", "PENDING0", "PENDING0");
        }
    }

    private void rejectWrites(boolean ignore) throws Exception {
        sql("CREATE TRIGGER reject_sync BEFORE INSERT ON app_settings WHEN NEW.key LIKE 'sync.revoked.%' "
                + "BEGIN SELECT RAISE(" + (ignore ? "IGNORE" : "ABORT,'PRIVATE_DETAIL'") + "); END");
    }

    @Test
    public void storageRegistrationDeniedAgain() throws Exception { failedSave(false, false, false); }
    @Test
    public void storageRegistrationAllowedAgain() throws Exception { failedSave(false, false, true); }
    @Test
    public void storageSecondPut() throws Exception { failedSave(true, false, true); }
    @Test
    public void storageIgnoredInsert() throws Exception { failedSave(false, true, true); }
    @Test
    public void storageIgnoredDuringBatch() throws Exception { failedSave(true, true, false); }

    private void failedSave(boolean batch, boolean ignore, boolean allowedAfterRestart) throws Exception {
        setupQueue();
        List<String> original = contents();
        rejectWrites(ignore);
        deny(batch ? "put" : "installations", "installation-revoked");
        AuthenticationException failure = rejected();
        assertEquals(SyncRestriction.REVOKED, account.restriction());
        assertFalse(revoked(owner));
        String visible = account.failureMessage(failure);
        assertEquals(visible, failure.getMessage());
        cz.humblej.squares.ui.MessagesTest.assertRevocationWarning(account, failure);
        assertEquals(SyncRestriction.REVOKED.message() + " " + Messages.text("SYNC_REVOCATION_SAVE_FAILED"), visible);
        assertEquals(visible, account.failureMessage(new AuthenticationException("generic")));
        assertFalse(visible.contains(db.path().toString()));
        assertFalse(visible.contains("PRIVATE_DETAIL"));
        assertTrue(visible.contains(SyncRestriction.REVOKED.message()));
        assertEquals(batch ? 2 : 0, submissions.size());
        assertEquals(batch ? 1 : 0, accepted.size());
        if (batch) {
            checkRows("SENT1", "RETRY1", "PENDING0");
        } else {
            checkRows("PENDING0", "PENDING0", "PENDING0");
        }
        int count = requests.size();
        rejected();
        sync.synchronizeInBackground();
        executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(count, requests.size());
        assertEquals(visible, account.restrictionMessage());
        sql("DROP TRIGGER reject_sync");
        restart(false);
        if (allowedAfterRestart) {
            deny = null;
            sync.synchronizeNow(true);
            checkRows("SENT1", batch ? "SENT2" : "SENT1", "SENT1");
            assertEquals(3, accepted.size());
            if (batch) {
                assertEquals(submissions.get(1), submissions.get(2));
            }
        } else {
            deny("installations", "installation-revoked");
            rejected();
            assertTrue(revoked(owner));
            assertEquals(batch ? 1 : 0, accepted.size());
        }
        assertEquals(Arrays.asList("me", "profile", "installations"), requests.subList(count, count + 3));
        assertEquals(original, contents());
        assertEquals(allowedAfterRestart ? 3 : (batch ? 1 : 0), new java.util.HashSet<>(accepted).size());
    }

    private void setting(String player, String value) throws Exception {
        sql("INSERT INTO app_settings(key,value) VALUES ('sync.revoked." + player + "."
                + installation.installationId() + "','" + value + "')");
    }

    private void storageUnavailable(String message) throws Exception {
        try {
            sync.synchronizeNow(true);
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(message, expected.getMessage());
        }
        assertFalse(requests.contains("installations"));
        assertTrue(submissions.isEmpty());
        checkRows("PENDING0", "PENDING0", "PENDING0");
    }

    @Test
    public void legacyMarkerCleanupCanBeInterruptedWithoutTransferringOwner() throws Exception {
        setupQueue();
        setting("current-session", "1");
        store.accessStore().revoke(owner, installation.installationId());
        sql("CREATE TRIGGER keep_marker BEFORE DELETE ON app_settings "
                + "WHEN OLD.key LIKE 'sync.revoked.current-session.%' BEGIN SELECT RAISE(IGNORE); END");
        restart(true);
        storageUnavailable(Messages.SYNC_STATE_SAVE_FAILED);
        assertTrue(revoked(null));
        assertTrue(revoked(owner));
        assertFalse(revoked(other));
        sql("DROP TRIGGER keep_marker");
        restart(false);
        sync.synchronizeNow(true);
        assertFalse(revoked(null));
        assertTrue(revoked(owner));
        assertFalse(revoked(other));
        assertTrue(trace.contains("B PUT installations"));
        assertTrue(submissions.isEmpty());
    }

    @Test
    public void readErrorNeverMeansAllowedAndRecoveryRequiresFreshPreflight() throws Exception {
        setupQueue();
        account.getMe();
        sql("ALTER TABLE app_settings RENAME TO inaccessible");
        try {
            sync.synchronizeNow(true);
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(Messages.SYNC_STATE_LOAD_FAILED, expected.getMessage());
        } finally {
            sql("ALTER TABLE inaccessible RENAME TO app_settings");
        }
        assertFalse(requests.contains("installations"));
        checkRows("PENDING0", "PENDING0", "PENDING0");
        requests.clear();
        sync.synchronizeNow(true);
        assertEquals(Arrays.asList("me", "profile", "installations", "put", "put", "put"), requests);
        checkRows("SENT1", "SENT1", "SENT1");
    }

    @Test
    public void invalidSettingIsNeitherPermissionNorOverwritten() throws Exception {
        setupQueue();
        setting(owner.toString(), "unexpected");
        storageUnavailable(Messages.SYNC_STATE_LOAD_FAILED);
        try {
            store.accessStore().revoke(owner, installation.installationId());
            fail();
        } catch (cz.humblej.squares.persistence.StorageException expected) {
            assertEquals(Messages.SYNC_STATE_SAVE_FAILED, expected.getMessage());
        }
        try (Connection c = db.open(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT value FROM app_settings WHERE key LIKE 'sync.revoked.%'")) {
            assertTrue(rs.next());
            assertEquals("unexpected", rs.getString(1));
        }
    }

    @Test
    public void silentPostInsertCorruptionRollsBackAndValidFlagIsIdempotent() throws Exception {
        setupQueue();
        sql("CREATE TRIGGER corrupt AFTER INSERT ON app_settings WHEN NEW.key LIKE 'sync.revoked.%' "
                + "BEGIN UPDATE app_settings SET value='bad' WHERE key=NEW.key; END");
        deny("installations", "installation-revoked");
        rejected();
        assertFalse(revoked(owner));
        assertTrue(account.restrictionMessage().contains(Messages.text("SYNC_REVOCATION_SAVE_FAILED")));
        sql("DROP TRIGGER corrupt");
        rejected();
        assertTrue(revoked(owner));
        rejectWrites(false);
        store.accessStore().revoke(owner, installation.installationId());
        assertTrue(revoked(owner));
        assertEquals(Arrays.asList("me", "profile", "installations"), requests);
    }

    private void loginRevokedOwner() throws Exception {
        loginPlayer = owner;
        try {
            account.login();
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(SyncRestriction.REVOKED, SyncRestriction.from(expected));
        }
    }

    @Test
    public void unsavedRevocationSurvivesAccountSwitchAndRetryOnlyWritesSqlite() throws Exception {
        setupQueue();
        rejectWrites(true);
        deny("installations", "installation-revoked");
        rejected();
        String warning = account.restrictionMessage();
        deny = null;
        account.logout();
        sync.synchronizeVerified(account.login());
        assertNull(account.restrictionMessage());
        assertTrue(trace.contains("B PUT installations"));
        assertTrue(submissions.isEmpty());
        account.logout();
        loginRevokedOwner();
        assertEquals(warning, account.restrictionMessage());
        assertFalse(revoked(owner));
        int count = requests.size();
        sql("DROP TRIGGER reject_sync");
        rejected();
        assertEquals(count, requests.size());
        assertEquals(SyncRestriction.REVOKED.message(), account.restrictionMessage());
        assertTrue(revoked(owner));
        assertFalse(revoked(other));
        links.unlink(profile.id());
        links.link(profile.id(), owner, installation.installationId());
        account.logout();
        loginRevokedOwner();
        restart(false);
        rejected();
        assertEquals(count + 2, requests.size());
        checkRows("PENDING0", "PENDING0", "PENDING0");
        save(profile, 5);
        checkRows("PENDING0", "PENDING0", "PENDING0", "PENDING0");
        UUID x = installation.installationId();
        installation = InstallationInfo.windows(UUID.randomUUID(), "4.7.1");
        reopen();
        account.getMe();
        account.registerInstallation(installation);
        assertFalse(revoked(owner));
        assertTrue(store.accessStore().revoked(owner, x));
        assertEquals(3, java.util.Collections.frequency(requests, "installations"));
    }

    @Test
    public void secondUnauthorizedStopsAfterOneRefreshWithoutCreatingRestriction() throws Exception {
        setupQueue();
        deny("installations", "installation-revoked");
        deniedStatus = 401;
        try {
            sync.synchronizeNow(true);
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(401, expected.httpStatus());
        }
        assertEquals(1, refreshes);
        assertEquals(Arrays.asList("me", "profile", "installations", "installations"), requests);
        assertNull(account.restriction());
        assertFalse(revoked(owner));
        assertTrue(executor.getQueue().isEmpty());
        checkRows("PENDING0", "PENDING0", "PENDING0");
    }

    @Test
    public void refreshKeepsGenerationAndRevocationWhileBlockedTimerCannotClearIt() throws Exception {
        setupQueue();
        Object generation = sync.sessionIdentity();
        unauthorizedOnce = true;
        deny("installations", "installation-revoked");
        rejected();
        assertSame(generation, sync.sessionIdentity());
        assertEquals(1, refreshes);
        assertEquals(Arrays.asList("me", "profile", "installations", "installations"), requests);
        assertTrue(revoked(owner));
        deny("leaderboards", "account-blocked");
        try {
            account.getMyCasualLeaderboardEntry();
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(SyncRestriction.BLOCKED, SyncRestriction.from(expected));
        }
        assertEquals(300000L, scheduledMillis);
        deny = null;
        fireTimer();
        assertTrue(revoked(owner));
        assertEquals(SyncRestriction.REVOKED, account.restriction());
        assertTrue(submissions.isEmpty());
        assertEquals(2, java.util.Collections.frequency(requests, "installations"));
        assertTrue(executor.getQueue().isEmpty());
    }

    @Test
    public void queuedWorkAndVerifiedAccountCannotCrossABA() throws Exception {
        setupQueue();
        OnlineAccount old = account.getMe();
        Object initial = sync.sessionIdentity();
        CountDownLatch waiting = new CountDownLatch(1);
        Future<?> barrier = executor.submit(() -> {
            waiting.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        });
        try {
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
            sync.synchronizeInBackground();
            account.logout();
            assertEquals(other, account.login().playerId());
            account.logout();
            loginPlayer = owner;
            OnlineAccount fresh = account.login();
            assertNotSame(initial, sync.sessionIdentity());
            int count = requests.size();
            release.countDown();
            barrier.get(5, TimeUnit.SECONDS);
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            try {
                sync.synchronizeNow(true, initial);
                fail();
            } catch (AuthenticationException stale) {
                assertTrue(stale.sessionExpired());
            }
            try {
                sync.synchronizeVerified(old);
                fail();
            } catch (AuthenticationException stale) {
                assertTrue(stale.sessionExpired());
            }
            assertEquals(count, requests.size());
            sync.synchronizeVerified(fresh);
            checkRows("SENT1", "SENT1", "SENT1");
        } finally {
            release.countDown();
        }
    }

    @Test
    public void revocationCompletesBeforeNextLoginAndDoesNotPauseIt() throws Exception {
        setupQueue();
        deny("installations", "installation-revoked");
        arrived = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch waiting = new CountDownLatch(1);
        try {
            Future<AuthenticationException> old = workers.submit(this::rejected);
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            Future<OnlineAccount> login = workers.submit(() -> {
                waiting.countDown();
                return account.login();
            });
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
            assertFalse(login.isDone());
            sync.synchronizeInBackground();
            release.countDown();
            assertEquals(SyncRestriction.REVOKED, SyncRestriction.from(old.get(10, TimeUnit.SECONDS)));
            OnlineAccount next = login.get(10, TimeUnit.SECONDS);
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals(Arrays.asList("A GET me", "A GET profile", "A PUT installations",
                    "B GET me", "B GET profile"), trace);
            assertTrue(revoked(owner));
            assertFalse(revoked(other));
            deny = null;
            sync.synchronizeVerified(next);
            assertNull(account.restrictionMessage());
            checkRows("PENDING0", "PENDING0", "PENDING0");
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    public void revokedPeerCheckNeverRepeatsOrChangesReceipts() throws Exception {
        setupQueue();
        peer = true;
        sync.synchronizeNow(false);
        deny("status", "installation-revoked");
        rejectWrites(false);
        rejected();
        int count = requests.size();
        sync.synchronizeInBackground();
        executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        rejected();
        assertEquals(count, requests.size());
        assertEquals(1, java.util.Collections.frequency(requests, "status"));
        assertEquals(3L, store.summary(owner, NOW).pendingPeer());
        checkRows("SENT1", "SENT1", "SENT1");
    }

    private String allowedJson() {
        return "{\"playerId\":\"" + current + "\",\"installationId\":\""
                + installation.installationId() + "\",\"status\":\"ALLOWED\"}";
    }

    private RecoveryContext stopped() throws Exception {
        setupQueue();
        deny("installations", "installation-revoked");
        rejected();
        deny = null;
        requests.clear();
        trace.clear();
        return account.recoveryContext();
    }

    @Test
    public void recoveryContextAfterRestartNeedsNeitherProfileNorRegistration() throws Exception {
        stopped();
        restart(false);
        assertNull(account.recoveryContext());
        rejected();
        RecoveryContext context = account.recoveryContext();
        assertEquals(owner, context.playerId());
        assertEquals(installation.installationId(), context.installationId());
        // Cancel by discarding the context. Ordinary operations must never perform verification.
        sync.synchronizeInBackground();
        executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        rejected();
        assertEquals(Arrays.asList("me"), requests);
        assertTrue(revoked(owner));
        checkRows("PENDING0", "PENDING0", "PENDING0");
        assertEquals(RecoveryResult.RESTORED, account.verifyRecovery(account.recoveryContext()));
        assertEquals(Arrays.asList("me", "verify"), requests);
    }

    @Test
    public void recoveryChangesOnlyOneFlagAndContinuesOnce() throws Exception {
        RecoveryContext context = stopped();
        UUID x = installation.installationId();
        UUID y = UUID.randomUUID();
        store.accessStore().revoke(other, x);
        store.accessStore().revoke(owner, y);
        List<String> original = contents();
        assertEquals(RecoveryResult.RESTORED, account.verifyRecovery(context));
        assertEquals("/api/v1/me/installations/" + x, verificationPath);
        assertEquals(Arrays.asList("A GET verify"), trace);
        assertNull(account.restriction());
        assertNull(account.recoveryContext());
        assertEquals(original, contents());
        checkRows("PENDING0", "PENDING0", "PENDING0");
        SqliteGameStore reopened = new SqliteGameStore(new LocalDatabase(db.path()));
        assertFalse(reopened.accessStore().revoked(owner, x));
        assertTrue(reopened.accessStore().revoked(other, x));
        assertTrue(reopened.accessStore().revoked(owner, y));
        assertEquals(RecoveryResult.STALE, account.verifyRecovery(context));
        assertTrue(sync.continueRecovery(context));
        assertFalse(sync.continueRecovery(context));
        assertEquals(Arrays.asList("verify", "me", "profile", "installations", "put", "put", "put"), requests);
        assertEquals(3, submissions.size());
        assertEquals(3, new java.util.HashSet<>(accepted).size());
        checkRows("SENT1", "SENT1", "SENT1");
    }

    private void verifyDenied(RecoveryResult expected) throws Exception {
        RecoveryContext context = account.recoveryContext();
        assertNotNull(context);
        assertEquals(expected, account.verifyRecovery(context));
        assertEquals(RecoveryResult.STALE, account.verifyRecovery(context));
        assertFalse(sync.continueRecovery(context));
        assertTrue(revoked(owner));
        assertTrue(submissions.isEmpty());
        assertFalse(requests.contains("installations"));
    }

    @Test
    public void recoveryStrictJsonAndMedia() throws Exception {
        stopped();
        String ok = allowedJson();
        String p = owner.toString();
        String x = installation.installationId().toString();
        for (String invalid : Arrays.asList("", "null", "[]", "{}", "true", "{", ok + " {}",
                ok.replace("{", "{\"extra\":1,"), ok.replace("{", "{\"status\":\"ALLOWED\","),
                ok.replace("\"status\":\"ALLOWED\"", "\"other\":\"ALLOWED\""),
                ok.replace("\"ALLOWED\"", "null"), ok.replace("\"ALLOWED\"", "true"),
                ok.replace("ALLOWED", "allowed"), ok.replace("ALLOWED", "ALLOWED "),
                ok.replace(p, other.toString()), ok.replace(x, other.toString()),
                ok.replace(p, "1-1-1-1-1"), ok.replace(x, "1-1-1-1-1"),
                ok.replace("\"" + p + "\"", "123"), ok.replace("\"" + x + "\"", "[]"))) {
            verificationBody = invalid;
            verifyDenied(RecoveryResult.UNVERIFIED);
        }
        verificationBody = ok;
        for (String media : Arrays.asList(null, "text/json", "text/html", "application/problem+json",
                "application/jsonp", "application/json, text/plain", "application/json; charset=utf-8, text/plain",
                "application/json; invalid")) {
            verificationType = media;
            verifyDenied(RecoveryResult.UNVERIFIED);
        }
        verificationType = "Application/JSON; charset=\"utf-8\"";
        verificationBody = ok.replace(p, p.toUpperCase(java.util.Locale.ROOT))
                .replace(x, x.toUpperCase(java.util.Locale.ROOT));
        assertEquals(RecoveryResult.RESTORED, account.verifyRecovery(account.recoveryContext()));
        assertEquals(29, requests.size());
        assertEquals(java.util.Collections.singleton("verify"), new java.util.HashSet<>(requests));
    }

    @Test
    public void recoveryStatusAndStableCodeMustAgree() throws Exception {
        stopped();
        for (int status : new int[]{201, 202, 204, 301, 302, 304, 400, 403, 404, 405, 429, 500, 503}) {
            deny("verify", "unknown");
            deniedStatus = status;
            if (status < 300) {
                problem = allowedJson();
            }
            int count = requests.size();
            verifyDenied(RecoveryResult.UNVERIFIED);
            assertEquals(count + 1, requests.size());
        }
        deny("verify", "installation-not-registered");
        deniedStatus = 403;
        verifyDenied(RecoveryResult.UNVERIFIED);
        deniedStatus = 404;
        verifyDenied(RecoveryResult.NOT_REGISTERED);
        deny("verify", "installation-revoked");
        deniedStatus = 403;
        verifyDenied(RecoveryResult.REVOKED);
        assertEquals(SyncRestriction.REVOKED, account.restriction());
        assertTrue(executor.getQueue().isEmpty());
        server.stop(0);
        verifyDenied(RecoveryResult.UNVERIFIED);
    }

    @Test
    public void recoveryRefreshAndFinalUnauthorized() throws Exception {
        stopped();
        Object initial = sync.sessionIdentity();
        deny("verify", "installation-revoked");
        deniedStatus = 401;
        verifyDenied(RecoveryResult.LOGIN_REQUIRED);
        assertEquals(Arrays.asList("verify", "verify"), requests);
        assertEquals(1, refreshes);
        deny = null;
        unauthorizedOnce = true;
        assertEquals(RecoveryResult.RESTORED, account.verifyRecovery(account.recoveryContext()));
        assertSame(initial, sync.sessionIdentity());
        assertEquals(2, refreshes);
        assertEquals(4, requests.size());
    }

    @Test
    public void recoveryFailedRefreshKeepsBan() throws Exception {
        stopped();
        unauthorizedOnce = true;
        failRefresh = true;
        verifyDenied(RecoveryResult.LOGIN_REQUIRED);
        assertFalse(account.hasSession());
        assertEquals(Arrays.asList("verify"), requests);
        assertNull(account.recoveryContext());
    }

    @Test
    public void recoveryBlockedTimerCannotLiftBanAndDeletionDiscardsSession() throws Exception {
        stopped();
        deny("verify", "account-blocked");
        verifyDenied(RecoveryResult.BLOCKED);
        assertNull(account.recoveryContext());
        assertEquals(300000L, scheduledMillis);
        deny = null;
        fireTimer();
        assertEquals(Arrays.asList("verify", "me"), requests);
        assertEquals(SyncRestriction.REVOKED, account.restriction());
        tokens.fail = true;
        deny("verify", "account-deleted");
        verifyDenied(RecoveryResult.DELETED);
        assertTrue(store.accessStore().discardSession());
        assertFalse(account.hasSession());
        assertEquals(SyncRestriction.DELETED, account.restriction());
        checkRows("PENDING0", "PENDING0", "PENDING0");
    }

    @Test
    public void recoveryMustPersistPendingDecisionBeforeGet() throws Exception {
        setupQueue();
        rejectWrites(true);
        deny("installations", "installation-revoked");
        rejected();
        deny = null;
        RecoveryContext first = account.recoveryContext();
        assertEquals(RecoveryResult.STORAGE_ERROR, account.verifyRecovery(first));
        assertEquals(RecoveryResult.STALE, account.verifyRecovery(first));
        assertEquals(Arrays.asList("me", "profile", "installations"), requests);
        requests.clear();
        assertTrue(account.restrictionMessage().contains(Messages.text("SYNC_REVOCATION_SAVE_FAILED")));
        sql("DROP TRIGGER reject_sync");
        deny("verify", "unknown");
        verifyDenied(RecoveryResult.UNVERIFIED);
        assertTrue(revoked(owner));
        deny = null;
        assertEquals(RecoveryResult.RESTORED, account.verifyRecovery(account.recoveryContext()));
        assertFalse(revoked(owner));
        assertTrue(submissions.isEmpty());
    }

    @Test
    public void recoveryRejectsFailedDeleteAndReinsert() throws Exception {
        stopped();
        for (String action : Arrays.asList("BEFORE DELETE ON app_settings BEGIN SELECT RAISE(ABORT,'PRIVATE_DETAIL');",
                "BEFORE DELETE ON app_settings BEGIN SELECT RAISE(IGNORE);",
                "AFTER DELETE ON app_settings BEGIN INSERT INTO app_settings VALUES (OLD.key,OLD.value);")) {
            sql("CREATE TRIGGER reject_removal " + action + " END");
            verifyDenied(RecoveryResult.STORAGE_ERROR);
            assertFalse(account.restrictionMessage().contains("PRIVATE_DETAIL"));
            sql("DROP TRIGGER reject_removal");
        }
        assertEquals(3, requests.size());
        assertEquals(RecoveryResult.RESTORED, account.verifyRecovery(account.recoveryContext()));
        assertFalse(revoked(owner));
    }

    @Test
    public void recoveryRejectsUnreadableInvalidOrMissingFlag() throws Exception {
        RecoveryContext first = stopped();
        sql("ALTER TABLE app_settings RENAME TO inaccessible");
        try {
            assertEquals(RecoveryResult.STORAGE_ERROR, account.verifyRecovery(first));
        } finally {
            sql("ALTER TABLE inaccessible RENAME TO app_settings");
        }
        assertTrue(requests.isEmpty());
        sql("UPDATE app_settings SET value='invalid' WHERE key LIKE 'sync.revoked.%'");
        assertEquals(RecoveryResult.STORAGE_ERROR, account.verifyRecovery(account.recoveryContext()));
        assertTrue(requests.isEmpty());
        sql("UPDATE app_settings SET value='1' WHERE key LIKE 'sync.revoked.%'");
        deny("verify", "");
        deniedStatus = 200;
        problem = allowedJson();
        arrived = new CountDownLatch(1);
        Future<RecoveryResult> result = executor.submit(() -> account.verifyRecovery(account.recoveryContext()));
        try {
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            // An independent writer must be able to commit during HTTP.
            sql("DELETE FROM app_settings WHERE key LIKE 'sync.revoked.%'");
        } finally {
            release.countDown();
        }
        assertEquals(RecoveryResult.STORAGE_ERROR, result.get(10, TimeUnit.SECONDS));
        deny = null;
        account.logout();
        loginRevokedOwner();
        assertTrue(revoked(owner));
        assertTrue(submissions.isEmpty());
        assertEquals(RecoveryResult.RESTORED, account.verifyRecovery(account.recoveryContext()));
    }

    @Test
    public void recoveryOldContextCannotCrossABAOrNewRevocation() throws Exception {
        RecoveryContext old = stopped();
        account.logout();
        account.login();
        account.logout();
        loginRevokedOwner();
        assertEquals(RecoveryResult.STALE, account.verifyRecovery(old));
        assertFalse(requests.contains("verify"));
        RecoveryContext beforeNewDenial = account.recoveryContext();
        deny("leaderboards", "installation-revoked");
        try {
            account.getMyCasualLeaderboardEntry();
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(SyncRestriction.REVOKED, SyncRestriction.from(expected));
        }
        assertEquals(RecoveryResult.STALE, account.verifyRecovery(beforeNewDenial));
        assertFalse(requests.contains("verify"));
        assertTrue(revoked(owner));
    }

    private RecoveryContext holdVerification() throws Exception {
        RecoveryContext context = stopped();
        deny("verify", "");
        deniedStatus = 200;
        problem = allowedJson();
        arrived = new CountDownLatch(1);
        return context;
    }

    @Test
    public void recoveryLoginWaitsAndInvalidatesContinuation() throws Exception {
        RecoveryContext context = holdVerification();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch started = new CountDownLatch(1);
        try {
            Future<RecoveryResult> first = workers.submit(() -> account.verifyRecovery(context));
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            Future<OnlineAccount> login = workers.submit(() -> {
                started.countDown();
                return account.login();
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertFalse(login.isDone());
            release.countDown();
            assertEquals(RecoveryResult.RESTORED, first.get(10, TimeUnit.SECONDS));
            assertEquals(other, login.get(10, TimeUnit.SECONDS).playerId());
            assertFalse(sync.continueRecovery(context));
            assertEquals(Arrays.asList("A GET verify", "B GET me", "B GET profile"), trace);
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    public void recoveryDoubleConfirmationAndRacingManualCannotStartBatch() throws Exception {
        RecoveryContext context = holdVerification();
        ExecutorService workers = Executors.newFixedThreadPool(3);
        CountDownLatch started = new CountDownLatch(2);
        try {
            Future<RecoveryResult> first = workers.submit(() -> account.verifyRecovery(context));
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            Future<RecoveryResult> second = workers.submit(() -> {
                started.countDown();
                return account.verifyRecovery(context);
            });
            Future<?> manual = workers.submit(() -> {
                started.countDown();
                try {
                    sync.synchronizeNow(true);
                    fail();
                } catch (AuthenticationException expected) {
                    assertTrue(expected.sessionExpired() || expected.httpStatus() == 403);
                }
                return null;
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            sync.synchronizeInBackground();
            release.countDown();
            assertEquals(RecoveryResult.RESTORED, first.get(10, TimeUnit.SECONDS));
            assertEquals(RecoveryResult.STALE, second.get(10, TimeUnit.SECONDS));
            manual.get(10, TimeUnit.SECONDS);
            assertEquals(Arrays.asList("verify"), requests);
            // A manual request that arrives just after commit must not consume or cancel continuation.
            rejected();
            sync.synchronizeInBackground();
            assertEquals(Arrays.asList("verify"), requests);
            assertTrue(sync.continueRecovery(context));
            assertFalse(sync.continueRecovery(context));
            assertEquals(3, accepted.size());
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    public void recoveryNewRevokeBeforeRegistrationOrDuringBatch() throws Exception {
        for (String operation : Arrays.asList("installations", "put")) {
            RecoveryContext context = stopped();
            List<String> original = contents();
            assertEquals(RecoveryResult.RESTORED, account.verifyRecovery(context));
            deny(operation, "installation-revoked");
            try {
                sync.continueRecovery(context);
                fail();
            } catch (AuthenticationException expected) {
                assertEquals(SyncRestriction.REVOKED, SyncRestriction.from(expected));
            }
            assertTrue(revoked(owner));
            assertFalse(sync.continueRecovery(context));
            assertEquals(RecoveryResult.STALE, account.verifyRecovery(context));
            assertEquals(original, contents());
            if ("put".equals(operation)) {
                assertEquals(2, submissions.size());
                assertEquals(1, accepted.size());
                checkRows("SENT1", "RETRY1", "PENDING0");
            } else {
                assertTrue(submissions.isEmpty());
                checkRows("PENDING0", "PENDING0", "PENDING0");
            }
        }
    }

    @Test
    public void recoveryTransientRegistrationFailureKeepsNormalRetry() throws Exception {
        RecoveryContext context = stopped();
        assertEquals(RecoveryResult.RESTORED, account.verifyRecovery(context));
        deny("installations", "temporary");
        deniedStatus = 503;
        try {
            sync.continueRecovery(context);
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(503, expected.httpStatus());
        }
        assertFalse(sync.continueRecovery(context));
        assertEquals(60000L, scheduledMillis);
        deny = null;
        fireTimer();
        assertEquals(1, java.util.Collections.frequency(requests, "verify"));
        assertEquals(3, accepted.size());
    }

    @Test
    public void recoveryReadTimeoutDoesNotRetryOrRelease() throws Exception {
        RecoveryContext context = holdVerification();
        Future<RecoveryResult> check = executor.submit(() -> account.verifyRecovery(context));
        try {
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            assertEquals(RecoveryResult.UNVERIFIED, check.get(30, TimeUnit.SECONDS));
            assertFalse(sync.continueRecovery(context));
            assertTrue(revoked(owner));
            assertEquals(Arrays.asList("verify"), requests);
        } finally {
            release.countDown();
        }
    }

    @Test
    public void recoveryMissingFlagBeforeGetFailsClosedAcrossLogin() throws Exception {
        RecoveryContext context = stopped();
        sql("DELETE FROM app_settings WHERE key LIKE 'sync.revoked.%'");
        assertEquals(RecoveryResult.STORAGE_ERROR, account.verifyRecovery(context));
        assertTrue(requests.isEmpty());
        account.logout();
        loginRevokedOwner();
        assertTrue(revoked(owner));
        assertEquals(Arrays.asList("me"), requests);
    }

    @Test
    public void recoveryWithoutPlayerOrAfterAnotherDenialCannotStartWork() throws Exception {
        setupQueue();
        deny("me", "installation-revoked");
        rejected();
        assertNull(account.recoveryContext());
        assertEquals(RecoveryResult.STALE, account.verifyRecovery(null));
        assertEquals(Arrays.asList("me"), requests);
        deny("installations", "installation-revoked");
        rejected();
        deny = null;
        RecoveryContext context = account.recoveryContext();
        assertEquals(RecoveryResult.RESTORED, account.verifyRecovery(context));
        deny("leaderboards", "installation-revoked");
        try {
            account.getMyCasualLeaderboardEntry();
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(SyncRestriction.REVOKED, SyncRestriction.from(expected));
        }
        assertFalse(sync.continueRecovery(context));
        assertEquals(RecoveryResult.STALE, account.verifyRecovery(context));
        assertTrue(revoked(owner));
        assertEquals(1, java.util.Collections.frequency(requests, "verify"));
        assertTrue(submissions.isEmpty());
    }

    @Test
    public void dialogCancelThenConfirmAfterRestart() throws Exception {
        stopped();
        restart(false);
        rejected();
        RecoveryHarness cancel = new RecoveryHarness();
        cancel.click(account, sync, false);
        assertEquals(0, cancel.starts.get());
        assertEquals(Arrays.asList("me"), requests);
        assertTrue(revoked(owner));
        RecoveryHarness action = new RecoveryHarness();
        action.release.countDown();
        action.click(account, sync, true);
        action.await("RESTORED/DONE");
        assertEquals(Arrays.asList("me", "verify", "me", "profile", "installations", "put", "put", "put"), requests);
        assertEquals(3, accepted.size());
    }

    @Test
    public void dialogCloseDuringVerification() throws Exception {
        holdVerification();
        RecoveryHarness action = new RecoveryHarness();
        action.release.countDown();
        action.click(account, sync, true);
        assertTrue(arrived.await(10, TimeUnit.SECONDS));
        action.closeDuringWork(sync);
        release.countDown();
        action.await("RESTORED/DONE");
        checkAfterClose();
    }

    private void checkAfterClose() throws Exception {
        assertEquals(Arrays.asList("verify", "me", "profile", "installations", "put", "put", "put"), requests);
        sync.synchronizeNow(false);
        assertEquals(3, submissions.size());
        assertEquals(3, accepted.size());
        assertEquals(2, java.util.Collections.frequency(requests, "installations"));
    }

    @Test
    public void dialogCloseBetweenSteps() throws Exception {
        stopped();
        RecoveryHarness action = new RecoveryHarness();
        action.click(account, sync, true);
        assertTrue(action.beforeContinue.await(10, TimeUnit.SECONDS));
        action.closeDuringWork(sync);
        action.release.countDown();
        action.await("RESTORED/DONE");
        checkAfterClose();
    }

    @Test
    public void dialogCloseDuringBatch() throws Exception {
        stopped();
        deny = "hold-game";
        arrived = new CountDownLatch(1);
        RecoveryHarness action = new RecoveryHarness();
        action.release.countDown();
        action.click(account, sync, true);
        assertTrue(arrived.await(10, TimeUnit.SECONDS));
        action.closeDuringWork(sync);
        release.countDown();
        deny = null;
        action.await("RESTORED/DONE");
        checkAfterClose();
    }

    @Test
    public void dialogChangedLoginDoesNotContinue() throws Exception {
        stopped();
        RecoveryHarness action = new RecoveryHarness();
        action.click(account, sync, true);
        assertTrue(action.beforeContinue.await(10, TimeUnit.SECONDS));
        account.logout();
        account.login();
        account.logout();
        loginPlayer = owner;
        account.login();
        action.release.countDown();
        action.await("RESTORED/SKIPPED");
        assertFalse(requests.contains("installations"));
        assertTrue(submissions.isEmpty());
    }

    @Test
    public void dialogTransferFailureAndNewRevocation() throws Exception {
        for (int status : new int[]{403, 503}) {
            deniedStatus = 403;
            stopped();
            deny("installations", "installation-revoked");
            deniedStatus = status;
            RecoveryHarness action = new RecoveryHarness();
            action.release.countDown();
            action.click(account, sync, true);
            action.await("RESTORED/FAILED");
            assertEquals(status == 403, revoked(owner));
            assertEquals(Arrays.asList("verify", "me", "profile", "installations"), requests);
            if (status == 503) {
                assertEquals(60000L, scheduledMillis);
            }
        }
    }

    @Test
    public void dialogFailedCheckNeverRegisters() throws Exception {
        stopped();
        deny("verify", "installation-not-registered");
        deniedStatus = 404;
        RecoveryHarness action = new RecoveryHarness();
        action.click(account, sync, true);
        action.await("NOT_REGISTERED/null");
        assertEquals(Arrays.asList("verify"), requests);
        assertTrue(revoked(owner));
    }

    @Test
    public void dialogStorageWarningSurvivesFailedCheck() throws Exception {
        setupQueue();
        rejectWrites(true);
        deny("installations", "installation-revoked");
        rejected();
        RecoveryHarness action = new RecoveryHarness();
        action.click(account, sync, true);
        action.await("STORAGE_ERROR/null");
        assertNotNull(account.revocationWarning());
        assertEquals(Arrays.asList("me", "profile", "installations"), requests);
        assertTrue(submissions.isEmpty());
    }

    @Test
    public void dialogRetained() throws Exception {
        loginRequired(false);
    }

    @Test
    public void dialogLost() throws Exception {
        loginRequired(true);
    }

    private void loginRequired(boolean lost) throws Exception {
        stopped();
        Object initial = sync.sessionIdentity();
        deny("verify", "installation-revoked");
        deniedStatus = 401;
        failRefresh = lost;
        RecoveryHarness action = new RecoveryHarness();
        action.click(account, sync, true);
        action.await("LOGIN_REQUIRED/null");
        assertEquals(!lost, account.hasSession());
        if (!lost) assertSame(initial, sync.sessionIdentity());
        assertEquals(1, refreshes);
        assertEquals(lost ? Arrays.asList("verify") : Arrays.asList("verify", "verify"), requests);
        action.inspectLogin(account, profile, installation, !lost);
        if (!lost) {
            cancelLogin = true;
            try {
                account.login();
                fail("Expected cancellation");
            } catch (AuthenticationException cancelled) {
                assertSame(initial, sync.sessionIdentity());
                assertTrue(account.hasSession());
                assertEquals(SyncRestriction.REVOKED, account.restriction());
            }
            account.logout();
            assertFalse(account.hasSession());
        }
        assertTrue(revoked(owner));
        checkRows("PENDING0", "PENDING0", "PENDING0");
        assertEquals(lost ? 1 : 2, requests.size());
    }

    @Test public void dialogReopened() throws Exception { reopened("get"); }
    @Test public void dialogReopenedFailure() throws Exception { reopened("error"); }
    @Test public void dialogReopenedDuringPut() throws Exception { reopened("put"); }
    @Test public void dialogReopenedBetweenSteps() throws Exception { reopened("between"); }
    @Test public void dialogReopenedChangedAccount() throws Exception { reopened("switch"); }

    private void reopened(String phase) throws Exception {
        boolean between = phase.equals("between") || phase.equals("switch");
        if (between || phase.equals("put")) {
            stopped();
            if (!between) {
                deny = "hold-game";
                arrived = new CountDownLatch(1);
            }
        } else {
            holdVerification();
            if (phase.equals("error")) {
                deniedStatus = 503;
                OutboxEvent event = store.claimNext(owner, NOW, true);
                store.markRetry(owner, event.eventId(), "temporary", NOW.plusSeconds(60), null);
            }
        }
        RecoveryHarness action = new RecoveryHarness();
        List<String> original = contents();
        if (!between) action.release.countDown();
        action.click(account, sync, true);
        try {
            assertTrue((between ? action.beforeContinue : arrived).await(10, TimeUnit.SECONDS));
            action.closeDuringWork(sync);
            RecoveryHarness early = new RecoveryHarness();
            early.reopen(sync, true);
            action.reopen(sync, false);
            if (phase.equals("switch")) {
                account.logout();
                account.login();
                assertFalse(revoked(other));
            }
            deny = null;
            release.countDown();
            action.release.countDown();
            action.await(null);
            early.checkFinished(true);
            action.checkFinished(false);
            if (phase.equals("error")) {
                assertEquals(Arrays.asList("verify"), requests);
                assertTrue(revoked(owner));
                assertEquals(original, contents());
                assertEquals(NOW.plusSeconds(60), store.summary(owner).nextRetry());
                checkRows("RETRY1", "PENDING0", "PENDING0");
            } else if (phase.equals("switch")) {
                assertEquals(Arrays.asList("verify", "me", "profile"), requests);
                assertTrue(submissions.isEmpty());
                checkRows("PENDING0", "PENDING0", "PENDING0");
            } else {
                checkAfterClose();
            }
        } finally {
            release.countDown();
            action.release.countDown();
        }
    }

    @Test
    public void everyForbiddenPreflightLeavesAllRowsUntouched() throws Exception {
        List<String> sequence = Arrays.asList("me", "profile", "installations");
        for (String code : PROBLEMS) {
            for (String operation : sequence) {
                setupQueue();
                List<String> original = contents();
                deny(operation, code);
                rejected();
                assertEquals(sequence.subList(0, sequence.indexOf(operation) + 1), requests);
                checkRows("PENDING0", "PENDING0", "PENDING0");
                assertEquals(original, contents());
                assertEquals(!"account-deleted".equals(code), account.hasSession());
                assertTrue(submissions.isEmpty());
            }
        }
    }

    @Test
    public void secondSubmissionStopsBatchAndOnlyAuthorizedOwnerResumes() throws Exception {
        for (String code : PROBLEMS) {
            setupQueue();
            List<String> original = contents();
            deny("put", code);
            rejected();
            assertEquals(Arrays.asList("me", "profile", "installations", "put", "put"), requests);
            checkRows("SENT1", "RETRY1", "PENDING0");
            assertEquals(original, contents());
            assertEquals(3L, new SqliteStatisticsStore(db).findLocalLeaderboard().get(0).games());
            sync.synchronizeInBackground();
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals(5, requests.size());
            deny = null;
            reopen();
            if ("account-deleted".equals(code)) {
                assertFalse(account.hasSession());
                assertNull(tokens.value);
                sync.synchronizeInBackground();
                assertEquals(5, requests.size());
            } else if ("installation-revoked".equals(code)) {
                rejected();
                rejected();
                assertEquals(6, requests.size());
                assertEquals(1, java.util.Collections.frequency(requests, "installations"));
            } else {
                sync.synchronizeNow(false);
                checkRows("SENT1", "SENT2", "SENT1");
                assertEquals(4, submissions.size());
                assertEquals(submissions.get(1), submissions.get(2));
                assertTrue(submissions.get(2).contains(owner.toString()));
                assertTrue(submissions.get(2).contains("\"submittedBySeat\":\"RED\""));
                assertEquals(original, contents());
                assertEquals(10, requests.size());
            }
        }
    }

    @Test
    public void deletedAndRevokedAccountsDoNotTransferResultsToNewLogin() throws Exception {
        for (String code : Arrays.asList("account-deleted", "installation-revoked")) {
            setupQueue();
            deny("put", code);
            rejected();
            deny = null;
            current = UUID.randomUUID();
            tokens = new Tokens();
            reopen();
            links.unlink(profile.id());
            links.link(profile.id(), current, installation.installationId());
            save(profile, 4);
            sync.synchronizeNow(false);
            checkRows("SENT1", "RETRY1", "PENDING0", "SENT1");
            assertEquals(3, submissions.size());
            assertTrue(submissions.get(2).contains(current.toString()));
            assertFalse(submissions.get(2).contains(owner.toString()));
        }
    }

    @Test
    public void legacyRowsRequireEvidenceOfAnExistingLink() throws Exception {
        setupQueue();
        try (Connection connection = db.open(); Statement sql = connection.createStatement()) {
            sql.executeUpdate("DELETE FROM app_settings WHERE key LIKE 'outbox.owner.%'");
            sql.executeUpdate("UPDATE profile_server_links SET linked_at=(SELECT max(created_at) FROM outbox)");
        }
        sync.synchronizeNow(true);
        checkRows("PENDING0", "PENDING0", "SENT1");
        assertEquals(1, submissions.size());
        assertTrue(submissions.get(0).contains(owner.toString()));
    }

    @Test
    public void recordingFromSwingCommitsBeforeReturningOffTheEventThread() throws Exception {
        setupQueue();
        GameResult game = GameResultCodec.decode(rows("payload").get(0));
        AtomicBoolean saved = new AtomicBoolean();
        GameStore recording = new GameStore() {
            @Override public boolean save(GameResult result) {
                saved.set(!SwingUtilities.isEventDispatchThread());
                return true;
            }
            @Override public long countGames() { return 0; }
            @Override public long countPendingOutboxEvents() { return 0; }
        };
        SwingUtilities.invokeAndWait(() -> {
            new GameResultRecorder(null, recording).record(game);
            assertTrue(saved.get());
        });
    }

    @Test
    public void neverLinksPreviouslyUnlinkedGamesRetroactively() throws Exception {
        setupQueue();
        links.unlink(profile.id());
        save(profile, 4);
        links.link(profile.id(), owner, installation.installationId());
        sync.synchronizeNow(false);
        checkRows("SENT1", "SENT1", "SENT1", "PENDING0");
        assertEquals(3, submissions.size());
    }

    @Test
    public void statusFailureLeavesAlreadySentRowsIntact() throws Exception {
        setupQueue();
        peer = true;
        sync.synchronizeNow(false);
        deny("status", "account-blocked");
        rejected();
        checkRows("SENT1", "SENT1", "SENT1");
        assertEquals(3L, store.summary(owner, NOW).pendingPeer());
        assertEquals(1, java.util.Collections.frequency(requests, "status"));
        peer = false;
        deny = null;
        sync.synchronizeNow(true);
        assertEquals(0L, store.summary(owner, NOW).pendingPeer());
        assertEquals(3, submissions.size());
    }

    @Test
    public void failedClearIsReportedAndRestartDiscardsBeforeNetworkAccess() throws Exception {
        setupQueue();
        tokens.fail = true;
        deny("me", "account-deleted");
        assertTrue(rejected().getMessage().contains(Messages.text("SYNC_CLEAR_FAILED")));
        assertFalse(account.hasSession());
        assertNotNull(tokens.value);
        tokens.fail = false;
        deny = null;
        reopen();
        rejected();
        assertNull(tokens.value);
        assertFalse(account.hasSession());
        assertEquals(1, requests.size());
        checkRows("PENDING0", "PENDING0", "PENDING0");
    }

    @Test
    public void malformedProblemsDoNotSignOutOrExposeDetails() throws Exception {
        setupQueue();
        deny = "me";
        for (String body : Arrays.asList("", "{", "null", "{\"detail\":\"account-deleted\"}",
                "{\"code\":{}}", "{\"code\":\"account-deleted\"} trailing",
                "{\"code\":\"account-deleted\",\"code\":\"account-blocked\"}")) {
            problem = body;
            assertEquals(SyncRestriction.FORBIDDEN, SyncRestriction.from(rejected()));
            assertTrue(account.hasSession());
        }
        checkRows("PENDING0", "PENDING0", "PENDING0");
    }

    @Test
    public void personalLeaderboardRestrictionAlsoPausesBackgroundWork() throws Exception {
        setupQueue();
        deny("leaderboards", "account-deleted");
        try {
            account.getMyCasualLeaderboardEntry();
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(SyncRestriction.DELETED, SyncRestriction.from(expected));
        }
        assertFalse(account.hasSession());
        assertNull(tokens.value);
        sync.synchronizeInBackground();
        assertEquals(Arrays.asList("leaderboards"), requests);
        checkRows("PENDING0", "PENDING0", "PENDING0");
    }

    @Test
    public void oneTimerRechecksBlockedAccessWithoutAnotherGame() throws Exception {
        setupQueue();
        deny("put", "account-blocked");
        rejected();
        sync.synchronizeInBackground();
        assertEquals(1, executor.getQueue().size());
        Runnable timer = executor.getQueue().element();
        assertTrue(executor.remove(timer));
        deny = null;
        timer.run();
        executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        checkRows("SENT1", "SENT2", "SENT1");
        assertEquals(4, submissions.size());
        assertTrue(executor.getQueue().isEmpty());
    }

    @Test
    public void manualRetryCancelsObsoleteTimerAndRecoversInterruptedClaim() throws Exception {
        setupQueue();
        assertNotNull(store.claimNext(owner, NOW, false));
        reopen();
        deny("me", "account-blocked");
        rejected();
        checkRows("SENDING1", "PENDING0", "PENDING0");
        Runnable stale = executor.getQueue().element();
        deny = null;
        sync.synchronizeNow(true);
        stale.run();
        executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        checkRows("SENT2", "SENT1", "SENT1");
        assertEquals(2, java.util.Collections.frequency(requests, "me"));
    }

    @Test
    public void manualAndBackgroundRequestsDoNotRaceTheActiveBatch() throws Exception {
        setupQueue();
        deny("put", "account-blocked");
        arrived = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<AuthenticationException> manual = worker.submit(this::rejected);
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            sync.synchronizeInBackground();
            sync.synchronizeInBackground();
            release.countDown();
            assertEquals(403, manual.get(10, TimeUnit.SECONDS).httpStatus());
            executor.submit(() -> {}).get(10, TimeUnit.SECONDS);
            assertEquals(5, requests.size());
            checkRows("SENT1", "RETRY1", "PENDING0");
            assertEquals(1, executor.getQueue().size());
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    public void lateDeletionCannotClearTheNextLogin() throws Exception {
        setupQueue();
        deny("leaderboards", "account-deleted");
        arrived = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch started = new CountDownLatch(1);
        try {
            Future<Integer> old = workers.submit(() -> {
                try {
                    account.getMyCasualLeaderboardEntry();
                    return 200;
                } catch (AuthenticationException e) {
                    return e.httpStatus();
                }
            });
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            Future<OnlineAccount> login = workers.submit(() -> {
                started.countDown();
                return account.login();
            });
            assertTrue(started.await(10, TimeUnit.SECONDS));
            release.countDown();
            assertEquals(Integer.valueOf(403), old.get(10, TimeUnit.SECONDS));
            OnlineAccount next = login.get(10, TimeUnit.SECONDS);
            assertEquals(other, next.playerId());
            assertTrue(account.hasSession());
            assertNotNull(tokens.value);
            sync.synchronizeVerified(next);
            assertTrue(submissions.isEmpty());
            checkRows("PENDING0", "PENDING0", "PENDING0");
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    public void networkFailureAndTemporaryHttpErrorsDeferOnlyTheAffectedRow() throws Exception {
        for (int status : new int[]{408, 429, 503, 0}) {
            setupQueue();
            deny("put", "account-deleted");
            deniedStatus = status;
            try {
                sync.synchronizeNow(false);
                fail();
            } catch (AuthenticationException e) {
                assertEquals(status, e.httpStatus());
            }
            assertTrue(account.hasSession());
            assertNull(account.restriction());
            checkRows("SENT1", "RETRY1", "PENDING0");
            assertEquals(NOW.plusSeconds(60), store.summary(owner).nextRetry());
            deny = null;
            sync.synchronizeNow(false);
            checkRows("SENT1", "RETRY1", "SENT1");
            sync.synchronizeNow(true);
            checkRows("SENT1", "SENT2", "SENT1");
        }
    }

    @Test
    public void conflictStaysDeadAndDoesNotStopLaterGames() throws Exception {
        setupQueue();
        deny("put", "submission-payload-conflict");
        deniedStatus = 409;
        sync.synchronizeNow(false);
        reopen();
        sync.synchronizeNow(true);
        checkRows("SENT1", "DEAD1", "SENT1");
        assertEquals(3, submissions.size());
    }

    private PlayerProfile legacyGame(UUID blueOwner, UUID previous, String state) throws Exception {
        setupQueue();
        PlayerProfile blue = new SqliteProfileStore(db).create("Second");
        links.link(blue.id(), blueOwner, installation.installationId());
        UUID id = UUID.randomUUID();
        games.add(id);
        Instant end = NOW.minusSeconds(200);
        assertTrue(store.save(new GameResult(id, end.minusSeconds(120), end,
                GameResult.Mode.LOCAL, GameResult.FinishReason.BOARD_FULL, 5, 5, 120, 120,
                false, null, PlayerResult.forProfile(PlayerResult.Seat.RED, profile,
                8, 50, PlayerResult.Outcome.WIN), PlayerResult.forProfile(PlayerResult.Seat.BLUE,
                blue, 4, 60, PlayerResult.Outcome.LOSS))));
        try (Connection c = db.open(); Statement sql = c.createStatement()) {
            sql.executeUpdate("UPDATE profile_server_links SET linked_at=1");
            if (previous != null) {
                OutboxEvent event = store.claimNext(previous, NOW, false);
                assertEquals(id, event.eventId());
                assertEquals(previous.equals(blueOwner) ? PlayerResult.Seat.BLUE : PlayerResult.Seat.RED,
                        event.submittedBySeat());
                sql.executeUpdate("UPDATE outbox SET state='" + state + "', core_version='4.7.0', "
                        + "submission_status='PENDING_PEER' WHERE event_id='" + id + "'");
            }
            // A 4.7.0 installation retained the attempt but never stored the submitting seat.
            sql.executeUpdate("DELETE FROM app_settings WHERE key='outbox.owner." + id + "'");
        }
        return blue;
    }

    private void checkLegacyOrder(UUID previous, UUID next) throws Exception {
        legacyGame(other, previous, "RETRY");
        String original = contents().get(0);
        current = next;
        reopen();
        sync.synchronizeNow(true);
        assertFalse("Ambiguous game submitted by " + (next.equals(owner) ? "RED" : "BLUE"),
                submittedIds.contains(games.get(3).toString()));
        assertEquals(original, contents().get(0));
        assertEquals("RETRY1", rows("state || attempts").get(0));
        assertEquals(next.equals(owner) ? 3 : 0, submissions.size());
        assertTrue(executor.getQueue().isEmpty());
    }

    @Test
    public void legacyRedAttemptCannotMoveToBlue() throws Exception {
        checkLegacyOrder(owner, other);
    }

    @Test
    public void legacyBlueAttemptCannotMoveToRed() throws Exception {
        checkLegacyOrder(other, owner);
    }

    @Test
    public void disputesSurviveRecoveryUnlinkAndReopenWithoutPolling() throws Exception {
        for (String state : Arrays.asList("RETRY", "SENDING", "SENT", "PENDING")) {
            legacyGame(other, owner, state);
            String original = contents().get(0);
            store.recoverInterruptedSync();
            store.recoverInterruptedSync(other);
            assertEquals(3, store.summary(owner).pending());
            SyncSummary summary = store.summary(other);
            assertTrue(summary.needsReview());
            assertEquals(0, summary.pending() + summary.sending() + summary.sent() + summary.pendingPeer());
            assertNull(summary.nextRetry());
            assertTrue(store.peerBatch(owner, NOW, true, java.util.Collections.emptySet(), 25).isEmpty());
            assertTrue(store.peerBatch(other, NOW, true, java.util.Collections.emptySet(), 25).isEmpty());
            links.unlink(profile.id());
            assertNull(store.claimNext(other, NOW, true));
            links.link(profile.id(), UUID.randomUUID(), installation.installationId());
            current = other;
            reopen();
            assertTrue(sync.synchronizeNow(true).needsReview());
            assertEquals(Arrays.asList("me", "profile", "installations"), requests);
            assertEquals(original, contents().get(0));
            checkRows(state + "1", "PENDING0", "PENDING0", "PENDING0");
            assertTrue(executor.getQueue().isEmpty());
        }
    }

    @Test
    public void soleLegacySenderCanResumeWithOriginalBuildAndSeat() throws Exception {
        setupQueue();
        UUID id = games.get(0);
        try (Connection c = db.open(); Statement sql = c.createStatement()) {
            sql.executeUpdate("UPDATE profile_server_links SET linked_at=1");
            sql.executeUpdate("UPDATE outbox SET state='SENDING', attempts=1, core_version='4.7.0' "
                    + "WHERE event_id='" + id + "'");
            sql.executeUpdate("DELETE FROM app_settings WHERE key='outbox.owner." + id + "'");
        }
        String original = contents().get(0);
        reopen();
        assertFalse(sync.synchronizeNow(true).needsReview());
        checkRows("SENT2", "SENT1", "SENT1");
        assertEquals(original, contents().get(0));
        assertEquals(id.toString(), submittedIds.get(0));
        assertTrue(submissions.get(0).contains(owner.toString()));
        assertTrue(submissions.get(0).contains("\"submittedBySeat\":\"RED\""));
        assertTrue(submissions.get(0).contains("\"coreVersion\":\"4.7.0\""));
    }

    @Test
    public void twoSeatsOfOneAccountStillRequireReview() throws Exception {
        legacyGame(owner, owner, "RETRY");
        assertTrue(sync.synchronizeNow(true).needsReview());
        checkRows("RETRY1", "SENT1", "SENT1", "SENT1");
    }

    @Test
    public void unattemptedLegacyGamePinsFirstSenderAcrossRestart() throws Exception {
        legacyGame(other, null, "PENDING");
        OutboxEvent first = store.claimNext(other, NOW, true);
        assertEquals(games.get(3), first.eventId());
        assertEquals(first.eventId(), GameResultCodec.decode(first.payload()).gameId());
        assertEquals(PlayerResult.Seat.BLUE, first.submittedBySeat());
        assertEquals(1, first.attempts());
        store.markRetry(other, first.eventId(), "temporary", NOW, null);
        reopen();
        sync.synchronizeNow(true);
        assertFalse(submittedIds.contains(first.eventId().toString()));
        OutboxEvent retry = store.claimNext(other, NOW, true);
        assertEquals(first.eventId(), retry.eventId());
        assertEquals(first.payload(), retry.payload());
        assertEquals(first.coreVersion(), retry.coreVersion());
        assertEquals(first.submittedBySeat(), retry.submittedBySeat());
        assertEquals(2, retry.attempts());
    }

    @Test
    public void malformedSuccessNeverDeletesOrStartsBatch() throws Exception {
        setupQueue();
        String deleted = statusBody("DELETED");
        for (String body : Arrays.asList("{", "null", "{\"detail\":\"DELETED\"}",
                statusBody("active"), statusBody("UNKNOWN"), deleted.replace("\"DELETED\"", "null"),
                deleted.replace("\"DELETED\"", "{}"), deleted.replace(owner.toString(), "bad"),
                deleted + " {}", deleted.replace("{", "{\"accountStatus\":\"ACTIVE\","))) {
            meBody = body;
            requests.clear();
            try {
                sync.synchronizeNow(true);
                fail();
            } catch (AuthenticationException expected) {
                assertEquals(200, expected.httpStatus());
                assertNull(SyncRestriction.from(expected));
            }
            assertEquals(SyncRestriction.INVALID_ACCOUNT, account.restriction());
            assertTrue(account.hasSession());
            assertNotNull(tokens.value);
            assertEquals(Arrays.asList("me"), requests);
            assertTrue(executor.getQueue().isEmpty());
        }
        checkRows("PENDING0", "PENDING0", "PENDING0");
        meBody = null;
        sync.synchronizeNow(true);
        checkRows("SENT1", "SENT1", "SENT1");
    }

    private String statusBody(String status) {
        return "{\"accountStatus\":\"" + status + "\",\"playerId\":\"" + current + "\"}";
    }

    private void restrictedSuccess(String status, SyncRestriction expected) throws Exception {
        setupQueue();
        meBody = statusBody(status);
        try {
            sync.synchronizeNow(false);
        } catch (AuthenticationException e) {
            assertEquals(200, e.httpStatus());
        }
        assertEquals(Arrays.asList("me"), requests);
        assertEquals(expected, account.restriction());
        assertEquals(expected != SyncRestriction.DELETED, account.hasSession());
        checkRows("PENDING0", "PENDING0", "PENDING0");
    }

    @Test
    public void legacyBlockedStopsBeforeProfileAndRecovers() throws Exception {
        restrictedSuccess("BLOCKED", SyncRestriction.BLOCKED);
        assertEquals(300000L, scheduledMillis);
        assertEquals(1, executor.getQueue().size());
        reopen();
        try {
            sync.synchronizeNow(false);
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(200, expected.httpStatus());
        }
        meBody = null;
        fireTimer();
        checkRows("SENT1", "SENT1", "SENT1");
    }

    @Test
    public void legacyDeletedClearsSessionBeforeProfile() throws Exception {
        restrictedSuccess("DELETED", SyncRestriction.DELETED);
        assertNull(tokens.value);
        reopen();
        assertFalse(account.hasSession());
        meBody = null;
        sync.synchronizeVerified(account.login());
        assertTrue(submissions.isEmpty());
    }

    private void fireTimer() throws Exception {
        assertEquals(1, executor.getQueue().size());
        Runnable timer = executor.getQueue().element();
        assertTrue(executor.remove(timer));
        timer.run();
        executor.submit(() -> {}).get(10, TimeUnit.SECONDS);
    }

    private void retryRegistration(String code, boolean switchOwner) throws Exception {
        setupQueue();
        PlayerProfile second = new SqliteProfileStore(db).create("Second");
        links.link(second.id(), other, installation.installationId());
        save(second, 4);
        deny("installations", code);
        rejected();
        deny = null;
        if (switchOwner && account.hasSession()) {
            account.logout();
        }
        OnlineAccount checked = switchOwner ? account.login() : account.getMe();
        deny("installations", "temporary");
        deniedStatus = 503;
        try {
            sync.synchronizeVerified(checked);
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(503, expected.httpStatus());
        }
        deny = null;
        assertEquals(60000L, scheduledMillis);
        fireTimer();
        assertEquals(3, java.util.Collections.frequency(requests, "installations"));
        assertTrue(executor.getQueue().isEmpty());
        if (switchOwner) {
            checkRows("PENDING0", "PENDING0", "PENDING0", "SENT1");
            assertEquals(Arrays.asList(games.get(3).toString()), submittedIds);
            assertTrue(submissions.get(0).contains(other.toString()));
        } else {
            checkRows("SENT1", "SENT1", "SENT1", "PENDING0");
        }
    }

    @Test
    public void retryAfterRevokedOwnerSwitch() throws Exception {
        retryRegistration("installation-revoked", true);
        sync.synchronizeNow(true);
        assertEquals(1, submissions.size());
        current = owner;
        tokens = new Tokens();
        reopen();
        requests.clear();
        rejected();
        assertEquals(Arrays.asList("me"), requests);
        assertEquals(SyncRestriction.REVOKED, account.restriction());
    }

    @Test
    public void retryAfterDeletedOwnerSwitch() throws Exception {
        retryRegistration("account-deleted", true);
    }

    @Test
    public void retryAfterUnknownForbiddenAndManualCheck() throws Exception {
        retryRegistration("unknown", false);
    }

    @Test
    public void oldBlockedTimerAndConcurrentTriggerCannotDuplicateRetry() throws Exception {
        setupQueue();
        deny("me", "account-blocked");
        rejected();
        Runnable old = executor.getQueue().element();
        account.logout();
        assertTrue(((Future<?>) old).isCancelled());
        deny = null;
        OnlineAccount checked = account.login();
        deny("installations", "temporary");
        deniedStatus = 503;
        arrived = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> manual = worker.submit(() -> {
                try {
                    sync.synchronizeVerified(checked);
                    return 0;
                } catch (AuthenticationException e) {
                    return e.httpStatus();
                }
            });
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            sync.synchronizeInBackground();
            release.countDown();
            assertEquals(503, manual.get(10, TimeUnit.SECONDS).intValue());
            old.run();
            executor.submit(() -> {}).get(10, TimeUnit.SECONDS);
            assertEquals(1, java.util.Collections.frequency(requests, "installations"));
            deny = null;
            fireTimer();
            assertEquals(2, java.util.Collections.frequency(requests, "installations"));
            assertTrue(executor.getQueue().isEmpty());
            checkRows("PENDING0", "PENDING0", "PENDING0");
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test public void cancelLoginAfterSecondUnauthorized() throws Exception {
        cancelUnauthorized(false);
    }

    @Test public void cancelLoginAfterLostSession() throws Exception {
        cancelUnauthorized(true);
    }

    private void cancelUnauthorized(boolean lost) throws Exception {
        RecoveryContext context = stopped();
        deny("verify", "installation-revoked");
        deniedStatus = 401;
        failRefresh = lost;
        assertEquals(RecoveryResult.LOGIN_REQUIRED, account.verifyRecovery(context));
        assertEquals(!lost, account.hasSession());
        cancelAndCompare();
        assertEquals(lost ? 1 : 2, requests.size());
        assertTrue(revoked(owner));
    }

    @Test public void cancelDoesNotNotifySessionChange() throws Exception {
        setupQueue();
        java.util.concurrent.atomic.AtomicInteger events = new java.util.concurrent.atomic.AtomicInteger();
        account.configureSync(store.accessStore(), installation.installationId(), () -> {},
                events::incrementAndGet, sync::sessionIdentity, ignored -> {});
        cancelAndCompare();
        assertEquals(0, events.get());
        account.logout();
        assertEquals(1, events.get());
        cancelAndCompare();
        assertEquals(1, events.get());
    }

    @Test public void cancelSignedOutThenLoginAgain() throws Exception {
        setupQueue();
        account.logout();
        cancelAndCompare();
        assertFalse(account.hasSession());
        loginPlayer = owner;
        account.login();
        Object first = sync.sessionIdentity();
        cancelAndCompare();
        account.login();
        assertNotSame(first, sync.sessionIdentity());
    }

    @Test public void cancelPreservesRetrySentAndConfirmation() throws Exception {
        setupQueue();
        deny("put", "installation-revoked");
        rejected();
        deny = null;
        RecoveryContext context = account.recoveryContext();
        checkRows("SENT1", "RETRY1", "PENDING0");
        assertNotNull(rows("next_attempt_at").get(1));
        assertSame(context, account.recoveryContext());
        cancelAndCompare();
        assertSame(context, account.recoveryContext());
        assertTrue(revoked(owner));
        assertEquals(RecoveryResult.RESTORED, account.verifyRecovery(context));
    }

    @Test public void cancelPreservesMemoryOnlyBanAcrossAccounts() throws Exception {
        setupQueue();
        rejectWrites(true);
        deny("installations", "installation-revoked");
        rejected();
        deny = null;
        String warning = account.restrictionMessage();
        assertNotNull(account.revocationWarning());
        cancelAndCompare();
        assertFalse(revoked(owner));
        account.logout();
        account.login();
        assertNull(account.restriction());
        assertFalse(revoked(other));
        cancelAndCompare();
        account.logout();
        loginRevokedOwner();
        assertEquals(warning, account.restrictionMessage());
        assertFalse(revoked(owner));
    }

    private void cancelAndCompare() throws Exception {
        Object generation = sync.sessionIdentity();
        TokenSet saved = tokens.value;
        int writes = tokens.writes;
        String restriction = account.restrictionMessage();
        boolean session = account.hasSession();
        List<String> before = contents();
        List<String> state = rows("state || attempts || coalesce(next_attempt_at, -1)");
        List<String> traffic = new ArrayList<>(requests);
        java.time.Instant linked = links.findLink(profile.id()).linkedAt();
        CountDownLatch waiting = new CountDownLatch(1);
        LoginAttempt attempt = new LoginAttempt(waiting::countDown, () -> {});
        ExecutorService worker = Executors.newSingleThreadExecutor();
        waitForCancel = true;
        try {
            Future<?> result = worker.submit(() -> {
                try {
                    account.login(attempt);
                    fail();
                } catch (AuthenticationException e) {
                    assertTrue(e instanceof LoginAttempt.Cancelled);
                }
            });
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
            java.util.concurrent.FutureTask<Boolean> click = new java.util.concurrent.FutureTask<>(attempt::cancel);
            javax.swing.SwingUtilities.invokeLater(click);
            assertTrue(click.get(3, TimeUnit.SECONDS));
            result.get(5, TimeUnit.SECONDS);
        } finally {
            waitForCancel = false;
            worker.shutdownNow();
        }
        assertSame(generation, sync.sessionIdentity());
        assertSame(saved, tokens.value);
        assertEquals(writes, tokens.writes);
        assertEquals(session, account.hasSession());
        assertEquals(restriction, account.restrictionMessage());
        assertEquals(traffic, requests);
        assertEquals(before, contents());
        assertEquals(state, rows("state || attempts || coalesce(next_attempt_at, -1)"));
        assertEquals(linked, links.findLink(profile.id()).linkedAt());
        assertEquals(owner, links.findLink(profile.id()).playerId());
        assertEquals(installation.installationId(), links.findLink(profile.id()).installationId());
    }

    @Test public void earlyCloseDuringLauncher() throws Exception {
        browserRace("close");
    }

    @Test public void earlyResponseBeforeClose() throws Exception {
        browserRace("accept");
    }

    @Test public void earlyCloseDuringDiscovery() throws Exception {
        browserRace("discovery");
    }

    @Test public void earlyCloseBeforeServiceMonitor() throws Exception {
        browserRace("monitor");
    }

    private void browserRace(String phase) throws Exception {
        setupQueue();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        OidcConfiguration config = new OidcConfiguration(base.resolve("/issuer"), base.resolve("/api/v1"), "synthetic");
        DelayedBrowser browser = new DelayedBrowser(server, config, CLOCK);
        account = new OnlineAccountService(config, browser.client, tokens, new HttpTransport(), mapper, CLOCK);
        sync = new GameResultSyncService(account, store, installation, CLOCK, executor);
        deny("put", "installation-revoked");
        rejected();
        deny = null;
        RecoveryContext consent = account.recoveryContext();
        Object generation = sync.sessionIdentity();
        List<String> before = contents();
        List<String> deadlines = rows("next_attempt_at");
        TokenSet saved = tokens.value;
        int writes = tokens.writes;
        requests.clear();
        current = other;
        ClosingLogin login = new ClosingLogin();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch entering = new CountDownLatch(1);
            Future<Boolean> result;
            synchronized (account) {
                result = worker.submit(() -> {
                    entering.countDown();
                    try {
                        OnlineAccount value = account.login(login.attempt());
                        sync.synchronizeVerified(value);
                        return true;
                    } catch (LoginAttempt.Cancelled expected) {
                        return false;
                    }
                });
                assertTrue(entering.await(5, TimeUnit.SECONDS));
                if (phase.equals("monitor")) login.close();
            }
            if (!phase.equals("monitor")) {
                assertTrue(browser.discovery.await(5, TimeUnit.SECONDS));
                if (phase.equals("discovery")) login.close();
            }
            browser.allowDiscovery.countDown();
            boolean accepted = phase.equals("accept");
            if (accepted || phase.equals("close")) {
                assertTrue(browser.launch.tryAcquire(5, TimeUnit.SECONDS));
                if (!accepted) login.close();
                browser.respond();
                if (accepted) login.close();
                assertEquals(0, browser.exchanges.get());
            }
            browser.returnFromLaunch.countDown();
            boolean completed = result.get(10, TimeUnit.SECONDS);
            if (!accepted) {
                assertEquals(0, browser.exchanges.get());
                assertFalse(completed);
                assertEquals(phase.equals("close") ? 1 : 0, browser.launches.get());
                if (phase.equals("monitor")) assertEquals(1, browser.discovery.getCount());
                assertSame(saved, tokens.value);
                assertEquals(writes, tokens.writes);
                assertSame(generation, sync.sessionIdentity());
                assertSame(consent, account.recoveryContext());
                assertTrue(revoked(owner));
                assertTrue(requests.isEmpty());
                assertEquals(before, contents());
                assertEquals(deadlines, rows("next_attempt_at"));
                checkRows("SENT1", "RETRY1", "PENDING0");
                ClosingLogin next = new ClosingLogin();
                Future<OnlineAccount> retry = worker.submit(() -> account.login(next.attempt()));
                assertTrue(browser.launch.tryAcquire(5, TimeUnit.SECONDS));
                login.close();
                browser.respond();
                sync.synchronizeVerified(retry.get(10, TimeUnit.SECONDS));
            } else {
                assertTrue(completed);
            }
            assertEquals(1, browser.exchanges.get());
            assertEquals(writes + 1, tokens.writes);
            assertNotSame(generation, sync.sessionIdentity());
            assertEquals(Arrays.asList("me", "profile", "installations"), requests);
            assertTrue(revoked(owner));
            assertFalse(revoked(other));
            checkRows("SENT1", "RETRY1", "PENDING0");
        } finally {
            browser.allowDiscovery.countDown();
            browser.returnFromLaunch.countDown();
            worker.shutdownNow();
        }
    }

    private volatile boolean waitForCancel;

    private final class Login implements OidcTokenClient {
        @Override public TokenSet login(LoginAttempt attempt) throws AuthenticationException {
            if (!waitForCancel) return OidcTokenClient.super.login(attempt);
            attempt.browserOpened();
            try {
                attempt.timedOut(10000);
                throw new AssertionError("Expected local cancellation");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        }

        @Override public TokenSet login() throws AuthenticationException {
            if (cancelLogin) throw new AuthenticationException("Cancelled");
            current = loginPlayer == null ? other : loginPlayer;
            return new TokenSet(UUID.randomUUID().toString(), null, null, NOW.plusSeconds(900));
        }
        @Override public TokenSet refresh(TokenSet previous) throws AuthenticationException {
            assertFalse(unauthorizedOnce);
            refreshes++;
            if (failRefresh) {
                throw new AuthenticationException("PRIVATE_DETAIL", null, true);
            }
            return new TokenSet(UUID.randomUUID().toString(), null, null, NOW.plusSeconds(900));
        }
        @Override public void revoke(TokenSet tokens) { }
    }

    private static final class Tokens implements TokenStore {
        private TokenSet value = new TokenSet(UUID.randomUUID().toString(), null, null, NOW.plusSeconds(900));
        private boolean fail;
        private int writes;

        @Override public TokenSet load() { return value; }
        @Override public void save(TokenSet tokens) { writes++; value = tokens; }
        @Override public void clear() throws IOException {
            writes++;
            if (fail) {
                throw new IOException("PRIVATE_DETAIL");
            }
            value = null;
        }
    }
}
