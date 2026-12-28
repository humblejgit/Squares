package cz.humblej.squares.auth;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cz.humblej.identity.client.AuthenticatedSession;
import cz.humblej.identity.client.AuthenticationException;
import cz.humblej.identity.client.HttpTransport;
import cz.humblej.identity.client.LoginAttempt;
import cz.humblej.identity.client.OidcConfiguration;
import cz.humblej.identity.client.OidcTokenClient;
import cz.humblej.identity.client.TokenStore;
import cz.humblej.identity.desktop.DpapiTokenStore;
import cz.humblej.identity.desktop.OidcClient;
import cz.humblej.identity.model.InstallationInfo;
import cz.humblej.squares.app.AppPaths;
import cz.humblej.squares.persistence.StorageException;
import cz.humblej.squares.persistence.SyncAccessStore;
import cz.humblej.squares.ui.Messages;
import cz.humblej.squares.model.GameResult;
import cz.humblej.squares.model.PlayerResult;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Squares-specific mapping built on the reusable authenticated identity session. */
public final class OnlineAccountService {
    private final AuthenticatedSession session;
    private final ObjectMapper mapper;
    private SyncAccessStore access;
    private UUID installationId;
    private UUID playerId;
    private boolean checkedSession;
    private boolean verified;
    private volatile SyncRestriction restriction;
    private volatile boolean clearFailed;
    // Keep unsaved decisions across login/logout, independently of the current UI state.
    private final Set<String> pendingRevocations = new HashSet<>();
    private volatile boolean saveFailed;
    private Supplier<Object> sessionIdentity = () -> null;
    private RecoveryContext confirmation;
    private Consumer<RecoveryContext> onRecovered;
    private Runnable onRestriction = () -> { };

    private Runnable onSessionChange = () -> { };

    public void configureSync(SyncAccessStore access, UUID installationId, Runnable onRestriction,
                              Runnable onSessionChange, Supplier<Object> sessionIdentity,
                              Consumer<RecoveryContext> onRecovered) {
        this.onRecovered = onRecovered;
        this.sessionIdentity = sessionIdentity;
        this.onSessionChange = onSessionChange;
        this.access = access;
        this.installationId = installationId;
        this.onRestriction = onRestriction;
    }

    public SyncRestriction restriction() {
        return restriction;
    }

    public String revocationWarning() {
        return saveFailed ? Messages.text("SYNC_REVOCATION_SAVE_FAILED") : null;
    }

    public String restrictionMessage() {
        SyncRestriction current = restriction;
        if (current == null) {
            return null;
        }
        String message = current.message();
        if (saveFailed) {
            if (current != SyncRestriction.REVOKED) {
                message += " " + SyncRestriction.REVOKED.message();
            }
            message += " " + Messages.text("SYNC_REVOCATION_SAVE_FAILED");
        }
        return message + (clearFailed ? " " + Messages.text("SYNC_CLEAR_FAILED") : "");
    }

    /** Text for both the error popup and the account panel shown after it. */
    public String failureMessage(AuthenticationException failure) {
        String current = restrictionMessage();
        if (current != null && (saveFailed || failure.httpStatus() == 403)) {
            return current;
        }
        return failure.sessionExpired() ? Messages.ONLINE_SESSION_EXPIRED : failure.getMessage();
    }

    private interface Request {
        HttpTransport.Response send() throws AuthenticationException;
    }

    // Personal operations, including their responses, are serialized with login/logout.
    // Public reads never change the session or the queue.
    private HttpTransport.Response personal(Request request) throws AuthenticationException {
        try {
            if (!checkedSession && access != null && access.discardSession()) {
                forgetDeletedAccount();
                throw SyncRestriction.DELETED.failure();
            }
            checkedSession = true;
        } catch (StorageException e) {
            throw new AuthenticationException(Messages.SYNC_STATE_LOAD_FAILED, e);
        }
        try {
            return request.send();
        } catch (AuthenticationException failure) {
            SyncRestriction reason = SyncRestriction.from(failure);
            if (reason == null) {
                throw failure;
            }
            verified = false;
            confirmation = null;
            restriction = reason;
            if (reason == SyncRestriction.DELETED) {
                forgetDeletedAccount();
            } else if (reason == SyncRestriction.REVOKED && access != null && playerId != null) {
                pendingRevocations.add(pair());
                persistRevocation();
            }
            onRestriction.run();
            throw new AuthenticationException(restrictionMessage(), null, false, 403, failure.problemCode());
        }
    }

