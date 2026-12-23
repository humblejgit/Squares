package cz.humblej.squares.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import cz.humblej.identity.client.AuthenticationException;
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
import cz.humblej.squares.persistence.SyncSummary;
import cz.humblej.squares.persistence.SqliteGameStore;
import cz.humblej.squares.persistence.SqlitePlayerIdentityStore;
import cz.humblej.squares.persistence.SqliteProfileStore;
import cz.humblej.squares.sync.GameResultSyncService;
import cz.humblej.squares.persistence.StorageException;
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
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class SubmissionSyncTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private static final Instant NOW = Instant.parse("2026-09-10T12:00:00Z");
    private final UUID owner = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private volatile UUID current = owner;
    private volatile Instant now = NOW;
    private final Clock clock = new Clock() {
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        public Instant instant() { return now; }
    };
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<UUID> games = new ArrayList<>();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final List<String> payloads = new CopyOnWriteArrayList<>();
    private final ConcurrentLinkedQueue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final CountDownLatch arrived = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile boolean hold;
    private HttpServer server;
    private LocalDatabase db;
    private SqliteGameStore store;
    private SqlitePlayerIdentityStore links;
    private InstallationInfo installation;
    private PlayerProfile profile;
    private OnlineAccountService account;
    private GameResultSyncService sync;
    private ScheduledThreadPoolExecutor executor;
    private ScheduledFuture<?> timer;
    private Runnable wakeup;
    private long delayMillis;
    private int refreshes;

    @Before
    public void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/me", this::respond);
        server.start();
        db = new LocalDatabase(folder.newFolder().toPath().resolve("test.db"));
        db.initialize();
        links = new SqlitePlayerIdentityStore(db);
        profile = new SqliteProfileStore(db).create("Test");
        installation = InstallationInfo.windows(links.getOrCreateInstallationId(), "4.7.1");
        links.link(profile.id(), owner, installation.installationId());
        reopen();
    }

    @Test
    public void manualGetAndQueuedBackgroundDoNotDoubleCheckTheSameDeadline() throws Exception {
        pendingGames(1);
        now = NOW.plusSeconds(300);
        hold = true;
        pendingReply(NOW);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Runnable stale = wakeup;
            Future<SyncSummary> manual = worker.submit(() -> sync.synchronizeNow(true));
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            sync.synchronizeInBackground();
            release.countDown();
            assertEquals(1, manual.get(10, TimeUnit.SECONDS).pendingPeer());
            drain();
            stale.run();
            drain();
            assertEquals(Arrays.asList("GET0"), calls);
            assertLiveTimer(300000);
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    public void failedGetScheduleWritePreservesPreviousAckAndCanRetry() throws Exception {
        pendingGames(1);
        Instant due = NOW.plusSeconds(300);
        now = due;
        execute("CREATE TRIGGER reject_refresh BEFORE INSERT ON app_settings WHEN NEW.key LIKE 'outbox.check.%' "
                + "BEGIN SELECT RAISE(ABORT,'schedule failure'); END");
        pendingReply(NOW);
        try {
            sync.synchronizeNow(true);
            fail();
        } catch (StorageException expected) {
            assertPeerUnchanged();
            assertEquals(due.toString(), setting("check", 0));
        }
        execute("DROP TRIGGER reject_refresh");
        reopen();
        pendingReply(NOW);
        background();
        rows("SENT1");
        assertEquals(Arrays.asList("GET0", "GET0"), calls);
        assertEquals(due.plusSeconds(300).toString(), setting("check", 0));
        assertEquals(NOW.toString(), setting("received", 0));
    }

    @Test
    public void shortServerClockLeadDoesNotResetReceiptOrCauseImmediatePolling() throws Exception {
        save(GameResult.Mode.NETWORK);
        Instant server = NOW.plusSeconds(90);
        replies.add((exchange, id) -> send(exchange, 201, ack(id, "PENDING_PEER", server)));
        sync.synchronizeNow(false);
        assertEquals(server.toString(), setting("received", 0));
        assertLiveTimer(300000);
        now = NOW.plusSeconds(299);
        background();
        assertEquals(Arrays.asList("PUT0"), calls);
        now = NOW.plusSeconds(300);
        pendingReply(server);
        fireWakeup();
        assertEquals(Arrays.asList("PUT0", "GET0"), calls);
        assertLiveTimer(300000);
    }

    @Test
    public void activeAndExpiredManualChecksShareTheSameLimit() throws Exception {
        pendingGames(27);
        List<String> expected = byId();
        for (int i = 0; i < 13; i++) {
            execute("UPDATE app_settings SET value='STOP' WHERE key='outbox.check." + games.get(i) + "." + owner + "'");
        }
        pendingReplies(25);
        SyncSummary first = sync.synchronizeNow(true);
        assertEquals(13, first.manualPeer());
        assertEquals(14, first.pendingPeer());
        assertEquals(expected.subList(0, 25), calls);
        reopen();
        pendingReplies(25);
        sync.synchronizeNow(true);
        assertEquals(expected, calls.subList(0, 27));
        assertEquals(50, calls.size());
    }

    private List<String> byId() {
        List<UUID> sorted = new ArrayList<>(games);
        sorted.sort(java.util.Comparator.comparing(UUID::toString));
        List<String> ids = new ArrayList<>();
        for (UUID id : sorted) {
            ids.add("GET" + games.indexOf(id));
        }
        return ids;
    }

    private void pendingReplies(int count) {
        for (int i = 0; i < count; i++) {
            pendingReply(NOW);
        }
    }

    @Test
    public void manual63ResultsRotateAcrossRestartAtIdenticalClockTime() throws Exception {
        pendingGames(63);
        List<String> expected = byId();
        now = NOW.plusSeconds(604801);
        for (int pass = 0; pass < 3; pass++) {
            reopen();
            pendingReplies(25);
            SyncSummary result = sync.synchronizeNow(true);
            assertEquals(63, result.manualPeer());
            assertEquals(0, result.pendingPeer());
            assertEquals((pass + 1) * 25, calls.size());
            assertTrue(replies.isEmpty());
            noTimer();
        }
        assertEquals(expected, calls.subList(0, 63));
        assertEquals(expected.subList(0, 12), calls.subList(63, 75));
        assertEquals(63, payloads.size());
        assertEquals(63, new java.util.HashSet<>(calls.subList(0, 63)).size());
    }

    @Test
    public void manual63ResultsRotatePastTheSameFailingIdAfterRestart() throws Exception {
        pendingGames(63);
        List<String> expected = byId();
        missingPeer();
        rejected(404);
        assertEquals(expected.get(0), calls.get(0));
        for (int pass = 0; pass < 2; pass++) {
            reopen();
            pendingReplies(25);
            sync.synchronizeNow(true);
            assertTrue(replies.isEmpty());
        }
        pendingReplies(12);
        missingPeer();
        rejected(404);
        assertEquals(expected, calls.subList(0, 63));
        assertEquals(expected.get(0), calls.get(63));
        reopen();
        pendingReplies(25);
        sync.synchronizeNow(true);
        assertEquals(expected.subList(1, 26), calls.subList(64, 89));
        assertEquals(63, store.summary(owner, now).pendingPeer());
    }

    @Test
    public void automaticBacklogSkipsExpiredAndNotDueRowsAndPacesRemainingWork() throws Exception {
        pendingGames(32);
        List<String> ids = byId();
        List<String> due = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            if (i < 3) {
                execute("UPDATE app_settings SET value='STOP' WHERE key='outbox.check." + games.get(i) + "." + owner + "'");
            } else if (i < 5) {
                execute("UPDATE app_settings SET value='" + NOW.plusSeconds(900)
                        + "' WHERE key='outbox.check." + games.get(i) + "." + owner + "'");
            }
        }
        for (String id : ids) {
            if (Integer.parseInt(id.substring(3)) >= 5) {
                due.add(id);
            }
        }
        now = NOW.plusSeconds(300);
        pendingReplies(25);
        background();
        assertEquals(due.subList(0, 25), calls);
        assertLiveTimer(30000);
        now = now.plusSeconds(30);
        pendingReplies(2);
        fireWakeup();
        assertEquals(due, calls);
        assertLiveTimer(270000);
        assertEquals(3, store.summary(owner, now).manualPeer());
    }

    // Reach distinct persisted deadlines and failed reservations through HTTP only.
    private void interruptStaggeredPeers(int count) throws Exception {
        for (int i = 0; i < count; i++) {
            now = NOW.plusSeconds(i);
            save(GameResult.Mode.NETWORK);
            success(201, "PENDING_PEER", "ELIGIBLE");
            sync.synchronizeNow(false);
            assertEquals("PUT" + i, calls.get(i));
            assertEquals(now.plusSeconds(300).toString(), setting("check", i));
        }
        assertEquals(count, calls.size());
        calls.clear();
        now = NOW.plusSeconds(300 + count);
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                assertLiveTimer(30000);
                now = now.plusSeconds(30);
            }
            missingPeer();
            fireWakeup();
            assertEquals(i + 1, calls.size());
            assertEquals("GET" + i, calls.get(i));
            assertTrue(setting("turn", i).endsWith("!"));
        }
        noTimer();
        reopen();
        calls.clear();
    }

    @Test
    public void interruptedOlder404LetsRecoveredPeerThroughAfterRestart() throws Exception {
        interruptStaggeredPeers(2);
        Reply byGame = (exchange, id) -> {
            if (games.get(0).toString().equals(id)) {
                send(exchange, 404, "{\"code\":\"game-submission-not-found\"}");
            } else {
                send(exchange, 200, ack(id, "MATCHED", NOW.plusSeconds(1)));
            }
        };
        replies.add(byGame);
        background();
        assertEquals(Arrays.asList("GET0"), calls);
        noTimer();
        reopen();
        replies.add(byGame);
        replies.add(byGame);
        background();
        assertEquals(Arrays.asList("GET0", "GET1", "GET0"), calls);
        assertEquals(1, store.summary(owner, now).matched());
        assertEquals(1, store.summary(owner, now).pendingPeer());
        assertNull(setting("turn", 1));
        assertEquals(NOW.plusSeconds(300).toString(), setting("check", 0));
        noTimer();
    }

    @Test
    public void interruptedRotationAcrossBatchLimitKeepsEveryPeerReachable() throws Exception {
        interruptStaggeredPeers(27);
        missingPeer();
        background();
        noTimer();
        reopen();
        List<String> expected = new ArrayList<>();
        expected.add("GET0");
        for (int i = 1; i <= 25; i++) {
            expected.add("GET" + i);
            pendingReply(NOW.plusSeconds(i));
        }
        background();
        assertEquals(expected, calls);
        assertLiveTimer(300000);
        reopen();
        pendingReply(NOW.plusSeconds(26));
        missingPeer();
        background();
        assertEquals(Arrays.asList("GET26", "GET0"), calls.subList(26, calls.size()));
        assertEquals(27, store.summary(owner, now).pendingPeer());
        assertLiveTimer(300000);
    }

    @Test
    public void interruptedManualRotationAndStopSurviveReopening() throws Exception {
        interruptStaggeredPeers(3);
        missingPeer();
        rejected(404);
        reopen();
        now = NOW.plusSeconds(604800);
        missingPeer();
        background();
        assertEquals(Arrays.asList("GET0", "GET1"), calls);
        assertEquals("STOP", setting("check", 0));
        assertEquals(1, store.summary(owner, now).manualPeer());
        noTimer();
        reopen();
        now = NOW.plusSeconds(3600);
        pendingReply(NOW.plusSeconds(2));
        pendingReply(NOW);
        missingPeer();
        rejected(404);
        assertEquals(Arrays.asList("GET0", "GET1", "GET2", "GET0", "GET1"), calls);
        assertEquals("STOP", setting("check", 0));
        assertEquals(1, store.summary(owner, now).manualPeer());
        assertLiveTimer(300000);
    }

    @Test
    public void interruptedPeerYieldsToRegularPeersInDueOrderNotAttemptOrder() throws Exception {
        interruptStaggeredPeers(3);
        now = NOW.plusSeconds(3600);
        pendingReply(NOW);
        pendingReply(NOW.plusSeconds(1));
        missingPeer();
        rejected(404);
        assertEquals(Arrays.asList("GET0", "GET1", "GET2"), calls);
        // Only game 0 has crossed the one-hour boundary, so game 1 becomes due first.
        assertEquals(NOW.plusSeconds(5400).toString(), setting("check", 0));
        assertEquals(NOW.plusSeconds(3900).toString(), setting("check", 1));
        assertLiveTimer(300000);
        calls.clear();
        now = NOW.plusSeconds(5400);
        pendingReply(NOW.plusSeconds(1));
        pendingReply(NOW);
        missingPeer();
        fireWakeup();
        assertEquals(Arrays.asList("GET1", "GET0", "GET2"), calls);
        assertLiveTimer(1800000);
    }

    @Test
    public void interruptedRotationPreservesDeferredPutWakeup() throws Exception {
        interruptStaggeredPeers(2);
        save(GameResult.Mode.LOCAL);
        problem("submission-deferred", "30");
        missingPeer();
        background();
        assertEquals(Arrays.asList("PUT2", "GET0"), calls);
        assertLiveTimer(30000);
        now = now.plusSeconds(30);
        success(200, "ACCEPTED");
        missingPeer();
        fireWakeup();
        assertEquals(Arrays.asList("PUT2", "GET0", "PUT2", "GET1"), calls);
        assertEquals(payloads.get(2), payloads.get(3));
        assertEquals(3, store.summary(owner, now).sent());
        noTimer();
    }

    @Test
    public void oneFailedAutomaticCheckCannotStarveOtherDueResults() throws Exception {
        pendingGames(3);
        List<String> ids = byId();
        now = NOW.plusSeconds(300);
        missingPeer();
        fireWakeup();
        assertLiveTimer(30000);
        now = now.plusSeconds(30);
        pendingReplies(2);
        missingPeer();
        fireWakeup();
        assertEquals(Arrays.asList(ids.get(0), ids.get(1), ids.get(2), ids.get(0)), calls);
        assertLiveTimer(300000);
    }

    @Test
    public void putAndPeerShareOneTimerWithoutWakingExpiredOrClockSkew() throws Exception {
        pendingGames(2);
        execute("UPDATE app_settings SET value='STOP' WHERE key='outbox.check." + games.get(0) + "." + owner + "'");
        save(GameResult.Mode.LOCAL);
        save(GameResult.Mode.LOCAL);
        problem("submission-clock-skew");
        problem("submission-deferred", "15");
        background();
        assertLiveTimer(15000);
        SyncSummary mixed = store.summary(owner, now);
        assertEquals(1, mixed.manualPeer());
        assertEquals(1, mixed.pendingPeer());
        assertEquals(1, mixed.clockSkew());
        assertEquals(1, mixed.deferred());
        now = now.plusSeconds(15);
        success(201, "ACCEPTED");
        fireWakeup();
        assertLiveTimer(285000);
        now = NOW.plusSeconds(300);
        success(200, "MATCHED");
        fireWakeup();
        assertEquals(Arrays.asList("PUT2", "PUT3", "PUT3", "GET1"), calls);
        noTimer();
    }

    @Test
    public void staleDialogCannotStartAManualCheckForTheNewAccount() throws Exception {
        pendingGames(1);
        Object previous = sync.sessionIdentity();
        account.login();
        try {
            sync.synchronizeNow(true, previous);
            fail();
        } catch (AuthenticationException expected) {
            assertTrue(expected.sessionExpired());
        }
        assertTrue(calls.isEmpty());
        assertEquals(0, store.summary(other, now).sent());
        assertEquals(1, store.summary(owner, now).pendingPeer());
        noTimer();
    }

    private void pendingGames(int count) throws Exception {
        for (int i = 0; i < count; i++) {
            save(GameResult.Mode.NETWORK);
            success(201, "PENDING_PEER", "ELIGIBLE");
        }
        assertEquals(count, sync.synchronizeNow(true).pendingPeer());
        assertEquals(count, calls.size());
        for (int i = 0; i < count; i++) {
            assertEquals("PUT" + i, calls.get(i));
        }
        assertTrue(replies.isEmpty());
        calls.clear();
    }

    private void pendingReply(Instant receipt) {
        replies.add((exchange, id) -> send(exchange, 200, ack(id, "PENDING_PEER", receipt)));
    }

    @Test
    public void firstCheckSurvivesReopeningAndDoesNotCatchUpMissedIntervals() throws Exception {
        pendingGames(1);
        assertLiveTimer(300000);
        reopen();
        now = NOW.plusMillis(299999);
        sync.synchronizeVerified(account.getMe());
        assertTrue(calls.isEmpty());
        assertEquals(NOW.plusSeconds(300), store.summary(owner, now).nextPeer());
        assertLiveTimer(1000);
        now = NOW.plusSeconds(300);
        pendingReply(NOW);
        fireWakeup();
        assertEquals(Arrays.asList("GET0"), calls);
        assertLiveTimer(300000);
        reopen();
        now = NOW.plusSeconds(7201);
        pendingReply(NOW);
        background();
        assertEquals(Arrays.asList("GET0", "GET0"), calls);
        assertLiveTimer(1800000);
        assertEquals(NOW.toString(), setting("received", 0));
        background();
        assertEquals(2, calls.size());
    }

    @Test
    public void exactBandsAndSevenDayCutoffUseElapsedTime() throws Exception {
        pendingGames(1);
        now = NOW.plusSeconds(55 * 60);
        pendingReply(NOW);
        fireWakeup();
        assertEquals(NOW.plusSeconds(3600), store.summary(owner, now).nextPeer());
        now = NOW.plusSeconds(3600);
        pendingReply(NOW);
        fireWakeup();
        assertEquals(NOW.plusSeconds(5400), store.summary(owner, now).nextPeer());
        now = NOW.plusSeconds(86400);
        pendingReply(NOW);
        fireWakeup();
        assertEquals(NOW.plusSeconds(30 * 3600), store.summary(owner, now).nextPeer());
        now = NOW.plusSeconds(162 * 3600);
        pendingReply(NOW);
        fireWakeup();
        noTimer();
        now = NOW.plusMillis(604799999);
        assertEquals(1, store.summary(owner, now).pendingPeer());
        now = NOW.plusSeconds(604800);
        background();
        assertEquals(4, calls.size());
        SyncSummary end = store.summary(owner, now);
        assertEquals(0, end.pendingPeer());
        assertEquals(1, end.manualPeer());
        assertEquals(1, end.sent());
        noTimer();
        now = now.plusMillis(1);
        sync.synchronizeVerified(account.getMe());
        assertEquals(4, calls.size());
    }

    @Test
    public void justBeforeAndAfterEachBandUseTheActualCheckTime() throws Exception {
        pendingGames(1);
        long[] times = {3599999, 3600001, 86399999, 86400001};
        long[] intervals = {300000, 1800000, 1800000, 21600000};
        for (int i = 0; i < times.length; i++) {
            now = NOW.plusMillis(times[i]);
            pendingReply(NOW);
            assertEquals(now.plusMillis(intervals[i]), sync.synchronizeNow(true).nextPeer());
            assertLiveTimer(intervals[i]);
        }
        assertEquals(4, calls.size());
    }

    @Test
    public void replayUsesOldAgeButSchedulesFromNowAndSurvivesDst() throws Exception {
        Instant first = Instant.parse("2026-03-28T11:00:00Z");
        ZoneId prague = ZoneId.of("Europe/Prague");
        now = first.atZone(prague).plusDays(1).toInstant();
        assertEquals(first.plusSeconds(23 * 3600), now);
        save(GameResult.Mode.NETWORK);
        pendingReply(first);
        assertEquals(now.plusSeconds(1800), sync.synchronizeNow(true).nextPeer());
        assertEquals(Arrays.asList("PUT0"), calls);
        now = first.plusSeconds(86400);
        pendingReply(first);
        background();
        assertLiveTimer(21600000);
        now = first.plusSeconds(604800);
        assertEquals(1, store.summary(owner, now).manualPeer());
        assertEquals(first.toString(), setting("received", 0));
    }

    @Test
    public void lateManualPendingNeverRestartsAutomationEvenAfterClockRollback() throws Exception {
        pendingGames(1);
        now = NOW.plusSeconds(604800);
        reopen();
        sync.synchronizeVerified(account.getMe());
        assertTrue(calls.isEmpty());
        assertEquals("STOP", setting("check", 0));
        for (int i = 0; i < 3; i++) {
            pendingReply(NOW);
            SyncSummary result = sync.synchronizeNow(true);
            assertEquals(1, result.manualPeer());
            assertEquals(0, result.pendingPeer());
            assertNull(result.nextPeer());
            noTimer();
            reopen();
            now = NOW.plusSeconds(3600);
            background();
            assertEquals(i + 1, calls.size());
            noTimer();
        }
        assertEquals(Arrays.asList("GET0", "GET0", "GET0"), calls);
        rows("SENT1");
    }

    @Test
    public void lateMatchAndConflictLeaveSentAndEndWaitingExactlyOnce() throws Exception {
        pendingGames(2);
        now = NOW.plusSeconds(604801);
        assertEquals(2, store.summary(owner, now).manualPeer());
        success(200, "MATCHED", "ELIGIBLE");
        success(200, "CONFLICTED", "ELIGIBLE");
        SyncSummary result = sync.synchronizeNow(true);
        assertEquals(2, result.sent());
        assertEquals(1, result.matched());
        assertEquals(1, result.conflicted());
        assertEquals(0, result.ineligible() + result.manualPeer() + result.pendingPeer());
        reopen();
        sync.synchronizeNow(true);
        assertEquals(2, calls.size());
        rows("SENT1", "SENT1");
        noTimer();
    }

    @Test
    public void cutoffIsRecheckedBeforeEveryAutomaticRequest() throws Exception {
        pendingGames(2);
        now = NOW.plusSeconds(604799);
        replies.add((exchange, id) -> {
            now = NOW.plusSeconds(604800);
            send(exchange, 200, ack(id, "PENDING_PEER", NOW));
        });
        background();
        assertEquals(1, calls.size());
        assertEquals(2, store.summary(owner, now).manualPeer());
        noTimer();
    }

    private void legacyPeer() throws Exception {
        save(GameResult.Mode.NETWORK);
        execute("UPDATE outbox SET state='SENT', submission_status='PENDING_PEER', attempts=1, synced_at=1");
        reopen();
    }

    @Test
    public void legacyFirstCheckUsesServerReceiptAndNoEligibilityGuess() throws Exception {
        legacyPeer();
        pendingReply(NOW.minusSeconds(604801));
        background();
        rows("SENT1");
        assertNull(setting("eligibility", 0));
        assertEquals(0, store.summary(owner, now).ineligible());
        assertEquals(1, store.summary(owner, now).manualPeer());
        reopen();
        background();
        assertEquals(Arrays.asList("GET0"), calls);
        noTimer();
    }

    @Test
    public void legacyInterruptedAndExtremeReceiptCanRecover() throws Exception {
        legacyPeer();
        assertTrue(store.beginPeerCheck(owner, games.get(0), now, false));
        reopen();
        pendingReply(Instant.MAX);
        try {
            sync.synchronizeNow(false);
            fail();
        } catch (AuthenticationException expected) {
            assertEquals(0, expected.httpStatus());
        }
        assertNull(setting("received", 0));
        assertLiveTimer(60000);
        now = NOW.plusSeconds(60);
        pendingReply(NOW);
        fireWakeup();
        assertEquals(NOW.toString(), setting("received", 0));
        assertLiveTimer(300000);
        assertEquals(Arrays.asList("GET0", "GET0"), calls);
        assertNull(setting("eligibility", 0));
    }

    @Test
    public void scheduleFailureRollsBackAckAndPreservesOriginalHistory() throws Exception {
        save(GameResult.Mode.NETWORK);
        List<String> original = query("SELECT event_id || payload || created_at FROM outbox");
        execute("CREATE TRIGGER reject_schedule BEFORE INSERT ON app_settings WHEN NEW.key LIKE 'outbox.check.%' "
                + "BEGIN SELECT RAISE(ABORT,'schedule failure'); END");
        success(201, "PENDING_PEER", "ELIGIBLE");
        try {
            sync.synchronizeNow(false);
            fail();
        } catch (StorageException expected) {
            rows("SENDING1");
        }
        assertNull(setting("received", 0));
        assertNull(setting("eligibility", 0));
        assertNull(setting("check", 0));
        execute("DROP TRIGGER reject_schedule");
        reopen();
        success(200, "PENDING_PEER", "ELIGIBLE");
        background();
        rows("SENT2");
        assertEquals(original, query("SELECT event_id || payload || created_at FROM outbox"));
        assertEquals(Arrays.asList("4"), query("PRAGMA user_version"));
        assertEquals(payloads.get(0), payloads.get(1));
        assertLiveTimer(300000);
    }

    // B (index 0) has already been sent. A (index 1) has not yet been claimed.
    private void preparePeerAndPut() throws Exception {
        save(GameResult.Mode.NETWORK);
        success(201, "PENDING_PEER", "ELIGIBLE");
        success(200, "PENDING_PEER", "ELIGIBLE");
        sync.synchronizeNow(false);
        sync.synchronizeNow(true);
        save(GameResult.Mode.LOCAL);
        reopen();
        noTimer();
        calls.clear();
        now = NOW.plusSeconds(300);
    }

    private void assertPeerUnchanged() throws Exception {
        assertEquals("ELIGIBLE", setting("eligibility", 0));
        assertEquals(NOW.toString(), setting("received", 0));
        assertEquals(Arrays.asList("|" + owner + ":RED|"),
                query("SELECT value FROM app_settings WHERE key='outbox.owner." + games.get(0) + "'"));
        assertEquals(Arrays.asList("SENT:PENDING_PEER:UNVERIFIED:" + NOW.toEpochMilli() + ":" + NOW.toEpochMilli()),
                query("SELECT state || ':' || submission_status || ':' || verification_status || ':' "
                        + "|| synced_at || ':' || server_updated_at FROM outbox WHERE event_id='" + games.get(0) + "'"));
    }

    private void assertLiveTimer(long millis) {
        assertEquals("live timers after " + calls, 1, executor.getQueue().size());
        assertTrue(executor.getQueue().contains(timer));
        assertFalse(timer.isDone());
        assertEquals(millis, delayMillis);
    }

    private void missingPeer() {
        replies.add((exchange, id) -> send(exchange, 404, "{\"code\":\"game-submission-not-found\"}"));
    }

    private void failPeer(boolean conflict) {
        if (conflict) {
            success(200, "ACCEPTED", "INELIGIBLE");
        } else {
            missingPeer();
        }
    }

    private void retryAfterFailedPeer(boolean conflict) throws Exception {
        preparePeerAndPut();
        Instant due = now.plusSeconds(30);
        problem("submission-deferred", "30");
        failPeer(conflict);
        background();
        rows("SENT1", "RETRY1");
        assertPeerUnchanged();
        assertEquals("DEFERRED", setting("time", 1));
        assertEquals(due, store.summary(owner, now).nextRetry());
        assertEquals(Arrays.asList(Long.toString(due.toEpochMilli())),
                query("SELECT next_attempt_at FROM outbox WHERE event_id='" + games.get(1) + "'"));
        assertEquals(Arrays.asList("PUT1", "GET0"), calls);
        assertLiveTimer(30000);

        now = due;
        success(200, "ACCEPTED", "ELIGIBLE");
        failPeer(conflict);
        fireWakeup();
        rows("SENT1", "SENT2");
        assertPeerUnchanged();
        assertNull(setting("time", 1));
        assertEquals(Arrays.asList("PUT1", "GET0", "PUT1", "GET0"), calls);
        assertEquals(payloads.get(1), payloads.get(2));
        noTimer();
    }

    private void fireWakeup() throws Exception {
        // Remove the delayed wrapper as a real executor would when dispatching the task.
        Runnable scheduled = (Runnable) timer;
        assertTrue(executor.remove(scheduled));
        scheduled.run();
        drain();
    }

    @Test
    public void peerFailure404StillWakesDeferredPut() throws Exception {
        retryAfterFailedPeer(false);
    }

    @Test
    public void peerFailureRollbackStillWakesDeferredPut() throws Exception {
        retryAfterFailedPeer(true);
    }

    @Test
    public void peerFailureManualPassRestoresExistingDeadlineAndRejectsStaleCallback() throws Exception {
        preparePeerAndPut();
        problem("submission-deferred", "30");
        success(200, "PENDING_PEER", "ELIGIBLE");
        background();
        assertLiveTimer(30000);
        reopen();
        noTimer();
        now = now.plusSeconds(5);
        // Model a previously due peer independently of the already persisted PUT deadline.
        execute("UPDATE app_settings SET value='" + now + "' WHERE key LIKE 'outbox.check.%'");
        missingPeer();
        rejected(404);
        rows("SENT1", "RETRY1");
        assertLiveTimer(25000);
        Runnable obsolete = wakeup;
        ScheduledFuture<?> earlier = timer;
        now = now.plusSeconds(2);
        missingPeer();
        background();
        rows("SENT1", "RETRY1");
        assertSame(earlier, timer);
        assertFalse(earlier.isDone());
        now = now.plusSeconds(3);
        save(GameResult.Mode.LOCAL);
        problem("submission-deferred", "10");
        failPeer(true);
        try {
            sync.synchronizeNow(true);
            fail("Expected the original SQLite rollback");
        } catch (StorageException expected) {
            assertEquals("Inconsistent submission eligibility", expected.getCause().getMessage());
        }
        assertTrue(earlier.isCancelled());
        assertLiveTimer(10000);
        now = now.plusSeconds(10);
        success(201, "ACCEPTED");
        missingPeer();
        fireWakeup();
        rows("SENT1", "RETRY1", "SENT2");
        assertLiveTimer(10000);
        now = now.plusSeconds(10);
        obsolete.run();
        drain();
        rows("SENT1", "RETRY1", "SENT2");
        success(201, "ACCEPTED");
        missingPeer();
        fireWakeup();
        rows("SENT1", "SENT2", "SENT2");
        assertEquals(Arrays.asList("PUT1", "GET0", "GET0", "GET0", "PUT2", "GET0",
                "PUT2", "GET0", "PUT1", "GET0"), calls);
        noTimer();
    }

    @Test
    public void peerFailureSkewAloneDoesNotScheduleAnything() throws Exception {
        preparePeerAndPut();
        problem("submission-clock-skew");
        missingPeer();
        background();
        rows("SENT1", "RETRY1");
        assertEquals("CLOCK_SKEW", setting("time", 1));
        assertNull(store.summary(owner, now).nextRetry());
        noTimer();
        assertPeerUnchanged();
    }

    @Test
    public void peerFailureLoginInvalidatesOldRetry() throws Exception {
        preparePeerAndPut();
        problem("submission-deferred", "30");
        missingPeer();
        background();
        assertLiveTimer(30000);
        Runnable old = wakeup;
        assertEquals(other, account.login().playerId());
        now = now.plusSeconds(30);
        old.run();
        drain();
        noTimer();
        assertEquals(Arrays.asList("PUT1", "GET0"), calls);
        rows("SENT1", "RETRY1");
        assertPeerUnchanged();
        assertEquals(0, store.summary(other).pending());
    }

    @Test
    public void peerFailureBlockedKeepsAccessCheckInsteadOfPutTimer() throws Exception {
        preparePeerAndPut();
        problem("submission-deferred", "30");
        replies.add((exchange, id) -> send(exchange, 403, "{\"code\":\"account-blocked\"}"));
        background();
        assertEquals(SyncRestriction.BLOCKED, account.restriction());
        assertLiveTimer(300000);
        assertEquals(now.plusSeconds(30), store.summary(owner, now).nextRetry());
        rows("SENT1", "RETRY1");
        assertPeerUnchanged();
    }

    @After
    public void stop() {
        release.countDown();
        if (executor != null) {
            executor.shutdownNow();
        }
        server.stop(0);
    }

    private void reopen() throws Exception {
        if (executor != null) {
            executor.shutdownNow();
        }
        timer = null;
        db = new LocalDatabase(db.path());
        db.initialize();
        store = new SqliteGameStore(db);
        executor = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
                if (delay == 0) {
                    return super.schedule(task, delay, unit);
                }
                delayMillis = unit.toMillis(delay);
                wakeup = task;
                timer = super.schedule(task, 1, TimeUnit.DAYS);
                return timer;
            }
        };
        executor.setRemoveOnCancelPolicy(true);
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        OidcConfiguration configuration = new OidcConfiguration(
                base.resolve("/issuer"), base.resolve("/api/v1"), "squares-desktop");
        account = new OnlineAccountService(configuration, new Login(),
                new Tokens(), new HttpTransport(), mapper, clock);
        sync = new GameResultSyncService(account, store, installation, clock, executor);
    }

    private void save(GameResult.Mode mode) throws Exception {
        Instant end = NOW.minusSeconds(100 - games.size());
        UUID id = UUID.randomUUID();
        games.add(id);
        boolean cpu = mode == GameResult.Mode.COMPUTER;
        assertTrue(store.save(new GameResult(id, end.minusSeconds(120), end,
                mode, GameResult.FinishReason.BOARD_FULL, 5, 5, 120, 120,
                false, cpu ? GameResult.CpuDifficulty.EASY : null,
                PlayerResult.forProfile(PlayerResult.Seat.RED, profile, 8, 50, PlayerResult.Outcome.WIN),
                cpu ? PlayerResult.computer(PlayerResult.Seat.BLUE, "CPU", 4, 60, PlayerResult.Outcome.LOSS)
                    : PlayerResult.guest(PlayerResult.Seat.BLUE, "Guest", 4, 60, PlayerResult.Outcome.LOSS))));
    }

    private interface Reply {
        void send(HttpExchange exchange, String id) throws IOException;
    }

    private void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath().substring("/api/v1/me".length());
        if (path.startsWith("/game-submissions/")) {
            String id = path.substring(path.lastIndexOf('/') + 1);
            calls.add(exchange.getRequestMethod() + games.indexOf(UUID.fromString(id)));
            if ("PUT".equals(exchange.getRequestMethod())) {
                payloads.add(mapper.readTree(exchange.getRequestBody()).toString());
            }
            if (hold) {
                arrived.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("Request was not released");
                    }
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
            Reply reply = replies.poll();
            if (reply == null) {
                // A finite script makes an accidental retry loop fail on its first extra request.
                send(exchange, 503, "{}");
            } else {
                reply.send(exchange, id);
            }
        } else if (path.startsWith("/installations")) {
            send(exchange, 200, "{\"installationId\":\"" + installation.installationId() + "\"}");
        } else if (path.isEmpty()) {
            send(exchange, 200, "{\"accountStatus\":\"ACTIVE\",\"playerId\":\"" + current + "\"}");
        } else {
            send(exchange, 404, "{}");
        }
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (java.io.OutputStream stream = exchange.getResponseBody()) {
            stream.write(bytes);
        }
    }

    private String ack(String id, String state, Instant received) {
        String verification = "CONFLICTED".equals(state) ? "CONFLICTED"
                : "MATCHED".equals(state) ? "PEER_CONFIRMED" : "UNVERIFIED";
        return "{\"gameId\":\"" + id + "\",\"submissionStatus\":\"" + state
                + "\",\"verificationStatus\":\"" + verification + "\",\"ranked\":false,"
                + "\"receivedAt\":\"" + received + "\",\"updatedAt\":\"" + received + "\"}";
    }

    private void success(int http, String state, String... values) {
        Instant received = now;
        replies.add((exchange, id) -> {
            for (String value : values) {
                exchange.getResponseHeaders().add("x-Squares-score-ELIGIBILITY", value);
            }
            send(exchange, http, ack(id, state, received));
        });
    }

    private void problem(String code, String... seconds) {
        replies.add((exchange, id) -> {
            for (String value : seconds) {
                exchange.getResponseHeaders().add("Retry-After", value);
            }
            send(exchange, 429, "{\"code\":\"" + code + "\",\"detail\":\"PRIVATE_DETAIL\"}");
        });
    }

    private List<String> query(String sql) throws Exception {
        List<String> result = new ArrayList<>();
        try (Connection connection = db.open(); Statement query = connection.createStatement();
             ResultSet rs = query.executeQuery(sql)) {
            while (rs.next()) {
                result.add(rs.getString(1));
            }
        }
        return result;
    }

    private void rows(String... expected) throws Exception {
        assertEquals(Arrays.asList(expected), query("SELECT state || attempts FROM outbox ORDER BY created_at"));
        assertTrue(replies.isEmpty());
        assertEquals(games.size(), store.countGames());
    }

    private void execute(String sql) throws Exception {
        try (Connection connection = db.open(); Statement change = connection.createStatement()) {
            change.execute(sql);
        }
    }

    private String setting(String name, int index) throws Exception {
        List<String> result = query("SELECT value FROM app_settings WHERE key='outbox." + name
                + "." + games.get(index) + "." + owner + "'");
        return result.isEmpty() ? null : result.get(0);
    }

    private void background() throws Exception {
        sync.synchronizeInBackground();
        drain();
    }

    private void drain() throws Exception {
        executor.submit(() -> {}).get(10, TimeUnit.SECONDS);
    }

    private void noTimer() {
        assertTrue(timer == null || timer.isCancelled());
        assertTrue(executor.getQueue().isEmpty());
    }

    private void rejected(int status) throws Exception {
        try {
            sync.synchronizeNow(true);
            fail("Expected failure");
        } catch (AuthenticationException e) {
            assertEquals(status, e.httpStatus());
            assertFalse(e.getMessage().contains("PRIVATE_DETAIL"));
        }
    }

    @Test
    public void receiptUsesFinalResponseAndRejectsAmbiguousHeaders() throws Exception {
        replies.add((exchange, id) -> {
            exchange.getResponseHeaders().add("X-Squares-Score-Eligibility", "ELIGIBLE");
            send(exchange, 401, "{}");
        });
        String[][] headers = {{" INELIGIBLE "}, {"ELIGIBLE"}, {}, {""}, {"FUTURE"},
                {"ELIGIBLE", "INELIGIBLE"}, {"INELIGIBLE", "INELIGIBLE"}, {"ELIGIBLE, ELIGIBLE"}};
        for (String[] values : headers) {
            save(GameResult.Mode.LOCAL);
            success(201, "ACCEPTED", values);
        }
        assertEquals(1, sync.synchronizeNow(false).ineligible());
        assertEquals(1, refreshes);
        assertEquals(headers.length + 1, calls.size());
        assertEquals(payloads.get(0), payloads.get(1));
        assertEquals("INELIGIBLE", setting("eligibility", 0));
        assertEquals("ELIGIBLE", setting("eligibility", 1));
        for (int i = 2; i < headers.length; i++) {
            assertNull(setting("eligibility", i));
            success(200, "ACCEPTED", headers[i]);
            assertEquals(GameSubmissionStatus.Eligibility.UNKNOWN_LEGACY,
                    account.getGameSubmission(games.get(i)).eligibility());
        }
    }

    @Test
    public void legacyPeerGetsEvidenceWithoutMovingFirstReceipt() throws Exception {
        save(GameResult.Mode.NETWORK);
        save(GameResult.Mode.LOCAL);
        success(201, "PENDING_PEER");
        success(200, "ACCEPTED");
        success(200, "PENDING_PEER");
        assertEquals(1, sync.synchronizeNow(true).pendingPeer());
        sync.synchronizeNow(true);
        assertNull(setting("eligibility", 0));
        assertNull(setting("eligibility", 1));
        reopen();
        now = NOW.plusSeconds(5);
        success(200, "PENDING_PEER", "ELIGIBLE");
        sync.synchronizeNow(true);
        now = NOW.plusSeconds(15);
        success(200, "PENDING_PEER");
        sync.synchronizeNow(true);
        assertEquals("ELIGIBLE", setting("eligibility", 0));
        assertEquals(NOW.toString(), setting("received", 0));
        assertEquals(Arrays.asList("PUT0", "PUT1", "GET0", "GET0", "GET0"), calls);
        now = NOW.plusSeconds(315);
        success(200, "ACCEPTED", "INELIGIBLE");
        try {
            sync.synchronizeNow(false);
            fail();
        } catch (StorageException expected) {
            assertEquals(1, store.summary(owner, now).pendingPeer());
            assertEquals("ELIGIBLE", setting("eligibility", 0));
        }
        assertEquals(Long.toString(NOW.plusSeconds(15).toEpochMilli()), query("SELECT synced_at FROM outbox "
                + "WHERE submission_status='PENDING_PEER'").get(0));
    }

    @Test
    public void invalidPutAndGetCannotCloseAnEventOrReplaceValidEvidence() throws Exception {
        save(GameResult.Mode.NETWORK);
        replies.add((exchange, id) -> send(exchange, 200, ack(other.toString(), "ACCEPTED", NOW)));
        rejected(0);
        rows("RETRY1");
        success(200, "PENDING_PEER", "INELIGIBLE");
        rejected(0);
        rows("RETRY2");
        assertNull(setting("received", 0));
        success(200, "PENDING_PEER", "ELIGIBLE");
        sync.synchronizeNow(true);
        for (String bad : Arrays.asList("{", ack(other.toString(), "ACCEPTED", NOW),
                ack(games.get(0).toString(), "ACCEPTED", NOW).replace(NOW.toString(), "bad"),
                ack(games.get(0).toString(), "ACCEPTED", NOW).replace("false", "true"),
                ack(games.get(0).toString(), "ACCEPTED", NOW) + "{}")) {
            replies.add((exchange, id) -> send(exchange, 200, bad));
            rejected(0);
            rows("SENT3");
            assertEquals("ELIGIBLE", setting("eligibility", 0));
            assertEquals(1, store.summary(owner, now).pendingPeer());
        }
    }

    @Test
    public void unscoredGamesAreFinalInAllModesAndConflictRemainsSeparate() throws Exception {
        for (GameResult.Mode mode : GameResult.Mode.values()) {
            save(mode);
            success(201, "ACCEPTED", "INELIGIBLE");
        }
        save(GameResult.Mode.NETWORK);
        success(200, "CONFLICTED", "ELIGIBLE");
        String history = "SELECT event_id || payload || core_version || created_at FROM outbox ORDER BY created_at";
        List<String> before = query(history);
        sync.synchronizeNow(true);
        reopen();
        background();
        SyncSummary summary = sync.synchronizeNow(true);
        assertEquals(4, summary.sent());
        assertEquals(3, summary.ineligible());
        assertEquals(1, summary.conflicted());
        assertEquals(0, summary.pendingPeer());
        assertEquals(0, summary.failed());
        assertEquals(0, summary.pending());
        assertEquals(before, query(history));
        assertEquals(4, calls.size());
        assertEquals(0, store.summary(other).sent());
        rows("SENT1", "SENT1", "SENT1", "SENT1");
        noTimer();
    }

    @Test
    public void mixedBatchWithDeferredFirst() throws Exception {
        mixedBatch(true);
    }

    @Test
    public void mixedBatchWithSkewFirst() throws Exception {
        mixedBatch(false);
    }

    private void mixedBatch(boolean shortFirst) throws Exception {
        for (int i = 0; i < 8; i++) {
            save(i == 4 ? GameResult.Mode.NETWORK : GameResult.Mode.LOCAL);
        }
        problem(shortFirst ? "submission-deferred" : "submission-clock-skew", "25");
        success(201, "ACCEPTED", "INELIGIBLE");
        success(201, "ACCEPTED", "ELIGIBLE");
        replies.add((exchange, id) -> send(exchange, 409, "{}"));
        success(201, "PENDING_PEER", "ELIGIBLE");
        problem(shortFirst ? "submission-clock-skew" : "submission-deferred", "25");
        success(200, "ACCEPTED", "INELIGIBLE");
        success(201, "ACCEPTED");
        SyncSummary summary = sync.synchronizeNow(true);
        rows("RETRY1", "SENT1", "SENT1", "DEAD1", "SENT1", "RETRY1", "SENT1", "SENT1");
        assertEquals(Arrays.asList("PUT0", "PUT1", "PUT2", "PUT3", "PUT4", "PUT5", "PUT6", "PUT7"), calls);
        assertEquals(5, summary.sent());
        assertEquals(2, summary.ineligible());
        assertEquals(2, summary.pending());
        assertEquals(2, summary.timeIssues());
        assertEquals(1, summary.failed());
        assertEquals(1, summary.pendingPeer());
        assertEquals(0, summary.sending());
        assertEquals(25000, delayMillis);
        assertTrue(query("SELECT key FROM app_settings WHERE value LIKE '%PRIVATE_DETAIL%'").isEmpty());
        assertTrue(query("SELECT event_id FROM outbox WHERE last_error LIKE '%PRIVATE_DETAIL%'").isEmpty());
        assertEquals("CLOCK_SKEW", setting("time", shortFirst ? 5 : 0));
        assertEquals("DEFERRED", setting("time", shortFirst ? 0 : 5));
        assertEquals(0, store.summary(other).timeIssues());
        now = NOW.plusSeconds(300);
        success(200, "ACCEPTED", "ELIGIBLE");
        success(200, "PENDING_PEER", "ELIGIBLE");
        background();
        assertEquals(Arrays.asList("PUT0", "PUT1", "PUT2", "PUT3", "PUT4", "PUT5", "PUT6", "PUT7",
                shortFirst ? "PUT0" : "PUT5", "GET4"), calls);
        assertEquals(1, store.summary(owner, now).pendingPeer());
    }

    @Test
    public void manualPassDefersOneGameAndStillSendsTheNext() throws Exception {
        save(GameResult.Mode.LOCAL);
        save(GameResult.Mode.NETWORK);
        problem("submission-deferred", "300");
        success(201, "ACCEPTED", "INELIGIBLE");
        assertEquals(NOW.plusSeconds(300), sync.synchronizeNow(true).nextRetry());
        rows("RETRY1", "SENT1");
        assertEquals(Arrays.asList("PUT0", "PUT1"), calls);
        assertEquals(300000, delayMillis);
    }

    @Test
    public void shortDelaySurvivesRestartAndManualPassUntilExactDeadline() throws Exception {
        save(GameResult.Mode.LOCAL);
        save(GameResult.Mode.LOCAL);
        problem("submission-deferred", "1");
        problem("submission-deferred", "300");
        background();
        rows("RETRY1", "RETRY1");
        assertEquals(1000, delayMillis);
        reopen();
        now = NOW.plusMillis(999);
        assertEquals(NOW.plusSeconds(1), sync.synchronizeNow(true).nextRetry());
        rows("RETRY1", "RETRY1");
        now = NOW.plusSeconds(1);
        success(201, "ACCEPTED", "ELIGIBLE");
        wakeup.run();
        drain();
        rows("SENT2", "RETRY1");
        assertEquals(299000, delayMillis);
        now = NOW.plusMillis(299999);
        sync.synchronizeNow(true);
        rows("SENT2", "RETRY1");
        now = NOW.plusMillis(300001);
        success(201, "ACCEPTED", "INELIGIBLE");
        background();
        rows("SENT2", "SENT2");
        assertEquals(Arrays.asList("PUT0", "PUT1", "PUT0", "PUT1"), calls);
        assertEquals(0, store.summary(owner, now).timeIssues());
        assertNull(setting("time", 1));
        noTimer();
    }

    @Test
    public void malformedDelaysUseBackoffAndNeverStopTheBatch() throws Exception {
        String[][] delays = {{}, {""}, {"0"}, {"-1"}, {"301"}, {"99999999999999999999999999999999"},
                {"tomorrow"}, {"2", "2"}, {"1", "300"}, {"1, 2"}, {"+3"}, {"0.5"}};
        for (String[] values : delays) {
            save(GameResult.Mode.LOCAL);
            problem("submission-deferred", values);
        }
        sync.synchronizeNow(true);
        sync.synchronizeNow(true);
        assertEquals(delays.length, calls.size());
        for (String deadline : query("SELECT next_attempt_at FROM outbox")) {
            assertEquals(Long.toString(NOW.plusSeconds(60).toEpochMilli()), deadline);
        }
        now = NOW.plusSeconds(60);
        for (String[] values : delays) {
            problem("submission-deferred", values);
        }
        background();
        assertEquals(delays.length * 2, calls.size());
        assertEquals(120000, delayMillis);
    }

    @Test
    public void clockSkewNeedsManualRetryAndCanBecomeShort() throws Exception {
        save(GameResult.Mode.LOCAL);
        problem("submission-clock-skew");
        background();
        noTimer();
        reopen();
        background();
        noTimer();
        rows("RETRY1");
        assertNull(store.summary(owner, now).nextRetry());
        problem("submission-clock-skew");
        sync.synchronizeNow(true);
        rows("RETRY2");
        noTimer();
        save(GameResult.Mode.LOCAL);
        problem("submission-deferred", "30");
        background();
        rows("RETRY2", "RETRY1");
        assertEquals(30000, delayMillis);
        problem("submission-deferred", "2");
        sync.synchronizeNow(true);
        rows("RETRY3", "RETRY1");
        assertEquals(2000, delayMillis);
        now = NOW.plusSeconds(2);
        success(200, "ACCEPTED", "ELIGIBLE");
        background();
        rows("SENT4", "RETRY1");
        assertEquals(28000, delayMillis);
        assertNull(setting("time", 0));
        assertEquals("DEFERRED", setting("time", 1));
        assertEquals(payloads.get(0), payloads.get(4));
    }

    @Test
    public void newlyDueItemWaitsForAnotherPassEvenInBackground() throws Exception {
        save(GameResult.Mode.LOCAL);
        save(GameResult.Mode.LOCAL);
        save(GameResult.Mode.LOCAL);
        for (boolean manual : new boolean[]{true, false}) {
            problem("submission-deferred", "1");
            replies.add((exchange, id) -> {
                now = now.plusSeconds(2);
                exchange.getResponseHeaders().add("Retry-After", "1");
                send(exchange, 429, "{\"code\":\"submission-deferred\"}");
            });
            success(201, "ACCEPTED");
            if (manual) {
                sync.synchronizeNow(true);
                save(GameResult.Mode.LOCAL);
                now = now.plusSeconds(1);
            } else {
                background();
            }
            assertEquals(1000, delayMillis);
            assertEquals(1, executor.getQueue().size());
        }
        assertEquals(Arrays.asList("PUT0", "PUT1", "PUT2", "PUT0", "PUT1", "PUT3"), calls);
        rows("RETRY2", "RETRY2", "SENT1", "SENT1");
    }

    @Test
    public void genericFailuresStopBatchEvenWithRetryAfter() throws Exception {
        save(GameResult.Mode.LOCAL);
        save(GameResult.Mode.LOCAL);
        for (String body : Arrays.asList("{}", "proxy", "{\"code\":\"other\"}",
                "{\"code\":\"submission-deferred\",\"code\":\"submission-clock-skew\"}",
                "{\"code\":\"submission-deferred\"} {}")) {
            replies.add((exchange, id) -> {
                exchange.getResponseHeaders().add("Retry-After", "1");
                send(exchange, 429, body);
            });
            rejected(429);
            assertEquals(0, store.summary(owner).timeIssues());
            assertTrue(delayMillis >= 60000);
        }
        replies.add((exchange, id) -> send(exchange, 503, "{\"code\":\"submission-deferred\"}"));
        rejected(503);
        rows("RETRY6", "PENDING0");
        assertEquals(6, calls.size());
    }

    @Test
    public void failedReceiptRollsBackBothTablesAndReplaysOriginalPut() throws Exception {
        rollback(true);
    }

    @Test
    public void failedDeferralRollsBackBothTablesAndRecoversClaim() throws Exception {
        rollback(false);
    }

    private void rollback(boolean receipt) throws Exception {
        save(GameResult.Mode.LOCAL);
        String key = receipt ? "eligibility" : "time";
        execute("CREATE TRIGGER reject_setting BEFORE INSERT ON app_settings WHEN NEW.key LIKE 'outbox."
                + key + ".%' BEGIN SELECT RAISE(ABORT,'forced failure'); END");
        if (receipt) {
            success(201, "ACCEPTED", "INELIGIBLE");
        } else {
            problem("submission-deferred", "5");
        }
        try {
            sync.synchronizeNow(false);
            fail();
        } catch (StorageException expected) {
            rows("SENDING1");
        }
        assertEquals(Arrays.asList("1"), query("SELECT synced_at IS NULL AND server_updated_at IS NULL "
                + "AND submission_status IS NULL AND verification_status IS NULL AND next_attempt_at IS NULL "
                + "AND last_error IS NULL FROM outbox"));
        assertNull(setting("received", 0));
        assertNull(setting("eligibility", 0));
        assertNull(setting("time", 0));
        execute("DROP TRIGGER reject_setting");
        reopen();
        assertEquals(0, store.summary(other).sending());
        success(200, "ACCEPTED", "INELIGIBLE");
        assertEquals(1, sync.synchronizeNow(false).ineligible());
        rows("SENT2");
        assertEquals(payloads.get(0), payloads.get(1));
        assertEquals(Arrays.asList("PUT0", "PUT0"), calls);
        assertEquals(Arrays.asList("|" + owner + ":RED|"),
                query("SELECT value FROM app_settings WHERE key='outbox.owner." + games.get(0) + "'"));
    }

    @Test
    public void timeCodeOnGetIsAnOrdinaryFailureAndDoesNotReopenSentGame() throws Exception {
        save(GameResult.Mode.NETWORK);
        success(201, "PENDING_PEER", "ELIGIBLE");
        sync.synchronizeNow(false);
        problem("submission-deferred", "3");
        rejected(429);
        rows("SENT1");
        assertEquals(60000, delayMillis);
        assertEquals(1, store.summary(owner, now).pendingPeer());
        assertNull(setting("time", 0));
        success(200, "PENDING_PEER");
        sync.synchronizeNow(true);
        assertEquals(300000, delayMillis);
        assertEquals(Arrays.asList("PUT0", "GET0", "GET0"), calls);
    }

    @Test
    public void permanentFailureClearsOnlyItsOwnDelayAndContinues() throws Exception {
        save(GameResult.Mode.LOCAL);
        save(GameResult.Mode.LOCAL);
        problem("submission-clock-skew");
        problem("submission-deferred", "20");
        background();
        save(GameResult.Mode.LOCAL);
        replies.add((exchange, id) -> send(exchange, 422, "{\"code\":\"submission-deferred\"}"));
        success(201, "ACCEPTED", "ELIGIBLE");
        SyncSummary summary = sync.synchronizeNow(true);
        rows("DEAD2", "RETRY1", "SENT1");
        assertNull(setting("time", 0));
        assertEquals("DEFERRED", setting("time", 1));
        assertEquals(1, summary.timeIssues());
        assertEquals(20000, delayMillis);
        assertEquals(Arrays.asList("PUT0", "PUT1", "PUT0", "PUT2"), calls);
    }

    @Test
    public void loginDuringPutCannotInheritManualRetry() throws Exception {
        switchDuringRequest(false);
    }

    @Test
    public void loginDuringGetCannotInheritPeerTimerOrReceipt() throws Exception {
        switchDuringRequest(true);
    }

    private void switchDuringRequest(boolean get) throws Exception {
        save(GameResult.Mode.NETWORK);
        if (get) {
            success(201, "PENDING_PEER");
            success(200, "PENDING_PEER");
        } else {
            problem("submission-deferred", "1");
        }
        sync.synchronizeNow(false);
        if (get) {
            sync.synchronizeNow(true);
        }
        Runnable stale = wakeup;
        now = NOW.plusSeconds(5);
        if (get) {
            success(200, "ACCEPTED", "INELIGIBLE");
        } else {
            problem("submission-clock-skew");
        }
        hold = true;
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch started = new CountDownLatch(1);
        try {
            Future<?> old = workers.submit(() -> {
                try {
                    sync.synchronizeNow(true);
                } catch (AuthenticationException expired) {
                    assertTrue(expired.sessionExpired());
                }
                return null;
            });
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            Future<OnlineAccount> login = workers.submit(() -> {
                started.countDown();
                return account.login();
            });
            assertTrue(started.await(10, TimeUnit.SECONDS));
            release.countDown();
            OnlineAccount next = login.get(10, TimeUnit.SECONDS);
            old.get(10, TimeUnit.SECONDS);
            assertEquals(other, next.playerId());
            assertNull(account.restriction());
            stale.run();
            drain();
            noTimer();
            SyncSummary b = sync.synchronizeNow(true);
            assertEquals(0, b.ineligible() + b.sent() + b.pending() + b.timeIssues());
            assertEquals(get ? 3 : 2, calls.size());
            assertEquals(1, get ? store.summary(owner, now).ineligible() : store.summary(owner, now).timeIssues());
            links.unlink(profile.id());
            links.link(profile.id(), other, installation.installationId());
            sync.synchronizeNow(true);
            assertEquals(get ? 3 : 2, calls.size());
            links.unlink(profile.id());
            links.link(profile.id(), owner, installation.installationId());
            current = owner;
            reopen();
            if (!get) {
                success(200, "ACCEPTED", "ELIGIBLE");
            }
            assertEquals(1, sync.synchronizeNow(true).sent());
            rows(get ? "SENT1" : "SENT3");
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    public void secondUnauthorizedStopsAfterSingleRefresh() throws Exception {
        save(GameResult.Mode.LOCAL);
        save(GameResult.Mode.LOCAL);
        save(GameResult.Mode.LOCAL);
        success(201, "ACCEPTED", "INELIGIBLE");
        replies.add((exchange, id) -> send(exchange, 401, "{}"));
        replies.add((exchange, id) -> send(exchange, 401, "{}"));
        rejected(401);
        assertEquals(1, refreshes);
        assertEquals(Arrays.asList("PUT0", "PUT1", "PUT1"), calls);
        rows("SENT1", "RETRY1", "PENDING0");
        assertEquals(0, store.summary(owner, now).timeIssues());
        noTimer();
    }

    @Test
    public void legacyDatabaseKeepsItsSchemaAndOnlyEnrichesVerifiedPeer() throws Exception {
        save(GameResult.Mode.NETWORK);
        save(GameResult.Mode.LOCAL);
        execute("UPDATE outbox SET state='SENT', submission_status='PENDING_PEER', attempts=1 "
                + "WHERE event_id='" + games.get(0) + "'");
        execute("UPDATE outbox SET state='DEAD', attempts=1 WHERE event_id='" + games.get(1) + "'");
        // A 4.7.0 sender needs a link predating the game, independent of the host clock.
        execute("UPDATE profile_server_links SET linked_at=" + NOW.minusSeconds(500).toEpochMilli());
        execute("DELETE FROM app_settings WHERE key LIKE 'outbox.owner.%'");
        String schema = "SELECT sql FROM sqlite_master ORDER BY name";
        List<String> before = query(schema);
        List<String> history = query("SELECT event_id || payload FROM outbox ORDER BY created_at");
        reopen();
        assertNull(setting("received", 0));
        assertNull(setting("eligibility", 0));
        assertEquals(0, store.summary(owner, now).ineligible());
        success(200, "ACCEPTED", "INELIGIBLE");
        sync.synchronizeNow(true);
        reopen();
        sync.synchronizeNow(true);
        rows("SENT1", "DEAD1");
        assertEquals(Arrays.asList("GET0"), calls);
        assertEquals(Arrays.asList("|" + owner + ":RED|"),
                query("SELECT value FROM app_settings WHERE key='outbox.owner." + games.get(0) + "'"));
        assertEquals(NOW.toString(), setting("received", 0));
        assertEquals("INELIGIBLE", setting("eligibility", 0));
        assertEquals(Arrays.asList("4"), query("PRAGMA user_version"));
        assertEquals(before, query(schema));
        assertEquals(history, query("SELECT event_id || payload FROM outbox ORDER BY created_at"));
        assertEquals(0, store.summary(other).ineligible());
        assertEquals(1, store.summary(owner, now).failed());
        assertNull(setting("received", 1));
    }

    @Test
    public void rollbackOnUnlinkDuringHttpLeavesRecoverableClaim() throws Exception {
        save(GameResult.Mode.LOCAL);
        hold = true;
        success(201, "ACCEPTED", "ELIGIBLE");
        sync.synchronizeInBackground();
        assertTrue(arrived.await(10, TimeUnit.SECONDS));
        links.unlink(profile.id());
        links.link(profile.id(), other, installation.installationId());
        release.countDown();
        drain();
        rows("SENDING1");
        assertNull(setting("received", 0));
        assertEquals(0, store.summary(other).sending());
        links.unlink(profile.id());
        links.link(profile.id(), owner, installation.installationId());
        reopen();
        success(200, "ACCEPTED", "ELIGIBLE");
        sync.synchronizeNow(false);
        rows("SENT2");
        assertEquals(payloads.get(0), payloads.get(1));
    }

    @Test
    public void backgroundAndManualShareOneShortDeadline() throws Exception {
        save(GameResult.Mode.LOCAL);
        save(GameResult.Mode.LOCAL);
        hold = true;
        problem("submission-deferred", "10");
        success(201, "ACCEPTED");
        sync.synchronizeInBackground();
        assertTrue(arrived.await(10, TimeUnit.SECONDS));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        try {
            Future<SyncSummary> manual = worker.submit(() -> {
                started.countDown();
                return sync.synchronizeNow(true);
            });
            assertTrue(started.await(10, TimeUnit.SECONDS));
            release.countDown();
            assertEquals(NOW.plusSeconds(10), manual.get(10, TimeUnit.SECONDS).nextRetry());
            drain();
            rows("RETRY1", "SENT1");
            assertEquals(1, executor.getQueue().size());
            now = NOW.plusSeconds(10);
            success(201, "ACCEPTED");
            wakeup.run();
            drain();
            rows("SENT2", "SENT1");
            assertEquals(Arrays.asList("PUT0", "PUT1", "PUT0"), calls);
            noTimer();
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    private final class Login implements OidcTokenClient {
        @Override public TokenSet login() {
            current = other;
            return new TokenSet(UUID.randomUUID().toString(), null, null, NOW.plusSeconds(900));
        }
        @Override public TokenSet refresh(TokenSet current) { refreshes++; return current; }
        @Override public void revoke(TokenSet tokens) { }
    }

    private static final class Tokens implements TokenStore {
        private TokenSet value = new TokenSet(UUID.randomUUID().toString(), null, null, NOW.plusSeconds(900));
        @Override public TokenSet load() { return value; }
        @Override public void save(TokenSet tokens) { value = tokens; }
        @Override public void clear() {
            value = null;
        }
    }
}