    /** No network or storage access. A missing player cannot support confirmation. */
    public synchronized RecoveryContext recoveryContext() {
        if (restriction != SyncRestriction.REVOKED || playerId == null || access == null || !hasSession()) {
            return null;
        }
        if (confirmation == null) {
            confirmation = new RecoveryContext(playerId, installationId, sessionIdentity.get());
        }
        return confirmation;
    }

    private boolean current(RecoveryContext context) {
        return context != null && context == confirmation && restriction == SyncRestriction.REVOKED
                && hasSession() && context.matches(playerId, installationId, sessionIdentity.get());
    }

    /** Explicit user action only. Serialize with login/logout, never hold SQLite across HTTP. */
    public synchronized RecoveryResult verifyRecovery(RecoveryContext context) {
        if (!current(context)) {
            return RecoveryResult.STALE;
        }
        try {
            if (pendingRevocations.contains(pair())) {
                persistRevocation();
                if (saveFailed) {
                    return RecoveryResult.STORAGE_ERROR;
                }
            }
            if (!access.revoked(playerId, installationId)) {
                return retainRevocation();
            }
            HttpTransport.Response response;
            try {
                response = session.get("/me/installations/" + installationId);
            } catch (AuthenticationException failure) {
                if (failure.sessionExpired() || !hasSession() || failure.httpStatus() == 401) {
                    return RecoveryResult.LOGIN_REQUIRED;
                }
                if (!current(context)) {
                    return RecoveryResult.STALE;
                }
                return recoveryFailure(failure);
            }
            if (!current(context)) {
                return RecoveryResult.STALE;
            }
            if (!allowed(response, context)) {
                return RecoveryResult.UNVERIFIED;
            }
            // The account monitor protects the checked generation through commit and publication.
            access.removeRevocation(playerId, installationId);
            restriction = null;
            verified = false;
            onRecovered.accept(context);
            return RecoveryResult.RESTORED;
        } catch (StorageException failure) {
            return retainRevocation();
        } finally {
            confirmation = null;
        }
    }

    private RecoveryResult retainRevocation() {
        // Even a failed commit may have taken effect. Re-establish the guard before another check.
        pendingRevocations.add(pair());
        saveFailed = true;
        return RecoveryResult.STORAGE_ERROR;
    }

    private RecoveryResult recoveryFailure(AuthenticationException failure) {
        SyncRestriction reason = SyncRestriction.from(failure);
        if (reason == SyncRestriction.BLOCKED || reason == SyncRestriction.DELETED) {
            accountDenied(reason, 403);
            return reason == SyncRestriction.BLOCKED ? RecoveryResult.BLOCKED : RecoveryResult.DELETED;
        }
        if (reason == SyncRestriction.REVOKED) {
            return RecoveryResult.REVOKED;
        }
        if (failure.httpStatus() == 404 && "installation-not-registered".equals(failure.problemCode())) {
            return RecoveryResult.NOT_REGISTERED;
        }
        return RecoveryResult.UNVERIFIED;
    }

    private static final String MEDIA_TOKEN = "[!#$%&'*+.^_\u0060|~0-9a-z-]+";
    private static final Pattern JSON_MEDIA = Pattern.compile(
            "application/json(?:[ \\t]*;[ \\t]*" + MEDIA_TOKEN + "=(?:" + MEDIA_TOKEN + "|\"[^\"\\r\\n]*\"))*",
            Pattern.CASE_INSENSITIVE);

    private boolean allowed(HttpTransport.Response response, RecoveryContext context) {
        String media = response.singleHeader("Content-Type");
        if (response.status() != 200 || media == null || !JSON_MEDIA.matcher(media).matches()) {
            return false;
        }
        try {
            JsonNode json = mapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(response.body());
            // Comparing canonical strings also rejects shortened UUIDs accepted by UUID.fromString.
            return json != null && json.isObject() && json.size() == 3
                    && "ALLOWED".equals(json.path("status").textValue())
                    && context.playerId().toString().equalsIgnoreCase(json.path("playerId").textValue())
                    && context.installationId().toString().equalsIgnoreCase(json.path("installationId").textValue());
        } catch (IOException invalid) {
            return false;
        }
    }

    private String pair() {
        return playerId + "." + installationId;
    }

    private void persistRevocation() {
        try {
            access.revoke(playerId, installationId);
            pendingRevocations.remove(pair());
            saveFailed = false;
        } catch (StorageException failure) {
            saveFailed = true;
        }
    }

    // Only retry SQLite. A successful save still leaves the pair revoked.
    public synchronized void checkRevocation() throws AuthenticationException {
        if (playerId != null && pendingRevocations.contains(pair())) {
            persistRevocation();
            throw accountDenied(SyncRestriction.REVOKED, 403);
        }
        if (playerId != null && restriction == SyncRestriction.REVOKED) {
            throw SyncRestriction.REVOKED.failure();
        }
    }

    private AuthenticationException accountDenied(SyncRestriction reason, int httpStatus) {
        confirmation = null;
        restriction = reason;
        if (reason == SyncRestriction.DELETED) {
            forgetDeletedAccount();
        }
        onRestriction.run();
        return new AuthenticationException(restrictionMessage(), null, false, httpStatus,
                reason == SyncRestriction.REVOKED ? "installation-revoked" : null);
    }

    private void forgetDeletedAccount() {
        restriction = SyncRestriction.DELETED;
        verified = false;
        playerId = null;
        clearFailed = !session.discard();
        onSessionChange.run();
        if (access != null) {
            try {
                access.setDiscardSession(clearFailed);
            } catch (StorageException e) {
                clearFailed = true;
            }
        }
    }

    public synchronized void requireOwner(UUID expected) throws AuthenticationException {
        if (restriction != null) {
            throw restriction.failure();
        }
        checkPlayer(expected);
    }

    public synchronized void checkPlayer(UUID expected) throws AuthenticationException {
        if (!verified && restriction != null) {
            throw restriction.failure();
        }
        if (!verified || expected == null || !expected.equals(playerId) || !hasSession()) {
            throw new AuthenticationException(Messages.ONLINE_SESSION_EXPIRED, null, true);
        }
    }

    OnlineAccountService(
            OidcConfiguration configuration,
            OidcTokenClient oidcClient,
            TokenStore tokenStore,
            HttpTransport transport,
            ObjectMapper mapper,
            Clock clock) {
        this.mapper = mapper;
        this.session = new AuthenticatedSession(
                configuration, oidcClient, tokenStore, transport, mapper, clock);
    }

    public static OnlineAccountService systemDefault() {
        Path dataDirectory = AppPaths.dataDirectory();
        OidcConfiguration configuration = new OidcConfiguration(
                URI.create(setting("squares.oidc.issuer", "SQUARES_DESKTOP_OIDC_ISSUER",
                        "http://localhost:9090/realms/squares")),
                URI.create(setting("squares.api.base-uri", "SQUARES_DESKTOP_API_BASE_URI",
                        "http://localhost:8080/api/v1")),
                setting("squares.oidc.client-id", "SQUARES_DESKTOP_OIDC_CLIENT_ID",
                        "squares-desktop"));
        Clock clock = Clock.systemUTC();
        ObjectMapper mapper = new ObjectMapper();
        return new OnlineAccountService(
                configuration,
                new OidcClient(configuration, clock),
                new DpapiTokenStore(dataDirectory.resolve("oidc-session.dat")),
                new HttpTransport(),
                mapper,
                clock);
    }

    public boolean hasSession() {
        return session.hasSession();
    }

    public String consumeRestorationWarning() {
        return session.consumeRestorationWarning();
    }

    public synchronized OnlineAccount login() throws AuthenticationException {
        return login(new LoginAttempt());
    }

    public synchronized OnlineAccount login(LoginAttempt attempt) throws AuthenticationException {
        attempt.checkCancelled();
        session.login(attempt);
        confirmation = null;
        onSessionChange.run();
        verified = false;
        playerId = null;
        restriction = null;
        clearFailed = false;
        saveFailed = false;
        checkedSession = true;
        if (access != null) {
            try {
                access.setDiscardSession(false);
            } catch (StorageException e) {
                session.discard();
                throw new AuthenticationException(Messages.SYNC_STATE_SAVE_FAILED, e);
            }
        }
        return getMe();
    }

    public synchronized OnlineAccount getMe() throws AuthenticationException {
        verified = false;
        if (saveFailed && playerId != null && restriction == SyncRestriction.REVOKED) {
            checkRevocation();
        }
        HttpTransport.Response response = personal(() -> session.get("/me"));
        String status;
        UUID returned;
        try {
            JsonNode json = mapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(response.body());
            status = json == null ? null : json.path("accountStatus").textValue();
            String id = json == null ? null : json.path("playerId").textValue();
            if (response.status() != 200 || id == null || id.length() != 36) {
                throw new IllegalArgumentException("Invalid account response");
            }
            returned = UUID.fromString(id);
            if (!returned.toString().equalsIgnoreCase(id)) {
                throw new IllegalArgumentException("Invalid player ID");
            }
        } catch (IOException | IllegalArgumentException e) {
            throw accountDenied(SyncRestriction.INVALID_ACCOUNT, response.status());
        }
        // 4.7.0 reports restrictions in a successful /me response. Never treat
        // malformed data, localized text or an unexpected identity as deletion.
        if (playerId != null && !playerId.equals(returned)) {
            throw accountDenied(SyncRestriction.INVALID_ACCOUNT, response.status());
        }
        if (!"ACTIVE".equals(status) && !"BLOCKED".equals(status) && !"DELETED".equals(status)) {
            throw accountDenied(SyncRestriction.INVALID_ACCOUNT, response.status());
        }
        // A pre-identity refusal belongs only to that attempt. Never promote it to a pair.
        if (playerId == null && restriction == SyncRestriction.REVOKED) {
            restriction = null;
        }
        playerId = returned;
        saveFailed = pendingRevocations.contains(pair());
        if (!"ACTIVE".equals(status)) {
            SyncRestriction reason = "BLOCKED".equals(status) ? SyncRestriction.BLOCKED
                    : SyncRestriction.DELETED;
            throw accountDenied(reason, response.status());
        }
        if (access != null) {
            try {
                checkRevocation();
                if (access.revoked(playerId, installationId)) {
                    throw accountDenied(SyncRestriction.REVOKED, 403);
                }
                // Independent housekeeping after a valid ACTIVE response. No player can own this marker.
                if (access.revoked(null, installationId)) {
                    access.clearUnresolvedRevocation(installationId);
                }
            } catch (StorageException e) {
                throw new AuthenticationException(e.getMessage(), e);
            }
        }
        HttpTransport.Response profileResponse = personal(() -> session.get("/me/profile", true));
        OnlinePlayer player = profileResponse.status() == 404
                ? null : parsePlayer(profileResponse.body());
        if (player != null && !playerId.toString().equalsIgnoreCase(player.playerId())) {
            throw new AuthenticationException(Messages.ONLINE_SESSION_EXPIRED, null, true);
        }
        verified = true;
        return new OnlineAccount(status, playerId, player == null, player, sessionIdentity.get());
    }

    public synchronized OnlinePlayer putProfile(String handle, String displayName)
            throws AuthenticationException {
        if (handle == null || !handle.matches("^[a-z0-9][a-z0-9_-]{2,23}$")) {
            throw new AuthenticationException(
                    "Uživatelské jméno musí mít 3–24 znaků, začínat písmenem nebo číslem "
                            + "a obsahovat jen a–z, 0–9, _ nebo -.");
        }
        String normalizedName = displayName == null ? "" : displayName.trim();
        if (normalizedName.isEmpty() || normalizedName.length() > 40) {
            throw new AuthenticationException("Zobrazované jméno musí mít 1–40 znaků.");
        }

        String body;
        try {
            body = mapper.createObjectNode()
                    .put("handle", handle)
                    .put("displayName", normalizedName)
                    .toString();
        } catch (RuntimeException exception) {
            throw new AuthenticationException(
                    "Profil se nepodařilo připravit k odeslání.", exception);
        }

        return parsePlayer(personal(() -> session.putJson("/me/profile", body)).body());
    }

    private void requireInstallation(UUID requested) throws AuthenticationException {
        if (!installationId.equals(requested)) {
            throw new AuthenticationException(Messages.ONLINE_SESSION_EXPIRED, null, true);
        }
    }

    public synchronized void registerInstallation(InstallationInfo installation)
            throws AuthenticationException {
        String body;
        try {
            body = mapper.createObjectNode()
                    .put("platform", installation.platform())
                    .put("appVersion", installation.appVersion())
                    .put("coreVersion", installation.coreVersion())
                    .put("locale", installation.locale())
                    .toString();
        } catch (RuntimeException exception) {
            throw new AuthenticationException(
                    "Registraci instalace se nepodařilo připravit.", exception);
        }

        if (access != null) {
            requireInstallation(installation.installationId());
            checkPlayer(playerId);
        }
        HttpTransport.Response response = personal(() -> session.putJson(
                "/me/installations/" + installation.installationId(), body));
        try {
            JsonNode json = mapper.readTree(response.body());
            UUID returned = UUID.fromString(requiredTextUnchecked(json, "installationId"));
            if (!installation.installationId().equals(returned)) {
                throw new IllegalArgumentException("Installation ID mismatch");
            }
            restriction = null;
        } catch (IOException | IllegalArgumentException exception) {
            throw new AuthenticationException(
                    "Squares server vrátil neplatnou registraci instalace.", exception);
        }
    }

    public synchronized GameSubmissionStatus submitGame(
            GameResult game, PlayerResult.Seat submittedBySeat,
            UUID playerId, UUID installationId, String coreVersion) throws AuthenticationException {
        PlayerResult submitter = submittedBySeat == PlayerResult.Seat.RED
                ? game.redPlayer() : game.bluePlayer();
        if (submitter.playerType() != PlayerResult.PlayerType.PROFILE) {
            throw new AuthenticationException(
                    "Výsledek nelze odeslat za hráče bez místního profilu.");
        }

        ObjectNode body = mapper.createObjectNode();
        body.put("rulesVersion", 1);
        body.put("coreVersion", coreVersion);
        body.put("mode", game.mode().name());
        body.put("finishReason", game.finishReason().name());
        body.put("startedAt", game.startedAt().toString());
        body.put("finishedAt", game.finishedAt().toString());
        body.put("rows", game.rows());
        body.put("columns", game.columns());
        body.put("thinkingTimeLimitSeconds", game.thinkingTimeLimitSeconds());
        body.put("totalSeconds", game.totalSeconds());
        body.put("randomInitialEdges", game.randomInitialEdges());
        if (game.cpuDifficulty() != null) {
            body.put("cpuDifficulty", game.cpuDifficulty().name());
        }
        body.put("submittedBySeat", submittedBySeat.name());
        ArrayNode players = body.putArray("players");
        addPlayer(players, game.redPlayer(), submittedBySeat, playerId);
        addPlayer(players, game.bluePlayer(), submittedBySeat, playerId);

        if (access != null) {
            requireInstallation(installationId);
            requireOwner(playerId);
        }
        HttpTransport.Response response = personal(() -> session.putJson(
                "/me/game-submissions/" + game.gameId(), body.toString(),
                Collections.singletonMap(
                        "X-Squares-Installation-Id", installationId.toString())));
        return parseSubmissionStatus(response, game.gameId(), true);
    }

    public synchronized GameSubmissionStatus getGameSubmission(UUID gameId)
            throws AuthenticationException {
        if (access != null) {
            requireOwner(playerId);
        }
        return parseSubmissionStatus(
                personal(() -> session.get("/me/game-submissions/" + gameId)), gameId, false);
    }

    public LeaderboardPage getCasualLeaderboard(int limit, String cursor)
            throws AuthenticationException {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("Leaderboard limit must be between 1 and 100.");
        }
        String path = "/leaderboards/casual?limit=" + limit;
        if (cursor != null && !cursor.trim().isEmpty()) {
            path += "&cursor=" + cursor.trim();
        }
        return parseLeaderboardPage(session.getPublic(path).body());
    }

    public synchronized LeaderboardEntry getMyCasualLeaderboardEntry()
            throws AuthenticationException {
        HttpTransport.Response response = personal(() -> session.get(
                "/me/leaderboards/casual", true));
        return response.status() == 404 ? null : parseLeaderboardEntry(response.body());
    }

    public synchronized void logout() {
        session.logout();
        confirmation = null;
        onSessionChange.run();
        verified = false;
        playerId = null;
        restriction = null;
        saveFailed = false;
    }

    private OnlinePlayer parsePlayer(byte[] body) throws AuthenticationException {
        try {
            return parsePlayer(mapper.readTree(body));
        } catch (IOException exception) {
            throw new AuthenticationException(
                    "Squares server vrátil neplatná data profilu.", exception);
        }
    }

    private static void addPlayer(ArrayNode players, PlayerResult player,
                                  PlayerResult.Seat submittedBySeat, UUID playerId) {
        ObjectNode json = players.addObject();
        json.put("seat", player.seat().name());
        json.put("playerType", player.playerType().name());
        if (player.seat() == submittedBySeat) {
            json.put("playerId", playerId.toString());
        }
        json.put("displayNameSnapshot", player.displayName());
        json.put("score", player.score());
        json.put("thinkingSeconds", player.thinkingSeconds());
        json.put("outcome", player.outcome().name());
    }

    private GameSubmissionStatus parseSubmissionStatus(HttpTransport.Response response,
                                                       UUID expectedGameId, boolean put)
            throws AuthenticationException {
        try {
            JsonNode json = mapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(response.body());
            if ((response.status() != 200 && !(put && response.status() == 201))
                    || json == null || !expectedGameId.toString().equalsIgnoreCase(json.path("gameId").textValue())
                    || !json.path("ranked").isBoolean() || json.get("ranked").booleanValue()) {
                throw new IllegalArgumentException("Invalid submission response");
            }
            String state = requiredTextUnchecked(json, "submissionStatus");
            String verification = requiredTextUnchecked(json, "verificationStatus");
            Instant received = Instant.parse(requiredTextUnchecked(json, "receivedAt"));
            Instant updated = Instant.parse(requiredTextUnchecked(json, "updatedAt"));
            // Ensure the server time fits SQLite's millisecond column before accepting the ACK.
            updated.toEpochMilli();
            received.toEpochMilli();
            if (received.isBefore(Instant.EPOCH) || received.isAfter(Instant.parse("9999-12-31T23:59:59Z"))
                    || updated.isBefore(received) || updated.isAfter(Instant.parse("9999-12-31T23:59:59Z"))) {
                throw new IllegalArgumentException("Invalid submission time");
            }
            GameSubmissionStatus.Eligibility eligibility = GameSubmissionStatus.Eligibility.fromHeader(
                    response.singleHeader("X-Squares-Score-Eligibility"));
            boolean valid = (("ACCEPTED".equals(state) || "PENDING_PEER".equals(state))
                    && "UNVERIFIED".equals(verification))
                    || ("MATCHED".equals(state) && "PEER_CONFIRMED".equals(verification))
                    || ("CONFLICTED".equals(state) && "CONFLICTED".equals(verification));
            if (!valid || (eligibility == GameSubmissionStatus.Eligibility.INELIGIBLE
                    && (!"ACCEPTED".equals(state) || !received.equals(updated)))) {
                throw new IllegalArgumentException("Inconsistent submission response");
            }
            return new GameSubmissionStatus(expectedGameId, state, verification, false,
                    received, updated, eligibility, response.status() == 201);
        } catch (IOException | IllegalArgumentException | java.time.DateTimeException | ArithmeticException exception) {
            throw new AuthenticationException(
                    "Squares server vrátil neplatný stav synchronizace.", exception);
        }
    }

    private LeaderboardPage parseLeaderboardPage(byte[] body)
            throws AuthenticationException {
        try {
            JsonNode json = mapper.readTree(body);
            if (!"casual".equals(requiredTextUnchecked(json, "board"))
                    || !"TOTAL_SCORE".equals(requiredTextUnchecked(json, "rankingMetric"))) {
                throw new IllegalArgumentException("Unexpected leaderboard type");
            }
            List<LeaderboardEntry> entries = new ArrayList<LeaderboardEntry>();
            JsonNode array = json.get("entries");
            if (array == null || !array.isArray()) {
                throw new IllegalArgumentException("Missing entries");
            }
            for (JsonNode entry : array) {
                entries.add(parseLeaderboardEntry(entry));
            }
            return new LeaderboardPage(
                    entries,
                    text(json, "nextCursor"),
                    Instant.parse(requiredTextUnchecked(json, "generatedAt")));
        } catch (IOException | IllegalArgumentException exception) {
            throw new AuthenticationException(
                    "Squares server vrátil neplatný globální žebříček.", exception);
        }
    }

    private LeaderboardEntry parseLeaderboardEntry(byte[] body)
            throws AuthenticationException {
        try {
            return parseLeaderboardEntry(mapper.readTree(body));
        } catch (IOException | IllegalArgumentException exception) {
            throw new AuthenticationException(
                    "Squares server vrátil neplatné umístění hráče.", exception);
        }
    }

    private static LeaderboardEntry parseLeaderboardEntry(JsonNode json) {
        JsonNode player = json.get("player");
        JsonNode statistics = json.get("statistics");
        if (player == null || statistics == null) {
            throw new IllegalArgumentException("Missing leaderboard entry data");
        }
        OnlinePlayer onlinePlayer = parsePlayer(player);
        LeaderboardStatistics values = new LeaderboardStatistics(
                requiredLong(statistics, "games"),
                requiredLong(statistics, "wins"),
                requiredLong(statistics, "draws"),
                requiredLong(statistics, "losses"),
                requiredLong(statistics, "totalScore"),
                requiredDouble(statistics, "winPercentage"));
        return new LeaderboardEntry(requiredLong(json, "rank"), onlinePlayer, values);
    }

    private static OnlinePlayer parsePlayer(JsonNode json) {
        return new OnlinePlayer(
                requiredTextUnchecked(json, "playerId"),
                requiredTextUnchecked(json, "handle"),
                requiredTextUnchecked(json, "displayName"),
                json.path("revision").asLong());
    }

    private static String requiredTextUnchecked(JsonNode json, String field) {
        String value = text(json, field);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("Missing " + field);
        }
        return value;
    }

    private static long requiredLong(JsonNode json, String field) {
        JsonNode value = json.get(field);
        if (value == null || !value.isNumber() || value.asLong() < 0) {
            throw new IllegalArgumentException("Missing or invalid " + field);
        }
        return value.asLong();
    }

    private static double requiredDouble(JsonNode json, String field) {
        JsonNode value = json.get(field);
        if (value == null || !value.isNumber()) {
            throw new IllegalArgumentException("Missing or invalid " + field);
        }
        double number = value.asDouble();
        if (number < 0.0 || number > 100.0) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return number;
    }

    private static String text(JsonNode json, String field) {
        JsonNode value = json == null ? null : json.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static String setting(String property, String environment, String defaultValue) {
        String value = System.getProperty(property);
        if (value == null || value.trim().isEmpty()) {
            value = System.getenv(environment);
        }
        return value == null || value.trim().isEmpty() ? defaultValue : value.trim();
    }
}
