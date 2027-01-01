package cz.humblej.squares.server.identity;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import cz.humblej.squares.server.submission.ConversionLab.Step;
import cz.humblej.squares.server.submission.ConversionLab;
import cz.humblej.squares.server.submission.LockedComparison;
import cz.humblej.squares.server.submission.LockedComparison.Proof;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import cz.humblej.squares.server.submission.SubmissionClock;
import cz.humblej.squares.server.submission.HistoricalFormats;
import cz.humblej.squares.server.submission.HistoryComparison;
import cz.humblej.squares.server.submission.HistoryComparison.Evidence;
import cz.humblej.squares.server.submission.HistoryComparison.Path;
import cz.humblej.squares.server.submission.PutGameSubmissionRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(ContextShutdownCheck.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(properties = "humblej.identity.block-expiry-delay=PT1H")
@Testcontainers
@Import(IdentityApiIntegrationTest.TestJwtConfiguration.class)
class CasualScoringIntegrationTest {
    private static final String ISSUER = "https://identity.squares.test";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4-alpine")
            .withDatabaseName("squares")
            .withUsername("squares")
            .withPassword("squares-test");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("humblej.identity.oidc.issuer", () -> ISSUER);
        registry.add("humblej.identity.oidc.audience", () -> "squares-api");
        registry.add("humblej.identity.oidc.jwk-set-uri", () -> "https://identity.squares.test/jwks");
    }

    @Autowired
    private WebApplicationContext applicationContext;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private tools.jackson.databind.ObjectMapper mapper;

    private MockMvc mockMvc;

    @MockitoSpyBean
    private SubmissionClock decisionClock;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders
                .webAppContextSetup(applicationContext)
                .apply(springSecurity())
                .build();
    }

    private record Player(String subject, UUID id, UUID installation) {}
    private record Stats(long games, long wins, long draws, long losses, long score) {
        Stats plus(Stats other) {
            return new Stats(games + other.games, wins + other.wins, draws + other.draws,
                    losses + other.losses, score + other.score);
        }
    }

    private static final Stats WIN = new Stats(1, 1, 0, 0, 8);
    private static final Stats LOSS = new Stats(1, 0, 0, 1, 4);
    private static final Stats DRAW = new Stats(1, 0, 1, 0, 6);
    private static final String SUBMISSIONS = "/api/v1/me/game-submissions/{id}";
    private Player a;
    private Player b;

    private void players(boolean profileA) throws Exception {
        a = player(profileA);
        b = player(true);
        standings(null, null);
    }

    private Player player(boolean profile) throws Exception {
        String subject = "casual-" + UUID.randomUUID();
        UUID id = resolvePlayerId(subject);
        Player player = new Player(subject, id, registerInstallation(subject));
        if (profile) {
            createProfile(player);
        }
        return player;
    }

    private void createProfile(Player player) throws Exception {
        putProfile(player.subject, player.subject.substring(0, 20), "Casual player");
    }

    // Synthetic state only: there is no account removal operation yet.
    private void markDeleted(Player owner) {
        assertEquals(1, jdbc.update("UPDATE accounts SET status='DELETED' WHERE account_id=? AND status='ACTIVE'",
                account(owner)));
    }

    private void alias(Player owner) {
        UUID id = account(owner);
        jdbc.update("INSERT INTO account_removals(request_id,account_id) VALUES (gen_random_uuid(),?)", id);
        jdbc.update("UPDATE account_removals SET phase='PROCESSING' WHERE account_id=?", id);
        jdbc.update("INSERT INTO removal_aliases(player_id,account_id) VALUES (?,?)", owner.id, id);
    }

    @Test
    void incompleteDeletedProfileTemporarilyStopsPublication() throws Exception {
        players(true);
        Game game = new Game("LOCAL", 8, 4);
        game.request(a, game.body(a).put("coreVersion", "4.7.1")).andExpect(status().isCreated());
        var profile = publicEntry(a).get("player");
        assertEquals(a.id.toString(), profile.get("playerId").asText());
        assertEquals(a.subject.substring(0, 20), profile.get("handle").asText());
        assertEquals("Casual player", profile.get("displayName").asText());
        assertEquals(1, profile.get("revision").asLong());
        Instant.parse(profile.get("createdAt").asText());

        markDeleted(a);
        mockMvc.perform(get("/api/v1/leaderboards/casual"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("leaderboard-unavailable"));
        alias(a);
        assertNull(publicEntry(a));
        assertEquals(WIN, readStats(a));
    }

    @Test
    void blockedAndRevokedOwnersKeepTheirPublicProfileAndStatistics() throws Exception {
        players(true);
        Game game = new Game("LOCAL", 8, 4);
        game.request(a, game.body(a).put("coreVersion", "4.7.1")).andExpect(status().isCreated());
        var entry = publicEntry(a);
        assertEquals(WIN, readStats(a));
        installation("REVOKE", 0, "APPLIED");
        registration(a.subject, a.installation).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("installation-revoked"));
        assertEquals(entry, publicEntry(a));
        installation("ALLOW", 1, "APPLIED");
        UUID block = UUID.randomUUID();
        assertEquals("CREATED", jdbc.queryForObject("SELECT block_account(?,?,'test','test')",
                String.class, account(a), block));
        read(game, a).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("account-blocked"));
        assertEquals(entry, publicEntry(a));
        assertEquals("UNBLOCKED", jdbc.queryForObject("SELECT unblock_account(?,?,'test','test')",
                String.class, account(a), block));
        assertEquals(entry, publicEntry(a));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deletedOwnerKeepsMatchedScoresAndPeerCanReplayLostResponse(boolean deletedRed) throws Exception {
        players(true);
        Game game = new Game("NETWORK", 8, 4);
        Player owner = deletedRed ? a : b;
        Player peer = deletedRed ? b : a;
        var original = game.body(owner).put("coreVersion", "4.7.1");
        var reply = game.body(peer).put("coreVersion", "4.7.1");
        response(game.request(owner, original), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        var accepted = response(game.request(peer, reply), game, 201, true, "MATCHED", "PEER_CONFIRMED");
        standings(WIN, LOSS);
        var peerEntry = publicEntry(peer);
        markDeleted(owner);
        alias(owner);

        read(game, owner).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("account-deleted"));
        game.request(owner, original).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("account-deleted"));
        assertEquals(accepted, response(game.request(peer, reply), game, 200, true, "MATCHED", "PEER_CONFIRMED"));
        assertEquals(accepted, response(read(game, peer), game, 200, true, "MATCHED", "PEER_CONFIRMED"));
        assertEquals(peerEntry, publicEntry(peer));
        assertEquals(WIN, readStats(a));
        assertEquals(LOSS, readStats(b));
        assertNetworkOwners(game, "MATCHED");
    }

    private void assertNetworkOwners(Game game, String state) {
        counts(game, 2, 0);
        game.assertSeat("RED", a.id, "PROFILE", 8, "WIN");
        game.assertSeat("BLUE", b.id, "PROFILE", 4, "LOSS");
        for (Player owner : List.of(a, b)) {
            assertEquals(1, jdbc.queryForObject("""
                    SELECT count(*) FROM game_submissions
                    WHERE game_id=? AND submitted_by_account_id=? AND submitted_by_player_id=?
                      AND installation_id=? AND status=?
                    """, Integer.class, game.id, account(owner), owner.id, owner.installation, state));
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false", "false,false", "true,true", "false,true"})
    void latePeerAfterDeletionDistinguishesNameConflictFromOwnReplay(boolean deletedRed, boolean differentName)
            throws Exception {
        players(true);
        Player owner = deletedRed ? a : b;
        Player peer = deletedRed ? b : a;
        Game game = new Game("NETWORK", 8, 4);
        var original = game.body(owner).put("coreVersion", "4.7.1");
        var late = game.body(peer).put("coreVersion", "4.7.1");
        response(game.request(owner, original), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        counts(game, 1, 0);
        standings(deletedRed ? WIN : null, deletedRed ? null : LOSS);
        markDeleted(owner);
        alias(owner);
        error(read(game, peer), 404);
        assertEquals(deletedRed ? WIN : LOSS, readStats(owner));
        assertNull(readStats(peer));

        int ownerSeat = deletedRed ? 0 : 1;
        if (differentName) {
            ((ObjectNode) late.get("players").get(ownerSeat)).put("displayNameSnapshot", "Different");
        }
        String state = differentName ? "CONFLICTED" : "MATCHED";
        String verification = differentName ? "CONFLICTED" : "PEER_CONFIRMED";
        var first = response(game.request(peer, late), game, 201, true, state, verification);
        assertEquals(first, response(game.request(peer, late), game, 200, true, state, verification));
        var changed = late.deepCopy();
        ((ObjectNode) changed.get("players").get(ownerSeat)).put("displayNameSnapshot", "Changed again");
        game.request(peer, changed).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("submission-payload-conflict"));
        assertEquals(first, response(read(game, peer), game, 200, true, state, verification));
        assertNetworkOwners(game, state);
        assertEquals(differentName ? null : WIN, readStats(a));
        assertEquals(differentName ? null : LOSS, readStats(b));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deletedUnscoredOwnerDoesNotOccupyPeersSeat(boolean deletedRed) throws Exception {
        players(true);
        Player owner = deletedRed ? a : b;
        Player peer = deletedRed ? b : a;
        history(owner);
        Game game = new Game("NETWORK", 8, 4);
        var body = game.body(owner).put("coreVersion", "4.7.1");
        var receipt = response(game.request(owner, body), game, 201, false, "ACCEPTED", "UNVERIFIED");
        assertEquals(receipt, response(game.request(owner, body), game, 200, false, "ACCEPTED", "UNVERIFIED"));
        counts(game, 0, 1);
        markDeleted(owner);
        error(read(game, peer), 404);
        error(game.request(owner, body), 403);
        var late = game.body(peer).put("coreVersion", "4.7.1");
        response(game.request(peer, late), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        response(game.request(peer, late), game, 200, true, "PENDING_PEER", "UNVERIFIED");
        counts(game, 1, 1);
        assertTrue(jdbc.queryForObject("""
                SELECT submitted_by_account_id=? AND submitted_by_player_id=? AND installation_id=?
                       AND submitted_by_seat=? FROM unscored_game_submissions WHERE game_id=?
                """, Boolean.class, account(owner), owner.id, owner.installation, deletedRed ? "RED" : "BLUE", game.id));
        game.assertSeat("RED", deletedRed ? null : a.id, "PROFILE", 8, "WIN");
        game.assertSeat("BLUE", deletedRed ? b.id : null, "PROFILE", 4, "LOSS");
        assertNull(readStats(owner));
        checkStanding(peer, deletedRed ? LOSS : WIN);
    }

    private ResultActions mangoProfile(Player actor, String handle) throws Exception {
        return mockMvc.perform(put("/api/v1/me/profile").with(identity(actor.subject))
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.createObjectNode().put("handle", handle).put("displayName", "Mango").toString()));
    }

    private List<String> profiles(Player owner, Player creator, Player editor) {
        return jdbc.queryForList("""
                SELECT row_to_json(p)::text FROM players p WHERE player_id IN (?,?,?) ORDER BY player_id
                """, String.class, owner.id, creator.id, editor.id);
    }

    @Test
    void onlyLastHandleIsOccupiedAndDisplayNameCanBeReused() throws Exception {
        Player owner = player(false);
        Player creator = player(false);
        Player editor = player(true);
        putProfile(owner.subject, "former-mango", "Mango");
        mangoProfile(owner, "last-mango").andExpect(status().isOk());
        markDeleted(owner);
        var before = profiles(owner, creator, editor);
        for (Player actor : List.of(creator, editor)) {
            mangoProfile(actor, "last-mango").andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("handle-unavailable"));
            assertEquals(before, profiles(owner, creator, editor));
        }
        mangoProfile(creator, "former-mango").andExpect(status().isCreated())
                .andExpect(jsonPath("$.playerId").value(creator.id.toString()))
                .andExpect(jsonPath("$.displayName").value("Mango"));
    }

    @Test
    void occupiedHandleIsCaseInsensitiveBeforeAndAfterDeletion() throws Exception {
        Player owner = player(false);
        Player creator = player(false);
        Player editor = player(true);
        putProfile(owner.subject, "mango", "Mango");
        var before = profiles(owner, creator, editor);
        assertEquals(2, before.size());
        for (boolean deleted : List.of(false, true)) {
            if (deleted) markDeleted(owner);
            for (Player actor : List.of(creator, editor)) {
                mangoProfile(actor, "mango").andExpect(status().isConflict())
                        .andExpect(jsonPath("$.code").value("handle-unavailable"));
                assertEquals(before, profiles(owner, creator, editor));
                for (String spelling : List.of("Mango", "MANGO")) {
                    mangoProfile(actor, spelling).andExpect(status().isConflict())
                            .andExpect(jsonPath("$.code").value("handle-unavailable"));
                    assertEquals(before, profiles(owner, creator, editor));
                }
            }
        }
        mangoProfile(creator, "fresh-mango").andExpect(status().isCreated())
                .andExpect(jsonPath("$.displayName").value("Mango"));
    }

    // C1, C2 and C5. A is RED, B is BLUE throughout.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void networkCountsEachSeatOnce(boolean redFirst) throws Exception {
        players(true);
        Game game = new Game("NETWORK", 8, 4);
        Player first = redFirst ? a : b;
        Player second = redFirst ? b : a;
        game.send(first, 201, "PENDING_PEER", "UNVERIFIED");
        standings(redFirst ? WIN : null, redFirst ? null : LOSS);

        game.send(second, 201, "MATCHED", "PEER_CONFIRMED", first);
        standings(WIN, LOSS);
        game.send(second, 200, "MATCHED", "PEER_CONFIRMED", first);
        standings(WIN, LOSS);

        ObjectNode upgrade = game.body(first);
        upgrade.put("coreVersion", "4.7.1");
        game.submit(first, upgrade, 200, "MATCHED", "PEER_CONFIRMED", first, second);
        standings(WIN, LOSS);

        ((ObjectNode) upgrade.path("players").get(0)).put("score", 9);
        game.request(first, upgrade).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("submission-payload-conflict"));
        game.stored("MATCHED", "PEER_CONFIRMED", first, second);
        standings(WIN, LOSS);
    }

    // C3
    @Test
    void peerConflictRemovesOnlyDisputedGame() throws Exception {
        players(true);
        Game prior = new Game("LOCAL", 8, 4);
        prior.send(a, 201, "ACCEPTED", "UNVERIFIED");
        standings(WIN, null);
        Stats baseline = readStats(a);

        Game disputed = new Game("NETWORK", 8, 4);
        disputed.send(a, 201, "PENDING_PEER", "UNVERIFIED");
        standings(baseline.plus(WIN), null);
        ObjectNode contradiction = disputed.body(b);
        ((ObjectNode) contradiction.path("players").get(0)).put("score", 9);
        disputed.submit(b, contradiction, 201, "CONFLICTED", "CONFLICTED", a, b);
        assertEquals(9, jdbc.queryForObject("""
                SELECT (payload #>> '{players,0,score}')::int FROM game_submissions
                WHERE game_id = ? AND submitted_by_player_id = ?
                """, Integer.class, disputed.id, b.id));
        prior.stored("ACCEPTED", "UNVERIFIED", a);
        standings(baseline, null);
    }

    // C4
    @Test
    void pendingDrawCountsOwnScore() throws Exception {
        players(true);
        new Game("NETWORK", 6, 6).send(a, 201, "PENDING_PEER", "UNVERIFIED");
        standings(DRAW, null);
    }

    // C6
    @Test
    void profileMakesExistingSubmissionVisible() throws Exception {
        players(false);
        Game game = new Game("NETWORK", 8, 4);
        game.send(a, 201, "PENDING_PEER", "UNVERIFIED");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM players WHERE player_id = ?",
                Integer.class, a.id));
        standings(null, null);
        createProfile(a);
        game.stored("PENDING_PEER", "UNVERIFIED", a);
        standings(WIN, null);
    }

    // C7
    @Test
    void computerAndNetworkShareCasualTotals() throws Exception {
        players(true);
        new Game("COMPUTER", 8, 4).send(a, 201, "ACCEPTED", "UNVERIFIED");
        standings(WIN, null);
        Stats baseline = readStats(a);
        new Game("NETWORK", 6, 6).send(a, 201, "PENDING_PEER", "UNVERIFIED");
        standings(baseline.plus(DRAW), null);
    }

    // C8: the current client does not normally submit both LOCAL seats.
    @Test
    void secondLocalSeatConflictsEvenWithIdenticalResult() throws Exception {
        players(true);
        Game game = new Game("LOCAL", 8, 4);
        game.send(a, 201, "ACCEPTED", "UNVERIFIED");
        standings(WIN, null);
        game.send(b, 201, "CONFLICTED", "CONFLICTED", a);
        standings(null, null);
    }

    private static final String ELIGIBILITY = "X-Squares-Score-Eligibility";
    private static final Instant FINISH = Instant.parse("2026-08-03T12:02:10Z");

    private UUID account(Player p) {
        return jdbc.queryForObject("SELECT account_id FROM player_identities WHERE player_id=?", UUID.class, p.id);
    }

    private void history(Player p) {
        jdbc.update("""
                INSERT INTO account_blocks(block_id,account_id,blocked_at,unblocked_at,blocked_by,reason,
                    unblocked_by,unblock_reason,origin)
                VALUES (gen_random_uuid(),?,'2026-08-03 12:01Z','2026-08-03 12:03Z','test','test','test','test','ADMIN')
                """, account(p));
    }

    private JsonNode response(ResultActions call, Game game, int http, boolean eligible,
                              String state, String verification) throws Exception {
        game.checkResponse(call, http, state, verification);
        var result = call.andReturn().getResponse();
        assertEquals(List.of(eligible ? "ELIGIBLE" : "INELIGIBLE"), result.getHeaders(ELIGIBILITY));
        JsonNode node = mapper.readTree(result.getContentAsString());
        assertEquals(java.util.Set.of("gameId","submissionStatus","verificationStatus","ranked","receivedAt","updatedAt"),
                new HashSet<>(node.propertyNames()));
        if (!eligible) {
            assertEquals(node.get("receivedAt"), node.get("updatedAt"));
        }
        return node;
    }

    private ResultActions read(Game game, Player p) throws Exception {
        return mockMvc.perform(get(SUBMISSIONS, game.id).with(identity(p.subject)));
    }

    private void error(ResultActions call, int http) throws Exception {
        call.andExpect(status().is(http)).andExpect(header().doesNotExist(ELIGIBILITY));
    }

    private void counts(Game game, int ordinary, int unscored) {
        assertEquals(ordinary, count(game, "game_submissions"));
        assertEquals(unscored, count(game, "unscored_game_submissions"));
        assertEquals(ordinary == 0 ? 0 : 1, count(game, "games"));
        assertEquals(ordinary == 0 ? 0 : 2, count(game, "game_players"));
    }

    private int count(Game game, String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE game_id=?", Integer.class, game.id);
    }

    @Test
    void blockedFinishIsPrivateAndTerminal() throws Exception {
        players(true);
        history(a);
        Game game = new Game("NETWORK", 8, 4);
        var put = game.request(a, game.body(a));
        counts(game, 0, 1);
        JsonNode first = response(put, game, 201, false, "ACCEPTED", "UNVERIFIED");
        assertEquals(first, response(read(game, a), game, 200, false, "ACCEPTED", "UNVERIFIED"));
        error(read(game, b), 404);
        standings(null, null);
    }

    @Test
    void eligibleHeaderOnPutAndRead() throws Exception {
        players(true);
        Game game = new Game("NETWORK", 8, 4);
        response(game.request(a, game.body(a)), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        response(read(game, a), game, 200, true, "PENDING_PEER", "UNVERIFIED");
        error(read(game, b), 404);
        counts(game, 1, 0);
        standings(WIN, null);
    }

    @Test
    void distantFutureDoesNotCreateGame() throws Exception {
        players(true);
        Game game = new Game("NETWORK", 8, 4);
        error(game.request(a, game.body(a).put("finishedAt","2099-01-01T00:00:00Z")), 429);
        counts(game, 0, 0);
        standings(null, null);
    }

    private static IntStream combinations() {
        return IntStream.range(0, 16);
    }

    @ParameterizedTest
    @MethodSource("combinations")
    void networkMatrix(int flags) throws Exception {
        players(true);
        boolean eligibleA = (flags & 1) == 0;
        boolean eligibleB = (flags & 2) == 0;
        boolean reverse = (flags & 4) != 0;
        boolean conflict = (flags & 8) != 0;
        Game prior = new Game("LOCAL", 8, 4);
        prior.send(a, 201, "ACCEPTED", "UNVERIFIED");
        standings(WIN, null);
        if (!eligibleA) history(a);
        if (!eligibleB) history(b);
        Game game = new Game("NETWORK", 8, 4);
        Player first = reverse ? b : a;
        Player second = reverse ? a : b;
        boolean firstEligible = reverse ? eligibleB : eligibleA;
        boolean secondEligible = reverse ? eligibleA : eligibleB;
        ObjectNode red = game.body(a);
        ObjectNode blue = game.body(b);
        if (conflict) ((ObjectNode) blue.path("players").get(0)).put("score", 9);
        response(game.request(first, reverse ? blue : red), game, 201, firstEligible,
                firstEligible ? "PENDING_PEER" : "ACCEPTED", "UNVERIFIED");
        counts(game, firstEligible ? 1 : 0, firstEligible ? 0 : 1);
        error(read(game, second), 404);
        standings(!reverse && eligibleA ? WIN.plus(WIN) : WIN, reverse && eligibleB ? LOSS : null);
        var before = ordinaryRows(game);
        boolean pair = eligibleA && eligibleB;
        String verification = !pair ? "UNVERIFIED" : conflict ? "CONFLICTED" : "PEER_CONFIRMED";
        String state = !pair ? "PENDING_PEER" : conflict ? "CONFLICTED" : "MATCHED";
        response(game.request(second, reverse ? red : blue), game, 201, secondEligible,
                secondEligible ? state : "ACCEPTED", verification);
        if (!secondEligible) assertEquals(before, ordinaryRows(game));
        int normal = (eligibleA ? 1 : 0) + (eligibleB ? 1 : 0);
        counts(game, normal, 2 - normal);
        for (Player p : List.of(a, b)) {
            boolean eligible = p == a ? eligibleA : eligibleB;
            response(read(game, p), game, 200, eligible, eligible ? state : "ACCEPTED", verification);
            if (!eligible) {
                assertTrue(jdbc.queryForObject("""
                        SELECT network AND submitted_by_account_id=? AND installation_id=? AND submitted_by_seat=?
                        FROM unscored_game_submissions WHERE game_id=? AND submitted_by_player_id=?
                        """, Boolean.class, account(p), p.installation, p == a ? "RED" : "BLUE", game.id, p.id));
            }
        }
        if (normal > 0) {
            game.assertSeat("RED", eligibleA ? a.id : null, "PROFILE",
                    conflict && (reverse && eligibleB || !eligibleA) ? 9 : 8, "WIN");
            game.assertSeat("BLUE", eligibleB ? b.id : null, "PROFILE", 4, "LOSS");
        }
        boolean removed = pair && conflict;
        standings(eligibleA && !removed ? WIN.plus(WIN) : WIN, eligibleB && !removed ? LOSS : null);
        prior.stored("ACCEPTED", "UNVERIFIED", a);
    }

    private List<String> ordinaryRows(Game game) {
        return jdbc.queryForList("""
                SELECT row_to_json(g)::text FROM games g WHERE game_id=?
                UNION ALL SELECT row_to_json(p)::text FROM game_players p WHERE game_id=?
                UNION ALL SELECT row_to_json(s)::text FROM game_submissions s WHERE game_id=? ORDER BY 1
                """, String.class, game.id, game.id, game.id);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true,false})
    void sameSeatReceiptNeverOccupiesGame(boolean unscoredFirst) throws Exception {
        players(true);
        history(a);
        Player third = player(true);
        Player fourth = player(true);
        Game game = new Game("NETWORK", 8, 4);
        ObjectNode otherRed = (ObjectNode) mapper.readTree(networkSubmission("RED", third.id));
        ObjectNode disputed = game.body(a);
        ((ObjectNode) disputed.path("players").get(0)).put("score", 9);
        if (unscoredFirst) response(game.request(a, disputed), game, 201, false, "ACCEPTED", "UNVERIFIED");
        response(game.request(third, otherRed), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        var before = ordinaryRows(game);
        if (!unscoredFirst) response(game.request(a, disputed), game, 201, false, "ACCEPTED", "UNVERIFIED");
        ObjectNode extra = (ObjectNode) mapper.readTree(networkSubmission("RED", fourth.id));
        error(game.request(fourth, extra), 422);
        assertEquals(before, ordinaryRows(game));
        checkStanding(third, WIN);
        response(game.request(b, game.body(b)), game, 201, true, "MATCHED", "PEER_CONFIRMED");
        error(game.request(fourth, extra), 422);
        counts(game, 2, 1);
        response(read(game, a), game, 200, false, "ACCEPTED", "UNVERIFIED");
        response(read(game, third), game, 200, true, "MATCHED", "PEER_CONFIRMED");
        checkStanding(third, WIN);
        standings(null, LOSS);
    }

    @ParameterizedTest
    @CsvSource({"LOCAL,true","LOCAL,false","COMPUTER,true","COMPUTER,false"})
    void profileCannotReviveUnscoredGame(String mode, boolean eligible) throws Exception {
        players(false);
        if (!eligible) history(a);
        Game game = new Game(mode, 8, 4);
        response(game.request(a, game.body(a)), game, 201, eligible, "ACCEPTED", "UNVERIFIED");
        standings(null, null);
        createProfile(a);
        counts(game, eligible ? 1 : 0, eligible ? 0 : 1);
        if (!eligible) assertTrue(jdbc.queryForObject(
                "SELECT NOT network FROM unscored_game_submissions WHERE game_id=?", Boolean.class, game.id));
        standings(eligible ? WIN : null, null);
    }

    @ParameterizedTest
    @CsvSource({"-60000000999,true","-60000000001,true","-60000000000,false","-59999999999,false",
            "59999999001,false","59999999999,false","60000000000,true","60000000001,true"})
    void microsecondBoundaries(long nanos, boolean eligible) throws Exception {
        players(true);
        history(a);
        Instant end = Instant.parse("2026-08-03T12:02:00Z").plusNanos(nanos);
        Game game = new Game("LOCAL", 8, 4);
        ObjectNode body = game.body(a).put("startedAt", end.minusNanos(1).toString()).put("finishedAt", end.toString());
        response(game.request(a, body), game, 201, eligible, "ACCEPTED", "UNVERIFIED");
        counts(game, eligible ? 1 : 0, eligible ? 0 : 1);
        String table = eligible ? "games" : "unscored_game_submissions";
        assertEquals(end.truncatedTo(java.time.temporal.ChronoUnit.MICROS), jdbc.queryForObject(
                "SELECT finished_at FROM " + table + " WHERE game_id=?", Timestamp.class, game.id).toInstant());
        standings(eligible ? WIN : null, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true,false})
    void replayPrecedesNewTimeAndHistory(boolean eligible) throws Exception {
        players(true);
        history(a);
        Game game = new Game("NETWORK", 8, 4);
        ObjectNode body = game.body(a);
        if (eligible) body.put("finishedAt", "2026-08-03T12:04:00Z");
        String state = eligible ? "PENDING_PEER" : "ACCEPTED";
        JsonNode first = response(game.request(a, body), game, 201, eligible, state, "UNVERIFIED");
        var original = allRows(game);
        String across = eligible ? FINISH.toString() : "2026-08-03T12:04:00Z";
        error(game.request(a, body.deepCopy().put("finishedAt", across)), 409);
        jdbc.update("UPDATE account_blocks SET unblocked_at=? WHERE account_id=?",
                Timestamp.from(FINISH.plusSeconds(eligible ? 180 : -10)), account(a));
        doReturn(FINISH.minusSeconds(500)).when(decisionClock).now();
        Player replacement = new Player(a.subject, a.id, registerInstallation(a.subject));
        assertEquals(first, response(game.request(a, body), game, 200, eligible, state, "UNVERIFIED"));
        assertEquals(first, response(game.request(replacement, body.deepCopy().put("coreVersion","4.7.1")),
                game, 200, eligible, state, "UNVERIFIED"));
        ObjectNode changed = body.deepCopy();
        ((ObjectNode) changed.path("players").get(0)).put("score", 9);
        Instant originalEnd = Instant.parse(body.path("finishedAt").asText());
        for (ObjectNode variant : List.of(changed, body.deepCopy().put("finishedAt", originalEnd.plusNanos(1).toString()),
                (ObjectNode) mapper.readTree(networkSubmission("BLUE", a.id)))) {
            var rejected = game.request(a, variant);
            error(rejected, 409);
            rejected.andExpect(jsonPath("$.code").value("submission-payload-conflict"));
        }
        assertEquals(first, response(read(game, a), game, 200, eligible, state, "UNVERIFIED"));
        assertEquals(original, allRows(game));
        standings(eligible ? WIN : null, null);
    }

    private List<String> allRows(Game game) {
        var rows = new java.util.ArrayList<>(ordinaryRows(game));
        rows.addAll(jdbc.queryForList("SELECT row_to_json(u)::text FROM unscored_game_submissions u WHERE game_id=? ORDER BY submitted_by_player_id",
                String.class, game.id));
        return rows;
    }

    @ParameterizedTest
    @CsvSource({"0,0","1,1","1000001,2","300000000,300","300000001,-1"})
    void futureBoundaryAndRetry(long micros, int retry) throws Exception {
        players(true);
        Game game = new Game("NETWORK", 8, 4);
        doReturn(FINISH.minusNanos(micros * 1000)).when(decisionClock).now();
        if (micros > 0) {
            var call = game.request(a, game.body(a));
            error(call, 429);
            if (retry > 0) {
                call.andExpect(header().string("Retry-After", Integer.toString(retry)))
                        .andExpect(jsonPath("$.code").value("submission-deferred"));
            } else {
                call.andExpect(header().doesNotExist("Retry-After"))
                        .andExpect(jsonPath("$.code").value("submission-clock-skew"));
            }
            counts(game, 0, 0);
            error(read(game, a), 404);
            standings(null, null);
        }
        doReturn(FINISH).when(decisionClock).now();
        response(game.request(a, game.body(a)), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        counts(game, 1, 0);
        standings(WIN, null);
    }

    @Test
    void effectivePeriodsOffsetsAndLegacy() throws Exception {
        players(true);
        UUID id = account(a);
        history(a);
        jdbc.update("UPDATE account_blocks SET scheduled_end_at='2026-08-03 12:04Z' WHERE account_id=?", id);
        jdbc.update("""
                INSERT INTO account_blocks(block_id,account_id,blocked_at,scheduled_end_at,unblocked_at,
                    blocked_by,reason,unblocked_by,unblock_reason,origin)
                VALUES (gen_random_uuid(),?,'2026-08-03 12:03Z','2026-08-03 12:05Z','2026-08-03 12:08Z',
                    'test','test','system:expiry','expired','ADMIN')
                """, id);
        for (String end : List.of("2026-08-03T14:02:10+02:00", "2026-08-03T12:03:00Z",
                "2026-08-03T12:04:59.999999999Z")) {
            Game game = new Game("NETWORK", 8, 4);
            var body = game.body(a).put("finishedAt", end);
            response(game.request(a, body), game, 201, false, "ACCEPTED", "UNVERIFIED");
            response(game.request(a, body.put("finishedAt", Instant.parse(end).toString())),
                    game, 200, false, "ACCEPTED", "UNVERIFIED");
            counts(game, 0, 1);
        }
        standings(null, null);
        Game after = new Game("NETWORK", 8, 4);
        response(after.request(a, after.body(a).put("startedAt","2026-08-03T12:04:00Z")
                .put("finishedAt","2026-08-03T12:05:00Z")), after, 201, true, "PENDING_PEER", "UNVERIFIED");
        standings(WIN, null);

        Instant boundary = jdbc.queryForObject("SELECT started_at FROM account_block_history_start", Timestamp.class).toInstant();
        jdbc.update("""
                INSERT INTO account_blocks(block_id,account_id,blocked_at,unblocked_at,blocked_by,reason,
                    unblocked_by,unblock_reason,origin)
                SELECT gen_random_uuid(),?,started_at,clock_timestamp(),'migration:V4','test','test','test','LEGACY'
                FROM account_block_history_start
                """, account(b));
        for (Instant end : List.of(Instant.EPOCH, boundary.minusNanos(1), boundary)) {
            Game game = new Game("NETWORK", 8, 4);
            boolean eligible = end.isBefore(boundary);
            response(game.request(b, game.body(b).put("startedAt", end.minusSeconds(130).toString())
                    .put("finishedAt",end.toString())), game, 201, eligible,
                    eligible ? "PENDING_PEER" : "ACCEPTED", "UNVERIFIED");
            counts(game, eligible ? 1 : 0, eligible ? 0 : 1);
        }
        standings(WIN, LOSS.plus(LOSS));
    }

    @Test
    void invalidRequestsCannotCreateReceipts() throws Exception {
        players(true);
        history(a);
        Game game = new Game("NETWORK", 8, 4);
        error(game.request(a, game.body(b)), 422);
        ObjectNode other = game.body(a);
        ((ObjectNode) other.path("players").get(1)).put("playerId", b.id.toString());
        error(game.request(a, other), 422);
        error(game.request(a, game.body(a).put("mode","COMPUTER")), 422);
        error(game.request(new Player(a.subject, a.id, b.installation), game.body(a)), 403);
        error(mockMvc.perform(put(SUBMISSIONS, game.id).with(identity(a.subject))
                .contentType(MediaType.APPLICATION_JSON).content(game.body(a).toString())), 400);
        jdbc.update("UPDATE installations SET revoked_at=now() WHERE installation_id=?", a.installation);
        error(game.request(a, game.body(a)), 403);
        counts(game, 0, 0);
        standings(null, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"BLOCKED","DELETED","INCONSISTENT"})
    void currentAccessOverridesReceipt(String state) throws Exception {
        players(true);
        history(a);
        Game game = new Game("NETWORK", 8, 4);
        response(game.request(a, game.body(a)), game, 201, false, "ACCEPTED", "UNVERIFIED");
        var before = allRows(game);
        UUID owner = account(a);
        UUID block = UUID.randomUUID();
        if ("BLOCKED".equals(state)) {
            assertEquals("CREATED", jdbc.queryForObject("SELECT block_account(?,?,'test','test')",
                    String.class, owner, block));
        } else {
            jdbc.update("UPDATE accounts SET status=? WHERE account_id=?",
                    "DELETED".equals(state) ? "DELETED" : "BLOCKED", owner);
        }
        error(read(game, a), 403);
        error(game.request(a, game.body(a)), 403);
        assertEquals(before, allRows(game));
        if ("BLOCKED".equals(state)) {
            assertEquals("UNBLOCKED", jdbc.queryForObject("SELECT unblock_account(?,?,'test','test')",
                    String.class, owner, block));
            Instant start = jdbc.queryForObject("SELECT blocked_at FROM account_blocks WHERE block_id=?",
                    Timestamp.class, block).toInstant();
            Game next = new Game("LOCAL", 8, 4);
            response(next.request(a, next.body(a).put("finishedAt", start.toString())),
                    next, 201, false, "ACCEPTED", "UNVERIFIED");
            counts(next, 0, 1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ordinary", "receipt", "duplicate"})
    void corruptOwnerOrDoubleDecisionFailsClosed(String problem) throws Exception {
        players(true);
        Game game = new Game("NETWORK", 8, 4);
        boolean receipt = problem.equals("receipt");
        if (receipt) history(a);
        game.request(a, game.body(a)).andExpect(status().isCreated());
        if (problem.equals("duplicate")) {
            jdbc.update("""
                    INSERT INTO unscored_game_submissions SELECT game_id,submitted_by_account_id,
                    submitted_by_player_id,installation_id,'RED',true,received_at,received_at,payload_hash,payload_hash
                    FROM game_submissions WHERE game_id=?
                    """, game.id);
        } else {
            String table = receipt ? "unscored_game_submissions" : "game_submissions";
            jdbc.update("UPDATE " + table + " SET submitted_by_player_id=? WHERE game_id=?", b.id, game.id);
        }
        var original = allRows(game);
        for (Player p : problem.equals("duplicate") ? List.of(a) : List.of(a,b)) {
            error(read(game, p), 500);
            error(game.request(p, game.body(p)), 500);
        }
        assertEquals(original, allRows(game));
    }

    @Test
    void independentFingerprintVectorsAndJsonbAgreement() throws Exception {
        a = player(false);
        UUID fixed = UUID.fromString("00000000-0000-0000-0000-000000000001");
        jdbc.update("UPDATE player_identities SET player_id=? WHERE player_id=?", fixed, a.id);
        a = new Player(a.subject, fixed, a.installation);
        Game normal = new Game("NETWORK", 8, 4);
        ObjectNode original = normal.body(a);
        normal.request(a, original).andExpect(status().isCreated());
        history(a);
        Game receipt = new Game("NETWORK", 8, 4);
        receipt.request(a, original).andExpect(status().isCreated());
        // Independently calculated with Python struct.pack('>i', length) and hashlib.sha256.
        assertEquals("c9ac7b0c09e596ae586c8b4d00fcec884b166d7635818f65bfff4ea46105e371", fingerprint(receipt));
        ObjectNode precise = original.deepCopy().put("finishedAt", FINISH.plusNanos(1).toString());
        ((ObjectNode) precise.path("players").get(0)).put("displayNameSnapshot", "Žluť");
        Game second = new Game("NETWORK", 8, 4);
        second.request(a, precise).andExpect(status().isCreated());
        assertEquals("6d14a9eaa55895f658e994ab4980690d02c69df702091208621136c1cdb4946e", fingerprint(second));
        assertTrue(jdbc.queryForObject("""
                SELECT u.payload_hash=s.payload_hash FROM unscored_game_submissions u, game_submissions s
                WHERE u.game_id=? AND s.game_id=?
                """, Boolean.class, receipt.id, normal.id));
        ObjectNode reordered = original.deepCopy();
        reordered.set("rulesVersion", reordered.remove("rulesVersion"));
        ObjectNode reversed = original.deepCopy();
        reversed.putArray("players").add(original.path("players").get(1)).add(original.path("players").get(0));
        for (ObjectNode variant : List.of(original.deepCopy().put("coreVersion","4.7.0"), reordered,
                original.deepCopy().putNull("cpuDifficulty"), reversed, precise,
                original.deepCopy().put("finishedAt", FINISH.plusNanos(1).toString()))) {
            var dto = mapper.treeToValue(variant, PutGameSubmissionRequest.class);
            boolean equal = jdbc.queryForObject("""
                    SELECT (payload-'coreVersion')=(?::jsonb-'coreVersion') FROM game_submissions WHERE game_id=?
                    """, Boolean.class, mapper.writeValueAsString(dto), normal.id);
            for (Game g : List.of(normal, receipt)) {
                g.request(a, variant).andExpect(status().is(equal ? 200 : 409));
            }
        }
    }

    private String fingerprint(Game game) {
        return jdbc.queryForObject("SELECT encode(semantic_payload_hash,'hex') FROM unscored_game_submissions WHERE game_id=?",
                String.class, game.id);
    }

    private void postgres(String... command) throws Exception {
        var result = POSTGRES.execInContainer(command);
        assertEquals(0, result.getExitCode(), result.getStderr());
    }

    private String url(String database) {
        return POSTGRES.getJdbcUrl().replace("/squares", "/" + database);
    }

    private org.springframework.context.ConfigurableApplicationContext startServer(String database) {
        var app = new org.springframework.boot.builder.SpringApplicationBuilder(
                cz.humblej.squares.server.SquaresServerApplication.class, IdentityApiIntegrationTest.TestJwtConfiguration.class)
                .run("--server.port=0", "--server.address=127.0.0.1",
                        "--spring.datasource.url=" + url(database), "--spring.datasource.username=squares",
                        "--spring.datasource.password=" + POSTGRES.getPassword(),
                        "--humblej.identity.oidc.issuer=" + ISSUER, "--humblej.identity.oidc.audience=squares-api",
                        "--humblej.identity.oidc.jwk-set-uri=" + ISSUER + "/jwks",
                        "--humblej.identity.block-expiry-delay=PT1H");
        jdbc = app.getBean(JdbcTemplate.class);
        mockMvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) app).apply(springSecurity()).build();
        return app;
    }

    @Test
    void preV6AndRestoredReceiptsReplayThroughNewServer() throws Exception {
        jdbc.execute("CREATE DATABASE before_v6");
        jdbc.execute("CREATE DATABASE after_restore");
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                url("before_v6"), "squares", POSTGRES.getPassword());
        org.flywaydb.core.Flyway.configure().dataSource(source).target("5").load().migrate();
        jdbc = new JdbcTemplate(source);
        UUID owner = UUID.randomUUID();
        a = new Player("legacy-" + owner, UUID.randomUUID(), UUID.randomUUID());
        jdbc.update("INSERT INTO accounts VALUES (?,'ACTIVE',now(),now())", owner);
        jdbc.update("INSERT INTO account_identities VALUES (?,?,?,now())", ISSUER, a.subject, owner);
        jdbc.update("INSERT INTO player_identities VALUES (?,?,now(),now())", a.id, owner);
        jdbc.update("INSERT INTO installations VALUES (?,?,'WINDOWS','4.7.0','4.7.0','cs',now(),now(),null)",
                owner, a.installation);
        Game old = new Game("NETWORK", 8, 4);
        String payload = mapper.writeValueAsString(mapper.treeToValue(old.body(a),
                PutGameSubmissionRequest.class));
        jdbc.update("""
                INSERT INTO games VALUES (?,'{}',sha256('old'),'UNVERIFIED',false,
                    '2026-08-03 12:00Z','2026-08-03 12:02:10Z',now(),now())
                """, old.id);
        jdbc.update("INSERT INTO game_players VALUES (?,'RED',?,'PROFILE','Red',8,60,'WIN')", old.id, a.id);
        jdbc.update("INSERT INTO game_players VALUES (?,'BLUE',null,'PROFILE','Blue',4,70,'LOSS')", old.id);
        jdbc.update("""
                INSERT INTO game_submissions VALUES(gen_random_uuid(),?,?,?,?,?::jsonb,
                    sha256(convert_to(?,'UTF8')),'PENDING_PEER',now(),now())
                """, old.id, owner, a.id, a.installation, payload, payload);
        history(a);
        var baseline = ordinaryRows(old);
        Game game = new Game("NETWORK", 8, 4);
        JsonNode firstA;
        JsonNode firstB;
        List<String> rows;
        try (var upgraded = startServer("before_v6")) {
            createProfile(a);
            b = player(true);
            response(old.request(a, old.body(a)), old, 200, true, "PENDING_PEER", "UNVERIFIED");
            replayMatrix(old, a, old.body(a), freeze(old, a, Path.OWN), "PENDING_PEER", "UNVERIFIED");
            response(read(old, a), old, 200, true, "PENDING_PEER", "UNVERIFIED");
            assertEquals(baseline, ordinaryRows(old));
            firstA = response(game.request(a, game.body(a)), game, 201, false, "ACCEPTED", "UNVERIFIED");
            firstB = response(game.request(b, game.body(b)), game, 201, true, "PENDING_PEER", "UNVERIFIED");
            standings(WIN, LOSS);
            rows = allRows(game);
        }
        postgres("pg_dump","-U","squares","-Fc","--no-acl","-f","/tmp/receipt.dump","before_v6");
        postgres("psql","-U","squares","-d","after_restore","-v","ON_ERROR_STOP=1","-c",
                "ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC");
        postgres("pg_restore","-U","squares","--role=squares","--no-owner","--single-transaction",
                "--exit-on-error","-d","after_restore","/tmp/receipt.dump");
        try (var restored = startServer("after_restore")) {
            replayMatrix(game, a, game.body(a), freeze(game, a, Path.RECEIPT), "ACCEPTED", "UNVERIFIED");
            for (Player p : List.of(a,b)) {
                String state = p == a ? "ACCEPTED" : "PENDING_PEER";
                JsonNode original = p == a ? firstA : firstB;
                assertEquals(original, response(read(game, p), game, 200, p == b, state, "UNVERIFIED"));
                assertEquals(original, response(game.request(p, game.body(p)), game, 200, p == b, state, "UNVERIFIED"));
                ObjectNode changed = game.body(p).put("coreVersion","4.7.1");
                assertEquals(original, response(game.request(p, changed), game, 200, p == b, state, "UNVERIFIED"));
                ((ObjectNode) changed.path("players").get(0)).put("score", 9);
                error(game.request(p, changed), 409);
            }
            assertEquals(rows, allRows(game));
            assertEquals(baseline, ordinaryRows(old));
            standings(WIN, LOSS);
            var formats = new HistoricalFormats(jdbc, mapper);
            formats.verify(old.id, a.id, Path.OWN, dto(old.body(a)), true, true);
            response(old.request(a, old.body(a)), old, 200, true, "PENDING_PEER", "UNVERIFIED");
            var upgradedBody = game.body(a).put("coreVersion", "4.7.1");
            formats.verify(game.id, a.id, Path.RECEIPT, dto(upgradedBody), true, false);
            response(game.request(a, upgradedBody), game, 200, false, "ACCEPTED", "UNVERIFIED");
            formats.verify(old.id, a.id, Path.PEER, dto(old.body(b)), false, false);
            response(old.request(b, old.body(b)), old, 201, true, "CONFLICTED", "CONFLICTED");
            assertNetworkOwners(old, "CONFLICTED");
            assertEquals(rows, allRows(game));
        }
    }

    private void installation(String action, int revision, String outcome) {
        assertEquals(outcome, jdbc.queryForObject("""
                SELECT outcome FROM installation_transition(?,?,?,?,gen_random_uuid(),'test','test')
                """, String.class, account(a), a.installation, action, revision));
    }

    @Test
    void lostComputerRemainsRevokedAfterUnblock() throws Exception {
        players(true);
        Player y = new Player(a.subject, a.id, registerInstallation(a.subject));
        registration(b.subject, a.installation).andExpect(status().isCreated());
        Player bx = new Player(b.subject, b.id, a.installation);
        Game game = new Game("NETWORK", 8, 4);
        var pending = response(game.request(bx, game.body(b)), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        var rows = allRows(game);
        UUID id = account(a);
        UUID block = UUID.randomUUID();
        assertEquals("CREATED", jdbc.queryForObject("SELECT block_account(?,?,'test','test')",
                String.class, id, block));
        String sql = """
                SELECT to_jsonb(a)::text, to_jsonb(h)::text AS history
                FROM accounts a JOIN account_blocks h USING(account_id) WHERE block_id=?
                """;
        var before = jdbc.queryForMap(sql, block);
        String others = """
                SELECT * FROM installations WHERE account_id<>? OR installation_id<>?
                ORDER BY account_id, installation_id
                """;
        var other = jdbc.queryForList(others, id, a.installation);
        installation("REVOKE", 0, "APPLIED");
        installation("ALLOW", 1, "BLOCKED");
        for (String code : List.of("account-blocked", "installation-revoked")) {
            registration(a.subject, a.installation).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value(code));
            game.request(a, game.body(a)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value(code));
            assertEquals(rows, allRows(game));
            assertEquals(pending, response(read(game, bx), game, 200, true, "PENDING_PEER", "UNVERIFIED"));
            if (code.equals("account-blocked")) {
                error(read(game, a), 403);
                assertEquals(before, jdbc.queryForMap(sql, block));
                assertEquals("UNBLOCKED", jdbc.queryForObject("SELECT unblock_account(?,?,'test','test')",
                        String.class, id, block));
            } else error(read(game, a), 404);
        }
        assertEquals(other, jdbc.queryForList(others, id, a.installation));
        standings(null, LOSS);
        response(game.request(y, game.body(a)), game, 201, true, "MATCHED", "PEER_CONFIRMED");
        standings(WIN, LOSS);
        installation("ALLOW", 1, "APPLIED");
        registration(a.subject, a.installation).andExpect(status().isOk());
        response(game.request(a, game.body(a)), game, 200, true, "MATCHED", "PEER_CONFIRMED");
        standings(WIN, LOSS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"BLOCKED", "DELETED"})
    void v7AccountPolicy(String status) throws Exception {
        players(true);
        UUID id = account(a);
        installation("REVOKE", 0, "APPLIED");
        UUID block = UUID.randomUUID();
        if (status.equals("BLOCKED")) {
            assertEquals("CREATED", jdbc.queryForObject("SELECT block_account(?,?,'test','test')",
                    String.class, id, block));
        } else {
            jdbc.update("UPDATE accounts SET status='DELETED' WHERE account_id=?", id);
        }
        installation("ALLOW", 1, status);
        installation("REVOKE", 1, status.equals("BLOCKED") ? "UNCHANGED" : status);
        Game game = new Game("LOCAL", 8, 4);
        game.request(a, game.body(a)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(status.equals("BLOCKED") ? "account-blocked" : "account-deleted"));
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM installation_events e JOIN installations i USING(account_id,installation_id)
                JOIN accounts USING(account_id) WHERE account_id=? AND status=? AND revoked_at=e.occurred_at
                """, Integer.class, id, status));
        if (status.equals("BLOCKED")) {
            assertEquals("UNBLOCKED", jdbc.queryForObject("SELECT unblock_account(?,?,'test','test')",
                    String.class, id, block));
            game.request(a, game.body(a)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("installation-revoked"));
        }
        counts(game, 0, 0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void v7ReleasedGameUsesHistoricalAccountBlock(boolean blocked) throws Exception {
        players(true);
        installation("REVOKE", 0, "APPLIED");
        Instant finish = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class).toInstant();
        Game game = new Game("LOCAL", 8, 4);
        var body = game.body(a).put("startedAt", finish.minusSeconds(130).toString())
                .put("finishedAt", finish.toString());
        error(game.request(a, body), 403);
        if (blocked) {
            jdbc.update("""
                    INSERT INTO account_blocks(block_id,account_id,blocked_at,unblocked_at,reason,blocked_by,
                                               unblocked_by,unblock_reason,origin)
                    VALUES (gen_random_uuid(),?,?,clock_timestamp(),'test','test','test','test','ADMIN')
                    """, account(a), java.sql.Timestamp.from(finish.minusSeconds(1)));
        }
        installation("ALLOW", 1, "APPLIED");
        var ack = response(game.request(a, body), game, 201, !blocked, "ACCEPTED", "UNVERIFIED");
        assertEquals(ack, response(game.request(a, body), game, 200, !blocked, "ACCEPTED", "UNVERIFIED"));
        counts(game, blocked ? 0 : 1, blocked ? 1 : 0);
        standings(blocked ? null : WIN, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void revokedReplayPreservesReceiptAndOriginalInstallation(boolean unscored) throws Exception {
        players(true);
        if (unscored) history(a);
        Game game = new Game("LOCAL", 8, 4);
        var original = response(game.request(a, game.body(a)), game, 201, !unscored, "ACCEPTED", "UNVERIFIED");
        var before = allRows(game);
        installation("REVOKE", 0, "APPLIED");
        var changed = game.body(a);
        ((ObjectNode) changed.path("players").get(0)).put("displayNameSnapshot", "Changed");
        for (var body : List.of(game.body(a), changed)) {
            var denied = game.request(a, body);
            error(denied, 403);
            denied.andExpect(jsonPath("$.code").value("installation-revoked"));
        }
        assertEquals(original, response(read(game, a), game, 200, !unscored, "ACCEPTED", "UNVERIFIED"));
        Player other = new Player(a.subject, a.id, registerInstallation(a.subject));
        assertEquals(original, response(game.request(other, game.body(a)), game, 200, !unscored,
                "ACCEPTED", "UNVERIFIED"));
        error(game.request(other, changed), 409);
        assertEquals(before, allRows(game));
        assertEquals(1L, revision(game));
        standings(unscored ? null : WIN, null);
    }

    @Test
    void revokedPeerCannotMatchOrConflictWithWaitingOpponent() throws Exception {
        players(true);
        Game game = new Game("NETWORK", 8, 4);
        var pending = response(game.request(b, game.body(b)), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        var before = allRows(game);
        installation("REVOKE", 0, "APPLIED");
        for (var body : List.of(game.body(a), new Game("NETWORK", 7, 5).body(a))) {
            var denied = game.request(a, body);
            error(denied, 403);
            denied.andExpect(jsonPath("$.code").value("installation-revoked"));
            assertEquals(before, allRows(game));
            assertEquals(pending, response(read(game, b), game, 200, true, "PENDING_PEER", "UNVERIFIED"));
            error(read(game, a), 404);
            counts(game, 1, 0);
            standings(null, LOSS);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sameDeviceAfterTestReleaseRespectsOnlyAccountHistory(boolean blockedAtFinish) throws Exception {
        players(true);
        if (blockedAtFinish) history(a);
        Game game = new Game("LOCAL", 8, 4);
        assertEquals(1, jdbc.update("""
                UPDATE installations SET created_at='2026-08-01 00:00Z', last_seen_at='2026-08-02 00:00Z',
                    revoked_at='2026-08-03 11:59Z' WHERE account_id=? AND installation_id=?
                """, account(a), a.installation));
        var denied = game.request(a, game.body(a));
        error(denied, 403);
        denied.andExpect(jsonPath("$.code").value("installation-revoked"));
        counts(game, 0, 0);
        // Fixture only. Neither server PUT is allowed to perform this transition.
        assertEquals(1, jdbc.update("""
                UPDATE installations SET revoked_at=NULL WHERE account_id=? AND installation_id=?
                AND revoked_at IS NOT NULL
                """, account(a), a.installation));
        var accepted = response(game.request(a, game.body(a)), game, 201, !blockedAtFinish, "ACCEPTED", "UNVERIFIED");
        assertEquals(accepted, response(game.request(a, game.body(a)), game, 200, !blockedAtFinish,
                "ACCEPTED", "UNVERIFIED"));
        counts(game, blockedAtFinish ? 0 : 1, blockedAtFinish ? 1 : 0);
        standings(blockedAtFinish ? null : WIN, null);
    }

    @Test
    void revokedDeviceCannotReplayButGetNeedsNoInstallation() throws Exception {
        players(true);
        history(a);
        Game game = new Game("NETWORK", 8, 4);
        var original = response(game.request(a, game.body(a)), game, 201, false, "ACCEPTED", "UNVERIFIED");
        var before = allRows(game);
        jdbc.update("UPDATE installations SET revoked_at=now() WHERE installation_id=?", a.installation);
        var call = game.request(a, game.body(a));
        error(call, 403);
        call.andExpect(jsonPath("$.code").value("installation-revoked"));
        assertEquals(original, response(read(game, a), game, 200, false, "ACCEPTED", "UNVERIFIED"));
        assertEquals(before, allRows(game));
    }

    @Test
    void futureErrorsAreLocalizedAndPrivate() throws Exception {
        players(true);
        Game game = new Game("NETWORK", 8, 4);
        history(a);
        doReturn(FINISH.minusSeconds(1)).when(decisionClock).now();
        for (String lang : List.of("en", "cs-CZ")) {
            var call = mockMvc.perform(put(SUBMISSIONS, game.id).with(identity(a.subject))
                    .header("X-Squares-Installation-Id", a.installation).header("Accept-Language", lang)
                    .contentType(MediaType.APPLICATION_JSON).content(game.body(a).toString()));
            error(call, 429);
            call.andExpect(jsonPath("$.title").value(lang.equals("en")
                    ? "Game end time is in the future" : "Čas dokončení hry je v budoucnosti"))
                    .andExpect(header().string("Retry-After","1"));
            counts(game, 0, 0);
        }
        doReturn(FINISH).when(decisionClock).now();
        response(game.request(a, game.body(a)), game, 201, false, "ACCEPTED", "UNVERIFIED");
        counts(game, 0, 1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true,false})
    void statementFailureLeavesNoPartialRows(boolean unscored) throws Exception {
        players(true);
        if (unscored) history(a);
        Game game = new Game("NETWORK", 8, 4);
        String table = unscored ? "unscored_game_submissions" : "game_players";
        jdbc.execute("ALTER TABLE " + table + " ADD CONSTRAINT fail_one_game CHECK (game_id <> '"
                + game.id + "'" + (unscored ? "" : " OR seat <> 'BLUE'") + ")");
        try {
            var failure = org.junit.jupiter.api.Assertions.assertThrows(jakarta.servlet.ServletException.class,
                    () -> game.request(a, game.body(a)));
            var cause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(failure);
            assertEquals("23514", ((java.sql.SQLException) cause).getSQLState());
            counts(game, 0, 0);
            standings(null, null);
        } finally {
            jdbc.execute("ALTER TABLE " + table + " DROP CONSTRAINT fail_one_game");
        }
        response(game.request(a, game.body(a)), game, 201, !unscored,
                unscored ? "ACCEPTED" : "PENDING_PEER", "UNVERIFIED");
        counts(game, unscored ? 0 : 1, unscored ? 1 : 0);
        standings(unscored ? null : WIN, null);
    }

    private ObjectNode nonProfileOpponent(Game game, Player owner, String type) {
        ObjectNode body = game.body(owner);
        ((ObjectNode) body.path("players").get(owner == a ? 1 : 0)).put("playerType", type);
        if ("CPU".equals(type)) {
            body.put("mode", "COMPUTER").put("cpuDifficulty", "MEDIUM");
        }
        return body;
    }

    private List<String> canonicalSnapshot(Game game) {
        return jdbc.queryForList("""
                SELECT canonical_payload::text || encode(canonical_payload_hash,'hex') FROM games WHERE game_id=?
                UNION ALL SELECT (to_jsonb(p)-'player_id')::text FROM game_players p WHERE game_id=? ORDER BY 1
                """, String.class, game.id, game.id);
    }

    private void assertOriginalSubmission(Game game, Player owner, ObjectNode body) {
        String json = mapper.writeValueAsString(mapper.treeToValue(body, PutGameSubmissionRequest.class));
        assertTrue(jdbc.queryForObject("""
                SELECT submitted_by_account_id=? AND installation_id=? AND payload=?::jsonb
                    AND payload_hash=sha256(convert_to(?, 'UTF8')) AND status='CONFLICTED'
                FROM game_submissions WHERE game_id=? AND submitted_by_player_id=?
                """, Boolean.class, account(owner), owner.installation, json, json, game.id, owner.id));
    }

    @ParameterizedTest
    @CsvSource({"GUEST,true,true", "GUEST,true,false", "GUEST,false,true", "GUEST,false,false",
            "CPU,true,true", "CPU,true,false"})
    void conflictingSeatTypesPreserveFirstSnapshot(String type, boolean guestBlue, boolean specialFirst) throws Exception {
        players(true);
        Game prior = new Game("LOCAL", 8, 4);
        prior.send(a, 201, "ACCEPTED", "UNVERIFIED");
        standings(WIN, null);
        var independent = allRows(prior);

        Game game = new Game("NETWORK", 8, 4);
        Player reporter = guestBlue ? a : b;
        Player opponent = guestBlue ? b : a;
        Player first = specialFirst ? reporter : opponent;
        Player second = specialFirst ? opponent : reporter;
        ObjectNode special = nonProfileOpponent(game, reporter, type);
        ObjectNode profiles = game.body(opponent);
        ObjectNode firstBody = specialFirst ? special : profiles;
        ObjectNode secondBody = specialFirst ? profiles : special;
        String initial = specialFirst && "CPU".equals(type) ? "ACCEPTED" : "PENDING_PEER";
        response(game.request(first, firstBody), game, 201, true, initial, "UNVERIFIED");
        counts(game, 1, 0);
        standings(first == a ? WIN.plus(WIN) : WIN, first == b ? LOSS : null);
        var snapshot = canonicalSnapshot(game);

        response(game.request(second, secondBody), game, 201, true, "CONFLICTED", "CONFLICTED");
        counts(game, 2, 0);
        assertEquals(snapshot, canonicalSnapshot(game));
        boolean redSpecial = specialFirst && !guestBlue;
        boolean blueSpecial = specialFirst && guestBlue;
        game.assertSeat("RED", redSpecial ? null : a.id, redSpecial ? type : "PROFILE", 8, "WIN");
        game.assertSeat("BLUE", blueSpecial ? null : b.id, blueSpecial ? type : "PROFILE", 4, "LOSS");
        assertOriginalSubmission(game, first, firstBody);
        assertOriginalSubmission(game, second, secondBody);
        standings(WIN, null);
        var disputed = allRows(game);
        for (Player p : List.of(first, second)) {
            ObjectNode own = p == first ? firstBody : secondBody;
            JsonNode stored = response(read(game, p), game, 200, true, "CONFLICTED", "CONFLICTED");
            assertEquals(stored, response(game.request(p, own), game, 200, true, "CONFLICTED", "CONFLICTED"));
            ObjectNode changed = own.deepCopy();
            ((ObjectNode) changed.path("players").get(0)).put("score", 9);
            var rejected = game.request(p, changed);
            error(rejected, 409);
            rejected.andExpect(jsonPath("$.code").value("submission-payload-conflict"));
        }
        assertEquals(disputed, allRows(game));
        assertEquals(independent, allRows(prior));
        standings(WIN, null);
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void guestMismatchCannotDisplaceEligiblePeer(boolean eligibleRed, boolean redFirst) throws Exception {
        players(true);
        history(eligibleRed ? b : a);
        Game game = new Game("NETWORK", 8, 4);
        ObjectNode red = nonProfileOpponent(game, a, "GUEST");
        ObjectNode blue = game.body(b);
        boolean scored = false;
        for (Player p : redFirst ? List.of(a, b) : List.of(b, a)) {
            boolean eligible = (p == a) == eligibleRed;
            var before = ordinaryRows(game);
            response(game.request(p, p == a ? red : blue), game, 201, eligible,
                    eligible ? "PENDING_PEER" : "ACCEPTED", "UNVERIFIED");
            if (!eligible) assertEquals(before, ordinaryRows(game));
            scored |= eligible;
            standings(scored && eligibleRed ? WIN : null, scored && !eligibleRed ? LOSS : null);
        }
        counts(game, 1, 1);
        game.assertSeat("RED", eligibleRed ? a.id : null, "PROFILE", 8, "WIN");
        game.assertSeat("BLUE", eligibleRed ? null : b.id, eligibleRed ? "GUEST" : "PROFILE", 4, "LOSS");
        response(read(game, eligibleRed ? a : b), game, 200, true, "PENDING_PEER", "UNVERIFIED");
        response(read(game, eligibleRed ? b : a), game, 200, false, "ACCEPTED", "UNVERIFIED");
    }

    private ObjectNode seeded(Game game, Player who) {
        var body = game.body(who);
        seat(body, 0).put("displayNameSnapshot", "ŽábaRudá");
        seat(body, 1).put("displayNameSnapshot", "ČápModrý");
        return body;
    }

    private ObjectNode seat(ObjectNode body, int index) {
        return (ObjectNode) body.get("players").get(index);
    }

    private ObjectNode reverse(ObjectNode body) {
        var reversed = body.deepCopy();
        reversed.putArray("players").add(seat(body, 1)).add(seat(body, 0));
        return reversed;
    }

    private PutGameSubmissionRequest dto(ObjectNode body) {
        return mapper.treeToValue(body, PutGameSubmissionRequest.class);
    }

    private Evidence freeze(Game game, Player owner, Path path) {
        String sql = switch (path) {
            case OWN -> "SELECT payload_hash,payload::text FROM game_submissions WHERE game_id=? AND submitted_by_player_id=?";
            case PEER -> "SELECT canonical_payload_hash,canonical_payload::text FROM games WHERE game_id=?";
            case RECEIPT -> "SELECT semantic_payload_hash,NULL::text FROM unscored_game_submissions WHERE game_id=? AND submitted_by_player_id=?";
        };
        Evidence evidence = jdbc.queryForObject(sql, (rs, row) -> new HistoryComparison(mapper)
                        .prepare(game.id, path, rs.getBytes(1), rs.getString(2)),
                path == Path.PEER ? new Object[]{game.id} : new Object[]{game.id, owner.id});
        assertTrue(evidence.exact().matches("[a-f0-9]{64}"));
        if (path == Path.RECEIPT) assertNull(evidence.fallback());
        else assertTrue(evidence.fallback().matches("[a-f0-9]{64}"));
        String serialized = mapper.writeValueAsString(evidence);
        for (String name : List.of("ŽábaRudá", "ČápModrý", "ŽÁBARUDÁ", "CapModry")) {
            assertTrue(!serialized.contains(name));
        }
        return mapper.readValue(serialized, Evidence.class);
    }

    private void replayMatrix(Game game, Player who, ObjectNode body, Evidence frozen,
                              String state, String verification) throws Exception {
        var rows = allRows(game);
        var renamed = body.deepCopy();
        seat(renamed, 0).put("displayNameSnapshot", "Jiné");
        var score = body.deepCopy();
        for (JsonNode p : score.get("players")) {
            ((ObjectNode) p).put("score", "RED".equals(p.get("seat").asText()) ? 9 : 3);
        }
        var formatted = body.deepCopy();
        formatted.put("mode", formatted.remove("mode").asText());
        var variants = List.of(body, body.deepCopy().put("coreVersion", "4.7.1+build"), formatted,
                renamed, score, reverse(body));
        for (int i = 0; i < variants.size(); i++) {
            var next = variants.get(i);
            boolean equal = new HistoryComparison(mapper).same(frozen, dto(next));
            var call = mockMvc.perform(put(SUBMISSIONS, game.id).with(identity(who.subject))
                    .header("X-Squares-Installation-Id", who.installation)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(i == 2 ? next.toPrettyString() : next.toString()));
            if (i < 3) response(call, game, 200, frozen.path() != Path.RECEIPT, state, verification);
            else call.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("submission-payload-conflict"));
            assertEquals(call.andReturn().getResponse().getStatus() == 200, equal, "variant " + i);
            assertEquals(rows, allRows(game));
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false", "false,false", "true,true", "false,true"})
    void historyLatePeer(boolean red, boolean mismatch) throws Exception {
        players(true);
        var first = red ? a : b;
        var peer = red ? b : a;
        var game = new Game("NETWORK", 8, 4);
        var original = seeded(game, first);
        response(game.request(first, original), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        var frozen = freeze(game, first, Path.PEER);
        var model = new HistoryComparison(mapper);
        var blind = model.ignoringNames(game.id, dto(original));
        markDeleted(first);
        alias(first);
        error(read(game, first), 403);
        error(game.request(first, original), 403);
        error(read(game, peer), 404);
        var late = seeded(game, peer).put("coreVersion", "4.7.1");
        if (mismatch) seat(late, red ? 0 : 1).put("displayNameSnapshot", red ? "ŽÁBARUDÁ" : "CapModry");
        late = reverse(late);
        boolean equal = model.same(frozen, dto(late));
        String state = mismatch ? "CONFLICTED" : "MATCHED";
        String check = mismatch ? "CONFLICTED" : "PEER_CONFIRMED";
        var actual = response(game.request(peer, late), game, 201, true, state, check);
        assertEquals("MATCHED".equals(actual.get("submissionStatus").asText()), equal);
        assertEquals(blind.fallback(), model.ignoringNames(game.id, dto(late)).fallback());
        if (mismatch) assertTrue(!equal);
        assertNetworkOwners(game, state);
        replayMatrix(game, peer, late, freeze(game, peer, Path.OWN), state, check);
        assertEquals(actual, response(read(game, peer), game, 200, true, state, check));
        error(read(game, player(true)), 404);
        assertEquals(mismatch ? null : WIN, readStats(a));
        assertEquals(mismatch ? null : LOSS, readStats(b));
    }

    @Test
    void historyPriorConflict() throws Exception {
        players(true);
        var other = new Game("NETWORK", 8, 4);
        other.send(a, 201, "PENDING_PEER", "UNVERIFIED");
        other.send(b, 201, "MATCHED", "PEER_CONFIRMED", a);
        var baseline = allRows(other);
        var game = new Game("NETWORK", 8, 4);
        var one = seeded(game, a);
        var two = seeded(game, b);
        seat(two, 0).put("displayNameSnapshot", "ŽÁBARUDÁ");
        response(game.request(a, one), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        response(game.request(b, two), game, 201, true, "CONFLICTED", "CONFLICTED");
        assertNetworkOwners(game, "CONFLICTED");
        var ownA = freeze(game, a, Path.OWN);
        var ownB = freeze(game, b, Path.OWN);
        replayMatrix(game, a, one, ownA, "CONFLICTED", "CONFLICTED");
        markDeleted(a);
        alias(a);
        replayMatrix(game, b, two, ownB, "CONFLICTED", "CONFLICTED");
        assertEquals(baseline, allRows(other));
        assertEquals(WIN, readStats(a));
        assertEquals(LOSS, readStats(b));
    }

    @Test
    void historyPrivateReceipt() throws Exception {
        players(true);
        history(a);
        var game = new Game("NETWORK", 8, 4);
        var original = seeded(game, a);
        var receipt = response(game.request(a, original), game, 201, false, "ACCEPTED", "UNVERIFIED");
        counts(game, 0, 1);
        error(read(game, b), 404);
        var frozen = freeze(game, a, Path.RECEIPT);
        var late = seeded(game, b);
        response(game.request(b, late), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        replayMatrix(game, a, original, frozen, "ACCEPTED", "UNVERIFIED");
        assertEquals(receipt, response(read(game, a), game, 200, false, "ACCEPTED", "UNVERIFIED"));
        markDeleted(a);
        alias(a);
        error(game.request(a, original), 403);
        error(read(game, a), 403);
        replayMatrix(game, b, late, freeze(game, b, Path.OWN), "PENDING_PEER", "UNVERIFIED");
        counts(game, 1, 1);
        game.assertSeat("RED", null, "PROFILE", 8, "WIN");
        assertNull(readStats(a));
        assertEquals(LOSS, readStats(b));
    }

    @Test
    void historyValidationBeforeEquality() throws Exception {
        players(true);
        var game = new Game("NETWORK", 8, 4);
        var body = seeded(game, a);
        response(game.request(a, body), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        var rows = allRows(game);
        error(game.request(a, body.deepCopy().put("submittedBySeat", "BLUE")), 422);
        error(game.request(b, body), 422);
        var extra = seeded(game, b);
        seat(extra, 0).put("playerId", a.id.toString());
        error(game.request(b, extra), 422);
        var sameSeat = body.deepCopy();
        seat(sameSeat, 0).put("playerId", b.id.toString());
        error(game.request(b, sameSeat), 422);
        var moved = seeded(game, b);
        seat(moved, 1).put("playerId", a.id.toString());
        var frozen = freeze(game, a, Path.OWN);
        error(game.request(a, moved), 409);
        assertTrue(!new HistoryComparison(mapper).same(frozen, dto(moved)));
        assertEquals(rows, allRows(game));
    }

    private void awaitQueue(int blocker, int size) throws Exception {
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        do {
            if (jdbc.queryForObject("""
                    SELECT count(*) FROM pg_locks w JOIN pg_locks h
                    USING (locktype,database,classid,objid,objsubid)
                    WHERE h.pid=? AND h.granted AND NOT w.granted AND h.locktype='advisory'
                    """, Integer.class, blocker) == size) return;
            Thread.sleep(25);
        } while (System.nanoTime() < end);
        throw new AssertionError("Expected queued game locks: " + size);
    }

    @Test
    void historyOrderedTransactions() throws Exception {
        players(true);
        var game = new Game("NETWORK", 8, 4);
        var first = seeded(game, a);
        var second = seeded(game, b);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
             var gate = jdbc.getDataSource().getConnection()) {
            gate.setAutoCommit(false);
            try (var stmt = gate.prepareStatement("SELECT pg_backend_pid(),pg_advisory_xact_lock(?)")) {
                stmt.setLong(1, game.id.getMostSignificantBits() ^ game.id.getLeastSignificantBits());
                try (var result = stmt.executeQuery()) {
                    assertTrue(result.next());
                    int pid = result.getInt(1);
                    var one = pool.submit(() -> game.request(a, first));
                    awaitQueue(pid, 1);
                    var two = pool.submit(() -> game.request(b, second));
                    awaitQueue(pid, 2);
                    gate.commit();
                    response(one.get(15, java.util.concurrent.TimeUnit.SECONDS), game, 201, true,
                            "PENDING_PEER", "UNVERIFIED");
                    response(two.get(15, java.util.concurrent.TimeUnit.SECONDS), game, 201, true,
                            "MATCHED", "PEER_CONFIRMED");
                }
            } finally {
                gate.rollback();
            }
        }
        assertNetworkOwners(game, "MATCHED");
        assertEquals(WIN, readStats(a));
        assertEquals(LOSS, readStats(b));
    }

    @Test
    void formatsSql() throws Exception {
        players(true);
        System.out.println("COLLATION " + jdbc.queryForMap(
                "SELECT version(),datcollate,datctype,datlocprovider FROM pg_database WHERE datname=current_database()"));
        for (boolean peer : List.of(false, true)) {
            var game = new Game("NETWORK", 8, 4);
            var original = seeded(game, a);
            response(game.request(a, original), game, 201, true, "PENDING_PEER", "UNVERIFIED");
            var tx = new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
            tx.executeWithoutResult(status -> {
                status.setRollbackOnly();
                new HistoricalFormats(jdbc, mapper).measure(game.id, a.id, dto(original), peer);
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"NETWORK", "LOCAL", "COMPUTER"})
    void formatsModes(String mode) throws Exception {
        players(true);
        var game = new Game(mode, 8, 4);
        var body = seeded(game, a);
        String state = mode.equals("NETWORK") ? "PENDING_PEER" : "ACCEPTED";
        response(game.request(a, body), game, 201, true, state, "UNVERIFIED");
        var rows = allRows(game);
        var formats = new HistoricalFormats(jdbc, mapper);
        for (var candidate : List.of(body, body.deepCopy().put("startedAt", "2026-08-03T14:00:00+02:00"),
                body.deepCopy().put("coreVersion", "4.7.1"), reverse(body))) {
            boolean different = candidate.get("players").get(0).get("seat").asText().equals("BLUE");
            formats.verify(game.id, a.id, Path.OWN, dto(candidate),
                    !different && candidate.get("coreVersion").asText().equals("4.5.0"), !different);
            if (different) error(game.request(a, candidate), 409);
            else response(game.request(a, candidate), game, 200, true, state, "UNVERIFIED");
        }
        formats.unavailable(game.id, a.id, dto(body));
        error(game.request(a, body.deepCopy().put("submittedBySeat", "BLUE")), 422);
        error(game.request(b, body), 422);
        assertEquals(rows, allRows(game));
        assertEquals(WIN, readStats(a));
        assertNull(readStats(b));
    }

    @ParameterizedTest
    @CsvSource({"true,true", "false,true", "true,false", "false,false"})
    void formatsPeer(boolean red, boolean mismatch) throws Exception {
        players(true);
        var first = red ? a : b;
        var second = red ? b : a;
        var game = new Game("NETWORK", 8, 4);
        var body = seeded(game, first);
        response(game.request(first, body), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        var late = reverse(seeded(game, second));
        if (mismatch) {
            seat(late, red ? 1 : 0).put("displayNameSnapshot", "Změna");
            var old = new HistoryComparison(mapper);
            assertEquals(old.ignoringNames(game.id, dto(body)), old.ignoringNames(game.id, dto(late)));
        } else {
            late.put("coreVersion", "4.7.1");
        }
        var formats = new HistoricalFormats(jdbc, mapper);
        String state = mismatch ? "CONFLICTED" : "MATCHED";
        String verification = mismatch ? "CONFLICTED" : "PEER_CONFIRMED";
        formats.verify(game.id, first.id, Path.PEER, dto(late), false, !mismatch);
        response(game.request(second, late), game, 201, true, state, verification);
        formats.verify(game.id, second.id, Path.OWN, dto(late), true, true);
        response(game.request(second, late), game, 200, true, state, verification);
        assertNetworkOwners(game, state);
        assertEquals(mismatch ? null : WIN, readStats(a));
        assertEquals(mismatch ? null : LOSS, readStats(b));
    }

    @Test
    void formatsLegacyOpponentId() throws Exception {
        players(true);
        var game = new Game("NETWORK", 8, 4);
        var current = seeded(game, a);
        response(game.request(a, current), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        var historical = current.deepCopy();
        seat(historical, 1).put("playerId", b.id.toString());
        // Simulate only the archived V2 payload. Do not infer identity or scores from the second ID.
        String raw = mapper.writeValueAsString(dto(historical));
        assertEquals(1, jdbc.update("""
                UPDATE game_submissions SET payload=?::jsonb,payload_hash=sha256(convert_to(?,'UTF8'))
                WHERE game_id=? AND submitted_by_player_id=?
                """, raw, raw, game.id, a.id));
        var rows = allRows(game);
        var formats = new HistoricalFormats(jdbc, mapper);
        formats.verify(game.id, a.id, Path.OWN, dto(current), false, false);
        error(game.request(a, current), 409);
        error(game.request(a, historical), 422);
        assertEquals(rows, allRows(game));
        var late = seeded(game, b);
        formats.verify(game.id, a.id, Path.PEER, dto(late), true, true);
        response(game.request(b, late), game, 201, true, "MATCHED", "PEER_CONFIRMED");
        assertNetworkOwners(game, "MATCHED");
    }

    private ConversionLab lab() {
        var lab = new ConversionLab(jdbc, mapper);
        lab.install();
        return lab;
    }

    private Game pending(Player owner) throws Exception {
        var game = new Game("NETWORK", 8, 4);
        response(game.request(owner, seeded(game, owner)), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        return game;
    }

    private int parts(Game game) {
        return jdbc.queryForObject("SELECT count(*) FROM lab.parts WHERE game=?", Integer.class, game.id);
    }

    @Test
    void conversionBatchAndSharedFailure() throws Exception {
        players(true);
        var lab = lab();
        var x = pending(a);
        var y = pending(a);
        var z = pending(a);
        var original = jdbc.queryForMap("SELECT canonical_payload::text AS body,canonical_payload_hash AS h FROM games WHERE game_id=?", y.id);
        jdbc.update("UPDATE games SET canonical_payload='{}',canonical_payload_hash=sha256('old') WHERE game_id=?", y.id);
        response(y.request(a, seeded(y, a)), y, 200, true, "PENDING_PEER", "UNVERIFIED");
        markDeleted(a);
        alias(a);
        var before = allRows(y);
        UUID op = UUID.randomUUID();
        assertEquals("READY", lab.run(UUID.randomUUID(), x.id, 1));
        assertEquals("PEER", lab.run(op, y.id, 1));
        assertEquals("READY", lab.run(UUID.randomUUID(), z.id, 2));
        var batch = List.of(x.id, y.id, z.id);
        assertTrue(lab.checkpoint(batch).isEmpty());
        assertEquals(0, parts(y));
        assertEquals(before, allRows(y));
        error(y.request(a, seeded(y, a)), 403);
        var independent = lab.checkpoint(List.of(x.id, z.id));
        assertEquals(2, independent.size());
        jdbc.update("UPDATE games SET canonical_payload=?::jsonb,canonical_payload_hash=? WHERE game_id=?",
                original.get("body"), original.get("h"), y.id);
        assertEquals("READY", lab.run(op, y.id, 1));
        assertEquals(independent, lab.checkpoint(List.of(x.id, z.id)));
        assertEquals(3, lab.checkpoint(batch).size());
        assertEquals(6, parts(x) + parts(y) + parts(z));
        error(read(y, a), 403);
        var partial = new ConversionLab(jdbc, mapper, java.util.Set.of(2), java.util.Set.of(1));
        for (var game : List.of(x, y)) {
            assertEquals("KEY", partial.run(UUID.randomUUID(), game.id, 1));
            assertTrue(!partial.ready(game.id));
        }
        assertEquals("READY", partial.run(UUID.randomUUID(), z.id, 2));
        assertTrue(partial.ready(z.id));
        assertEquals(WIN.plus(WIN).plus(WIN), readStats(a));
        assertNull(readStats(b));
    }

    @Test
    void conversionSourceProofAndReplay() throws Exception {
        players(true);
        var game = pending(a);
        var lab = lab();
        UUID op = UUID.randomUUID();
        lab.run(op, game.id, 1); // caller loses the response
        var restart = new ConversionLab(jdbc, mapper);
        var checkpoint = restart.checkpoint(List.of(game.id));
        assertEquals(1, checkpoint.size());
        assertEquals("REPLAY", restart.run(op, game.id, 1));
        assertEquals(checkpoint, restart.checkpoint(List.of(game.id)));
        assertEquals("WRONG_TARGET", restart.run(op, UUID.randomUUID(), 1));
        jdbc.update("UPDATE game_submissions SET payload_hash=sha256('wrong') WHERE game_id=?", game.id);
        assertTrue(!restart.ready(game.id));
        assertEquals("STALE", restart.run(op, game.id, 1));
        assertEquals("HASH", restart.run(UUID.randomUUID(), game.id, 1));
        var body = seeded(game, a);
        String pretty = mapper.valueToTree(dto(body)).toPrettyString();
        jdbc.update("UPDATE game_submissions SET payload_hash=sha256(convert_to(?,'UTF8')) WHERE game_id=?", pretty, game.id);
        response(game.request(a, body), game, 200, true, "PENDING_PEER", "UNVERIFIED");
        assertEquals("READY", restart.run(UUID.randomUUID(), game.id, 1));
        assertEquals(2, parts(game));
        jdbc.update("UPDATE lab.parts SET packet='{}' WHERE game=? AND slot LIKE 'PEER:%'", game.id);
        assertEquals("INTEGRITY", restart.run(UUID.randomUUID(), game.id, 1));
        assertTrue(!restart.ready(game.id));
        assertEquals(WIN, readStats(a));
        assertNull(readStats(b));
    }

    @Test
    void conversionReceipt() throws Exception {
        players(true);
        history(a);
        var lab = lab();
        var game = new Game("NETWORK", 8, 4);
        var original = seeded(game, a);
        response(game.request(a, original), game, 201, false, "ACCEPTED", "UNVERIFIED");
        assertEquals("RECEIPT", lab.run(UUID.randomUUID(), game.id, 1));
        assertEquals(1L, revision(game));
        lab.witness(game.id, a.id, dto(original));
        assertEquals("READY", lab.run(UUID.randomUUID(), game.id, 1));
        assertEquals(1, parts(game));
        counts(game, 0, 1);
        response(game.request(a, original), game, 200, false, "ACCEPTED", "UNVERIFIED");
        assertEquals(1L, revision(game));
        assertTrue(lab.revisionMatches(game.id));
        response(game.request(b, seeded(game, b)), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        assertEquals(2L, revision(game));
        assertTrue(!lab.revisionMatches(game.id));
        assertTrue(!lab.ready(game.id));
        assertEquals("READY", lab.run(UUID.randomUUID(), game.id, 1));
        counts(game, 1, 1);
        assertEquals(3, parts(game));
        game.assertSeat("RED", null, "PROFILE", 8, "WIN");
        assertNull(readStats(a));
        assertEquals(LOSS, readStats(b));
    }

    private int pid() {
        return jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
    }

    private int waiter(int holder) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            var ids = jdbc.queryForList("""
                    SELECT pid FROM pg_locks WHERE locktype='advisory' AND NOT granted
                    AND ?=ANY(pg_blocking_pids(pid)) AND database=(SELECT oid FROM pg_database WHERE datname=current_database())
                    """, Integer.class, holder);
            if (ids.size() == 1) {
                assertTrue(ids.getFirst() != holder);
                System.out.println("LAB holder=" + holder + " waiter=" + ids.getFirst());
                return ids.getFirst();
            }
            Thread.sleep(20);
        } while (System.nanoTime() < end);
        throw new AssertionError("No waiting backend for " + holder);
    }

    private static final class Pause {
        final CompletableFuture<Integer> locked = new CompletableFuture<>();
        final CompletableFuture<Boolean> release = new CompletableFuture<>();

        void hold(int pid) {
            locked.complete(pid);
            try {
                release.get(20, TimeUnit.SECONDS);
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PART", "VERIFIED", "DISCONNECT"})
    void conversionInterrupted(String phase) throws Exception {
        players(true);
        var lab = lab();
        var game = pending(a);
        var before = allRows(game);
        var pause = new Pause();
        UUID op = UUID.randomUUID();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var future = pool.submit(() -> lab.run(op, game.id, 1, stage -> {
                if (stage.equals(phase.equals("DISCONNECT") ? "PART" : phase)) {
                    pause.hold(pid());
                    if (!phase.equals("DISCONNECT")) throw new IllegalStateException("fault");
                }
            }));
            try {
                int backend = pause.locked.get(15, TimeUnit.SECONDS);
                assertTrue(backend != pid());
                assertEquals(0, parts(game));
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM lab.ops WHERE op=?", Integer.class, op));
                if (phase.equals("DISCONNECT")) {
                    assertTrue(jdbc.queryForObject("SELECT pg_terminate_backend(?,5000)", Boolean.class, backend));
                }
            } finally {
                pause.release.complete(true);
            }
            var failure = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> future.get(15, TimeUnit.SECONDS));
            if (!phase.equals("DISCONNECT")) assertEquals("fault", failure.getCause().getMessage());
        }
        var fresh = new ConversionLab(jdbc, mapper);
        assertEquals(0, parts(game));
        assertTrue(!fresh.ready(game.id));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM lab.ops WHERE op=?", Integer.class, op));
        assertEquals("READY", fresh.run(op, game.id, 1));
        assertEquals(2, parts(game));
        assertEquals(before, allRows(game));
    }
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void conversionWorkers(boolean rollback) throws Exception {
        players(true);
        var lab = lab();
        var game = pending(a);
        var other = pending(b);
        var pause = new Pause();
        UUID first = UUID.randomUUID();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> lab.run(first, game.id, 1, phase -> {
                if (phase.equals("VERIFIED")) {
                    pause.hold(pid());
                    if (rollback) throw new IllegalStateException("rollback");
                }
            }));
            try {
                int holder = pause.locked.get(15, TimeUnit.SECONDS);
                var two = pool.submit(() -> lab.run(UUID.randomUUID(), game.id, 1));
                waiter(holder);
                assertEquals("READY", lab.run(UUID.randomUUID(), other.id, 1));
                assertEquals(0, parts(game));
                pause.release.complete(true);
                if (rollback) {
                    var error = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                            () -> one.get(15, TimeUnit.SECONDS));
                    assertEquals("rollback", error.getCause().getMessage());
                } else assertEquals("READY", one.get(15, TimeUnit.SECONDS));
                assertEquals("READY", two.get(15, TimeUnit.SECONDS));
            } finally {
                pause.release.complete(true);
            }
        }
        assertEquals(2, parts(game));
        assertTrue(lab.ready(game.id));
        assertEquals(rollback ? 1 : 2, jdbc.queryForObject("SELECT count(*) FROM lab.ops WHERE game=?", Integer.class, game.id));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void conversionPutFirst(boolean rollback) throws Exception {
        players(true);
        var lab = lab();
        var game = pending(a);
        var pause = new Pause();
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                applicationContext.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        tx.setTimeout(30);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var put = pool.submit(() -> tx.execute(status -> {
                try {
                    response(game.request(b, seeded(game, b)), game, 201, true, "MATCHED", "PEER_CONFIRMED");
                    counts(game, 2, 0);
                    assertEquals(2L, revision(game));
                    pause.hold(pid());
                    if (rollback) status.setRollbackOnly();
                    return true;
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            }));
            try {
                int owner = pause.locked.get(15, TimeUnit.SECONDS);
                var convert = pool.submit(() -> lab.run(UUID.randomUUID(), game.id, 1));
                waiter(owner);
                counts(game, 1, 0);
                assertEquals(1L, revision(game));
                pause.release.complete(true);
                assertTrue(put.get(15, TimeUnit.SECONDS));
                assertEquals("READY", convert.get(15, TimeUnit.SECONDS));
            } finally {
                pause.release.complete(true);
            }
        }
        counts(game, rollback ? 1 : 2, 0);
        assertEquals(rollback ? 1L : 2L, revision(game));
        assertTrue(lab.revisionMatches(game.id));
        assertEquals(rollback ? 2 : 3, parts(game));
        assertTrue(lab.ready(game.id));
        assertEquals(WIN, readStats(a));
        assertEquals(rollback ? null : LOSS, readStats(b));
    }

    @ParameterizedTest
    @CsvSource({"true,true", "false,true", "true,false", "false,false"})
    void conversionFirst(boolean red, boolean conflict) throws Exception {
        players(true);
        Player owner = red ? a : b;
        Player peer = red ? b : a;
        var control = pending(owner);
        var reply = seeded(control, peer);
        if (conflict) seat(reply, red ? 0 : 1).put("displayNameSnapshot", "Changed");
        String state = conflict ? "CONFLICTED" : "MATCHED";
        String check = conflict ? "CONFLICTED" : "PEER_CONFIRMED";
        response(control.request(peer, reply), control, 201, true, state, check);
        response(control.request(peer, reply), control, 200, true, state, check);
        error(control.request(peer, reverse(reply)), 409);
        assertNetworkOwners(control, state);
        var scoresA = readStats(a);
        var scoresB = readStats(b);
        var untouched = allRows(control);
        var game = pending(owner);
        var lab = lab();
        var pause = new Pause();
        UUID op = UUID.randomUUID();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> lab.run(op, game.id, 1, phase -> {
                if (phase.equals("VERIFIED")) pause.hold(pid());
            }));
            try {
                int holder = pause.locked.get(15, TimeUnit.SECONDS);
                var late = pool.submit(() -> game.request(peer, reply));
                waiter(holder);
                counts(game, 1, 0);
                pause.release.complete(true);
                assertEquals("READY", first.get(15, TimeUnit.SECONDS));
                response(late.get(15, TimeUnit.SECONDS), game, 201, true, state, check);
            } finally {
                pause.release.complete(true);
            }
        }
        // The marker survives PUT. This check deliberately does not read the 3f digest.
        assertEquals(2, parts(game));
        assertEquals(1, countMarker(game));
        assertEquals(1L, captured(game));
        assertEquals(2L, revision(game));
        assertTrue(!lab.revisionMatches(game.id));
        assertTrue(!lab.ready(game.id));
        assertEquals("STALE", lab.run(op, game.id, 1));
        assertEquals("READY", lab.run(UUID.randomUUID(), game.id, 1));
        assertEquals(3, parts(game));
        assertEquals(2L, captured(game));
        response(game.request(peer, reply), game, 200, true, state, check);
        error(game.request(peer, reverse(reply)), 409);
        assertEquals(2L, revision(game));
        assertEquals(2L, revision(control));
        assertTrue(lab.revisionMatches(game.id));
        assertTrue(lab.ready(game.id));
        assertNetworkOwners(game, state);
        assertEquals(untouched, allRows(control));
        assertEquals(conflict ? null : scoresA.plus(scoresA), readStats(a));
        assertEquals(conflict ? null : scoresB.plus(scoresB), readStats(b));
        jdbc.update("""
                UPDATE game_submissions SET received_at=(SELECT created_at FROM games WHERE game_id=?)
                WHERE game_id=? AND submitted_by_player_id=?
                """, game.id, game.id, peer.id);
        assertEquals("FIRST", lab.run(UUID.randomUUID(), game.id, 1));
        assertTrue(!lab.ready(game.id));
    }

    private int countMarker(Game game) {
        return jdbc.queryForObject("SELECT count(*) FROM lab.ready WHERE game=?", Integer.class, game.id);
    }

    private void snapshot(String name) throws Exception {
        postgres("pg_dump", "-U", "squares", "-Fc", "--no-acl", "-f", "/tmp/" + name + ".dump", "history_source");
    }

    private JdbcTemplate restoreLab(String name) throws Exception {
        postgres("createdb", "-U", "squares", name);
        postgres("psql", "-U", "squares", "-d", name, "-v", "ON_ERROR_STOP=1", "-c",
                "ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC");
        postgres("pg_restore", "-U", "squares", "--no-owner", "--single-transaction", "--exit-on-error",
                "-d", name, "/tmp/" + name + ".dump");
        return new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                url(name), "squares", POSTGRES.getPassword()));
    }

    @Test
    void conversionRestore() throws Exception {
        JdbcTemplate external = jdbc;
        external.execute("CREATE TABLE independent_checkpoint(game uuid PRIMARY KEY, digest text NOT NULL)");
        postgres("createdb", "-U", "squares", "history_source");
        UUID gameId;
        ConversionLab.Inventory backup;
        try (var source = startServer("history_source")) {
            players(true);
            var lab = lab();
            var game = pending(a);
            gameId = game.id;
            assertEquals("READY", lab.run(UUID.randomUUID(), gameId, 1));
            backup = lab.inventory();
            snapshot("history_older");
            response(game.request(b, seeded(game, b)), game, 201, true, "MATCHED", "PEER_CONFIRMED");
            assertEquals("READY", lab.run(UUID.randomUUID(), gameId, 2));
            assertEquals(3, parts(game));
            var current = lab.checkpoint(List.of(gameId));
            assertEquals(1, current.size());
            external.update("INSERT INTO independent_checkpoint VALUES (?,?)", gameId, current.get(gameId));
            snapshot("history_current");
            assertEquals(java.util.Set.of(2), lab.inventory().keys());
        }
        UUID generation = UUID.randomUUID();
        var plan = new ConversionLab.Scope(generation, java.util.Set.of(gameId));
        var register = java.util.Map.of(gameId, external.queryForObject(
                "SELECT digest FROM independent_checkpoint WHERE game=?", String.class, gameId));
        JdbcTemplate older = restoreLab("history_older");
        JdbcTemplate current = restoreLab("history_current");
        var old = new ConversionLab(older, mapper);
        var fresh = new ConversionLab(current, mapper);
        assertEquals(backup, old.inventory());
        assertTrue(old.ready(gameId));
        assertTrue(backup.complete());
        assertTrue(ConversionLab.canRetire(1, true, List.of(fresh.inventory())));
        assertTrue(!ConversionLab.canRetire(1, true, List.of(fresh.inventory(), old.inventory())));
        assertTrue(!register.equals(old.checkpoint(List.of(gameId))));
        assertEquals(register, fresh.checkpoint(List.of(gameId)));
        assertEquals(1, older.queryForObject("SELECT count(*) FROM game_submissions", Integer.class));
        assertEquals(2, current.queryForObject("SELECT count(*) FROM game_submissions", Integer.class));
        assertEquals("UNVERIFIED", older.queryForObject("SELECT verification_status FROM games", String.class));
        assertEquals("PEER_CONFIRMED", current.queryForObject("SELECT verification_status FROM games", String.class));
        var noKey = new ConversionLab(older, mapper, java.util.Set.of(2), java.util.Set.of(1));
        var noReader = new ConversionLab(older, mapper, java.util.Set.of(1, 2), java.util.Set.of(2));
        var oldPoint = old.checkpoint(List.of(gameId));
        for (var broken : List.of(noKey, noReader)) {
            assertTrue(!broken.ready(gameId));
            assertTrue(!broken.approve(plan, UUID.randomUUID(), generation, "admin-1", oldPoint, false));
        }
        assertTrue(!old.approve(plan, UUID.randomUUID(), generation, "admin-1", register, false));
        assertTrue(!fresh.approve(plan, UUID.randomUUID(), generation, "admin-1", null, false));
        assertTrue(!fresh.approve(plan, UUID.randomUUID(), generation, "viewer", register, false));
        UUID op = UUID.randomUUID();
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> fresh.approve(plan, op, generation, "admin-1", register, true));
        assertEquals(0, current.queryForObject("SELECT count(*) FROM lab.audit WHERE result='APPROVED'", Integer.class));
        assertTrue(fresh.approve(plan, op, generation, "admin-1", register, false));
        assertTrue(new ConversionLab(current, mapper).approve(plan, op, generation, "admin-1", register, false));
        assertTrue(!fresh.approve(plan, op, UUID.randomUUID(), "admin-1", register, false));
        assertEquals(1, current.queryForObject("""
                SELECT count(*) FROM lab.audit WHERE op=? AND actor='admin-1' AND generation=?
                AND result='APPROVED' AND at_time IS NOT NULL
                """, Integer.class, op, generation));
        assertEquals(List.of("APPROVED", "DENIED", "INCOMPLETE"),
                current.queryForList("SELECT result FROM lab.audit ORDER BY result", String.class));
        current.update("UPDATE lab.parts SET packet='{}' WHERE game=?", gameId);
        assertTrue(!fresh.approve(plan, op, generation, "admin-1", register, false));
    }

    @Test
    void conversionRetention() {
        var dependent = new ConversionLab.Inventory(true, java.util.Set.of(1), java.util.Set.of(1));
        var free = new ConversionLab.Inventory(true, java.util.Set.of(2), java.util.Set.of(2));
        var unknown = new ConversionLab.Inventory(false, java.util.Set.of(), java.util.Set.of());
        for (boolean key : List.of(true, false)) {
            // Ordered catalogs: live database, then recoverable backups.
            assertTrue(!ConversionLab.canRetire(1, key, List.of(dependent, free)));
            assertTrue(!ConversionLab.canRetire(1, key, List.of(free, dependent)));
            assertTrue(ConversionLab.canRetire(1, key, List.of(free, free)));
            assertTrue(!ConversionLab.canRetire(1, key, List.of(free, unknown)));
            assertTrue(!ConversionLab.canRetire(1, key, List.of()));
        }
    }

    @Test
    void conversionScopeRegression() throws Exception {
        postgres("createdb", "-U", "squares", "scope_lab");
        try (var source = startServer("scope_lab")) {
            players(true);
            var lab = lab();
            var games = List.of(pending(a).id, pending(a).id, pending(a).id);
            UUID generation = UUID.randomUUID();
            var plan = new ConversionLab.Scope(generation, java.util.Set.copyOf(games));
            for (UUID id : games) assertEquals("READY", lab.run(UUID.randomUUID(), id, 1));
            var complete = lab.checkpoint(games);
            assertEquals(3, complete.size());
            var subset = new java.util.HashMap<>(complete);
            subset.remove(games.get(1));
            assertEquals(2, subset.size());
            // 3f approved this exact A+C delivery although B was required.
            assertTrue(!lab.approve(plan, UUID.randomUUID(), generation, "admin-1", subset, false));
            var extra = new java.util.HashMap<>(complete);
            extra.put(UUID.randomUUID(), complete.get(games.getFirst()));
            assertTrue(!lab.approve(plan, UUID.randomUUID(), generation, "admin-1", extra, false));
            var wrong = new java.util.HashMap<>(complete);
            wrong.put(games.get(1), complete.get(games.getFirst()));
            assertTrue(!lab.approve(plan, UUID.randomUUID(), generation, "admin-1", wrong, false));
            assertTrue(!lab.approve(null, UUID.randomUUID(), generation, "admin-1", complete, false));
            assertTrue(!lab.approve(plan, UUID.randomUUID(), UUID.randomUUID(), "admin-1", complete, false));
            assertTrue(!lab.approve(plan, UUID.randomUUID(), generation, "admin-1", null, false));
            UUID op = UUID.randomUUID();
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> lab.approve(plan, op, generation, "admin-1", complete, true));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM lab.audit WHERE result='APPROVED'", Integer.class));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM lab.approval_root", Integer.class));
            assertTrue(lab.approve(plan, op, generation, "admin-1", complete, false));
            assertTrue(lab.approve(plan, op, generation, "admin-1", complete, false));
            assertTrue(!lab.approve(plan, op, generation, "admin-1", subset, false));
            assertTrue(!lab.approve(plan, op, generation, "admin-1", wrong, false));
            var next = new ConversionLab.Scope(UUID.randomUUID(), plan.games());
            assertTrue(!lab.approve(next, op, generation, "admin-1", complete, false));
            // Even a new internally consistent delivery cannot reuse an old approval.
            assertEquals("READY", lab.run(UUID.randomUUID(), games.get(1), 2));
            var changed = lab.checkpoint(games);
            assertEquals(3, changed.size());
            assertTrue(!complete.equals(changed));
            assertTrue(!lab.approve(plan, op, generation, "admin-1", changed, false));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM lab.audit WHERE result='APPROVED'", Integer.class));
        }
    }

    private void retirementBlocked(ConversionLab.Inventory catalog) {
        assertTrue(!catalog.complete());
        for (boolean key : List.of(true, false)) {
            assertTrue(!ConversionLab.canRetire(1, key, List.of(catalog)));
            assertTrue(!ConversionLab.canRetire(2, key, List.of(catalog)));
        }
    }

    @Test
    void conversionInventoryRegression() throws Exception {
        postgres("createdb", "-U", "squares", "inventory_lab");
        try (var source = startServer("inventory_lab")) {
            players(true);
            var lab = lab();
            var empty = lab.inventory();
            assertTrue(empty.complete());
            var game = pending(a);
            assertEquals("READY", lab.run(UUID.randomUUID(), game.id, 1));
            assertTrue(lab.ready(game.id));
            var good = lab.inventory();
            assertEquals(new ConversionLab.Inventory(true, java.util.Set.of(1), java.util.Set.of(1)), good);
            for (boolean key : List.of(true, false)) {
                assertTrue(ConversionLab.canRetire(1, key, List.of(empty)));
                assertTrue(!ConversionLab.canRetire(1, key, List.of(empty, good)));
                assertTrue(!ConversionLab.canRetire(1, key, null));
                assertTrue(!ConversionLab.canRetire(1, key, java.util.Arrays.asList(empty, null)));
                assertTrue(!ConversionLab.canRetire(1, key, List.of(empty,
                        new ConversionLab.Inventory(false, java.util.Set.of(), java.util.Set.of()))));
            }
            // Each committed synthetic fault starts from the same verified packet set.
            jdbc.execute("CREATE TABLE saved_parts AS TABLE lab.parts");
            jdbc.execute("CREATE TABLE saved_ready AS TABLE lab.ready");
            for (String fault : List.of(
                    "DELETE FROM lab.ready",
                    "DELETE FROM lab.parts",
                    "DELETE FROM lab.parts WHERE slot LIKE 'PEER:%'",
                    "UPDATE lab.ready SET key_id=2",
                    "UPDATE lab.ready SET reader=2",
                    "UPDATE lab.parts SET packet='{'",
                    "UPDATE lab.parts SET packet=jsonb_set(packet::jsonb,'{seal}','0')::text",
                    "UPDATE lab.parts SET packet=jsonb_set(packet::jsonb,'{key}','2')::text",
                    "UPDATE lab.parts SET packet=jsonb_set(packet::jsonb,'{serializer}','2')::text")) {
                assertTrue(jdbc.update(fault) > 0);
                if (fault.equals("DELETE FROM lab.ready")) {
                    assertEquals(2, parts(game));
                    assertEquals(0, countMarker(game));
                }
                retirementBlocked(lab.inventory());
                jdbc.execute("""
                        TRUNCATE lab.ready, lab.parts;
                        INSERT INTO lab.ready SELECT * FROM saved_ready;
                        INSERT INTO lab.parts SELECT * FROM saved_parts
                        """);
                assertEquals(good, lab.inventory());
            }
            jdbc.execute("ALTER TABLE lab.parts RENAME TO inaccessible_parts");
            retirementBlocked(lab.inventory());
        }
    }

    private Long revision(Game game) {
        return jdbc.queryForObject("SELECT max(revision) FROM game_history_revisions WHERE game_id=?",
                Long.class, game.id);
    }

    private Long captured(Game game) {
        return jdbc.queryForObject("SELECT source_revision FROM lab.ready WHERE game=?", Long.class, game.id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"NETWORK", "LOCAL", "COMPUTER", "RECEIPT"})
    void revisionReplayAndDenial(String mode) throws Exception {
        players(true);
        boolean receipt = mode.equals("RECEIPT");
        if (receipt) history(a);
        var game = new Game(receipt ? "NETWORK" : mode, 8, 4);
        var body = seeded(game, a);
        String state = mode.equals("NETWORK") ? "PENDING_PEER" : "ACCEPTED";
        assertNull(revision(game));
        var accepted = response(game.request(a, body), game, 201, !receipt, state, "UNVERIFIED");
        assertEquals(1L, revision(game));
        var rows = allRows(game);
        assertEquals(accepted, response(read(game, a), game, 200, !receipt, state, "UNVERIFIED"));
        for (var next : List.of(body, body.deepCopy().put("coreVersion", "4.7.1"))) {
            assertEquals(accepted, response(game.request(a, next), game, 200, !receipt, state, "UNVERIFIED"));
        }
        error(game.request(a, reverse(body)), 409);
        error(game.request(b, body), 422);
        markDeleted(a);
        alias(a);
        error(game.request(a, body), 403);
        assertEquals(rows, allRows(game));
        assertEquals(1L, revision(game));
        counts(game, receipt ? 0 : 1, receipt ? 1 : 0);
        assertEquals(receipt ? null : WIN, readStats(a));
        assertNull(readStats(b));
    }

    @Test
    void revisionOrdinaryThenReceipt() throws Exception {
        players(true);
        var game = pending(a);
        var before = ordinaryRows(game);
        history(b);
        var lab = lab();
        assertEquals("READY", lab.run(UUID.randomUUID(), game.id, 1));
        assertEquals(1L, captured(game));
        response(game.request(b, seeded(game, b)), game, 201, false, "ACCEPTED", "UNVERIFIED");
        assertEquals(2L, revision(game));
        assertTrue(!lab.revisionMatches(game.id));
        counts(game, 1, 1);
        assertEquals(before, ordinaryRows(game));
        assertEquals(WIN, readStats(a));
        assertNull(readStats(b));
    }

    @ParameterizedTest
    @ValueSource(strings = {"MISSING", "MAX", "RECEIPT_MISSING", "RECEIPT_MAX"})
    void revisionFailureRollsBack(String failure) throws Exception {
        players(true);
        boolean receiptFirst = failure.equals("RECEIPT_MISSING");
        if (receiptFirst) history(a);
        var game = new Game("NETWORK", 8, 4);
        response(game.request(a, seeded(game, a)), game, 201, !receiptFirst,
                receiptFirst ? "ACCEPTED" : "PENDING_PEER", "UNVERIFIED");
        if (failure.equals("RECEIPT_MAX")) history(b);
        var lab = lab();
        if (receiptFirst) lab.witness(game.id, a.id, dto(seeded(game, a)));
        assertEquals("READY", lab.run(UUID.randomUUID(), game.id, 1));
        var rows = allRows(game);
        boolean missing = failure.endsWith("MISSING");
        assertEquals(1, jdbc.update(missing ? "DELETE FROM game_history_revisions WHERE game_id=?"
                : "UPDATE game_history_revisions SET revision=9223372036854775807 WHERE game_id=?", game.id));
        assertTrue(!lab.revisionMatches(game.id));
        assertTrue(!lab.ready(game.id));
        var attempt = game.request(b, seeded(game, b));
        error(attempt, 500);
        attempt.andExpect(jsonPath("$.code").value("submission-unavailable"));
        assertEquals(rows, allRows(game));
        assertEquals(missing ? null : Long.valueOf(Long.MAX_VALUE), revision(game));
        assertEquals(receiptFirst ? null : WIN, readStats(a));
        assertNull(readStats(b));
    }

    @Test
    void revisionCannotReuseOrphan() throws Exception {
        players(true);
        var game = new Game("NETWORK", 8, 4);
        jdbc.update("INSERT INTO game_history_revisions VALUES (?,7)", game.id);
        error(game.request(a, seeded(game, a)), 500);
        counts(game, 0, 0);
        assertEquals(7L, revision(game));
        assertNull(readStats(a));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void revisionConcurrentPut(boolean replay) throws Exception {
        players(true);
        var game = new Game("NETWORK", 8, 4);
        var pause = new Pause();
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                applicationContext.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        tx.setTimeout(30);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> tx.execute(status -> {
                try {
                    response(game.request(a, seeded(game, a)), game, 201, true, "PENDING_PEER", "UNVERIFIED");
                    assertEquals(1L, revision(game));
                    pause.hold(pid());
                    return true;
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            }));
            try {
                int holder = pause.locked.get(15, TimeUnit.SECONDS);
                var other = replay ? a : b;
                var second = pool.submit(() -> game.request(other, seeded(game, other)));
                // Same owner waits on the account before it can request the advisory game lock.
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                Integer blocked;
                do {
                    blocked = jdbc.queryForObject("""
                            SELECT min(pid) FROM pg_stat_activity WHERE datname=current_database()
                            AND ?=ANY(pg_blocking_pids(pid))
                            """, Integer.class, holder);
                    if (blocked != null) break;
                    Thread.sleep(20);
                } while (System.nanoTime() < end);
                assertTrue(blocked != null && blocked != holder);
                System.out.println("REVISION replay=" + replay + " holder=" + holder + " waiter=" + blocked);
                assertNull(revision(game));
                counts(game, 0, 0);
                pause.release.complete(true);
                assertTrue(first.get(15, TimeUnit.SECONDS));
                response(second.get(15, TimeUnit.SECONDS), game, replay ? 200 : 201, true,
                        replay ? "PENDING_PEER" : "MATCHED", replay ? "UNVERIFIED" : "PEER_CONFIRMED");
            } finally {
                pause.release.complete(true);
            }
        }
        assertEquals(replay ? 1L : 2L, revision(game));
        counts(game, replay ? 1 : 2, 0);
        assertEquals(WIN, readStats(a));
        assertEquals(replay ? null : LOSS, readStats(b));
    }

    private String inspect(ConversionLab lab, Game game, long expected, Step step) {
        return lab.inspect(applicationContext, game.id, expected, game.id, step, ignored -> {});
    }

    private int used(Game game) {
        return jdbc.queryForObject("SELECT count(*) FROM lab.used WHERE game=?", Integer.class, game.id);
    }

    private void prepareLocked(ConversionLab lab, Game game) {
        assertEquals("READY", lab.run(UUID.randomUUID(), game.id, 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING_PEER", "MATCHED", "CONFLICTED", "LOCAL", "COMPUTER"})
    void lockedRows(String variant) throws Exception {
        players(true);
        var lab = lab();
        var other = pending(b);
        boolean single = variant.equals("LOCAL") || variant.equals("COMPUTER");
        var game = new Game(single ? variant : "NETWORK", 8, 4);
        response(game.request(a, seeded(game, a)), game, 201, true,
                single ? "ACCEPTED" : "PENDING_PEER", "UNVERIFIED");
        boolean paired = variant.equals("MATCHED") || variant.equals("CONFLICTED");
        if (paired) {
            var reply = seeded(game, b);
            if (variant.equals("CONFLICTED")) seat(reply, 0).put("displayNameSnapshot", "Different");
            response(game.request(b, reply), game, 201, true, variant,
                    variant.equals("MATCHED") ? "PEER_CONFIRMED" : "CONFLICTED");
        }
        var original = allRows(game);
        long version = paired ? 2L : 1L;
        assertEquals(paired ? "READ:1:2:2:0" : "READ:1:1:2:0", inspect(lab, game, version, Step.READ));
        if (!single) {
            prepareLocked(lab, game);
            assertEquals("USED", inspect(lab, game, version, Step.VERIFY));
        }
        assertEquals(single ? 0 : 1, used(game));
        assertEquals(0, used(other));
        assertEquals(original, allRows(game));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ONLY", "FIRST", "LAST"})
    void lockedReceipt(String order) throws Exception {
        players(true);
        var lab = lab();
        history(a);
        var game = new Game("NETWORK", 8, 4);
        var body = seeded(game, a);
        if (order.equals("LAST")) {
            response(game.request(b, seeded(game, b)), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        }
        response(game.request(a, body), game, 201, false, "ACCEPTED", "UNVERIFIED");
        if (order.equals("FIRST")) {
            response(game.request(b, seeded(game, b)), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        }
        boolean only = order.equals("ONLY");
        long version = only ? 1L : 2L;
        assertEquals(only ? "READ:0:0:0:1" : "READ:1:1:2:1", inspect(lab, game, version, Step.READ));
        assertEquals("RECEIPT", lab.run(UUID.randomUUID(), game.id, 1));
        lab.witness(game.id, a.id, dto(body));
        prepareLocked(lab, game);
        var original = allRows(game);
        assertEquals("USED", inspect(lab, game, version, Step.VERIFY));
        assertEquals(1, jdbc.update("DELETE FROM lab.witness WHERE game=?", game.id));
        assertEquals("RECEIPT", inspect(lab, game, version, Step.VERIFY));
        assertEquals(1, used(game));
        assertEquals(original, allRows(game));
    }

    @Test
    void lockedInvalid() throws Exception {
        players(true);
        var lab = lab();
        var game = pending(a);
        var other = pending(b);
        prepareLocked(lab, game);
        prepareLocked(lab, other);
        assertEquals("INVALID_REVISION", inspect(lab, game, 0, Step.VERIFY));
        assertEquals("INVALID_REVISION", inspect(lab, game, -1, Step.VERIFY));
        assertEquals("STALE", inspect(lab, game, 2, Step.VERIFY));
        assertEquals("FOREIGN", lab.inspect(applicationContext, game.id, 1, other.id, Step.VERIFY, s -> {}));
        var empty = new Game("NETWORK", 8, 4);
        assertEquals("MISSING_REVISION", inspect(lab, empty, 1, Step.VERIFY));
        jdbc.update("INSERT INTO game_history_revisions VALUES (?,1)", empty.id);
        assertEquals("EMPTY", inspect(lab, empty, 1, Step.VERIFY));
        jdbc.update("DELETE FROM game_history_revisions WHERE game_id=?", game.id);
        assertEquals("MISSING_REVISION", inspect(lab, game, 1, Step.VERIFY));
        assertEquals(0, used(game) + used(other) + used(empty));
    }

    @ParameterizedTest
    @ValueSource(strings = {"HASH", "HEADER", "PARTS", "PACKET", "OWNER", "SNAPSHOT", "DIGEST", "SEATS"})
    void lockedCorruption(String reason) throws Exception {
        players(true);
        var lab = lab();
        var game = pending(a);
        prepareLocked(lab, game);
        switch (reason) {
            case "HASH" -> jdbc.update("UPDATE game_submissions SET payload_hash=sha256('wrong') WHERE game_id=?", game.id);
            case "HEADER" -> jdbc.update("DELETE FROM lab.ready WHERE game=?", game.id);
            case "PARTS" -> jdbc.update("DELETE FROM lab.parts WHERE game=? AND slot LIKE 'PEER:%'", game.id);
            case "PACKET" -> jdbc.update("UPDATE lab.parts SET packet='{}' WHERE game=? AND slot LIKE 'OWN:%'", game.id);
            case "OWNER" -> jdbc.update("UPDATE game_submissions SET submitted_by_player_id=? WHERE game_id=?", b.id, game.id);
            case "SNAPSHOT" -> jdbc.update("UPDATE game_players SET display_name_snapshot='Altered' WHERE game_id=?", game.id);
            case "DIGEST" -> jdbc.update("UPDATE games SET updated_at=updated_at+interval '1 second' WHERE game_id=?", game.id);
            case "SEATS" -> assertTrue(lab.ready(game.id));
            default -> throw new AssertionError();
        }
        assertEquals(1L, revision(game));
        var before = allRows(game);
        assertEquals(reason, inspect(lab, game, 1, reason.equals("SEATS") ? Step.OMIT_SEAT : Step.VERIFY));
        assertEquals(0, used(game));
        assertEquals(before, allRows(game));
        if (reason.equals("SEATS")) assertEquals("USED", inspect(lab, game, 1, Step.VERIFY));
    }

    @ParameterizedTest
    @ValueSource(ints = {java.sql.Connection.TRANSACTION_REPEATABLE_READ, java.sql.Connection.TRANSACTION_SERIALIZABLE})
    void lockedOuterSnapshot(int isolation) throws Exception {
        players(true);
        var lab = lab();
        var game = pending(a);
        prepareLocked(lab, game);
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                applicationContext.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        tx.setIsolationLevel(isolation);
        tx.setTimeout(30);
        tx.executeWithoutResult(status -> {
            assertEquals(1L, revision(game));
            assertEquals("UNSUPPORTED_TRANSACTION", inspect(lab, game, 1, Step.VERIFY));
            status.setRollbackOnly();
        });
        assertEquals(0, used(game));
        assertEquals("USED", inspect(lab, game, 1, Step.VERIFY));
    }

    @Test
    void lockedRollbackAndRetry() throws Exception {
        players(true);
        var game = pending(a);
        var lab = lab();
        prepareLocked(lab, game);
        var pause = new Pause();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var bad = pool.submit(() -> lab.inspect(applicationContext, game.id, 1, game.id,
                    Step.FAIL_AFTER_WRITE, phase -> {
                        if (phase.equals("WRITTEN")) {
                            assertEquals(1, used(game));
                            pause.hold(pid());
                        }
                    }));
            try {
                int holder = pause.locked.get(15, TimeUnit.SECONDS);
                assertEquals(0, used(game));
                var retry = pool.submit(() -> inspect(lab, game, 1, Step.VERIFY));
                waiter(holder);
                pause.release.complete(true);
                assertEquals("PROCESSING", bad.get(15, TimeUnit.SECONDS));
                assertEquals("USED", retry.get(15, TimeUnit.SECONDS));
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM lab.used WHERE game=? AND backend=?",
                        Integer.class, game.id, holder));
            } finally {
                pause.release.complete(true);
            }
        }
        assertEquals(1, used(game));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void lockedReaderFirst(boolean rollback, boolean conflict) throws Exception {
        players(true);
        var lab = lab();
        var game = pending(a);
        prepareLocked(lab, game);
        var reply = seeded(game, b);
        if (conflict) seat(reply, 0).put("displayNameSnapshot", "Changed");
        var checked = new Pause();
        var written = new Pause();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var reader = pool.submit(() -> lab.inspect(applicationContext, game.id, 1, game.id,
                    rollback ? Step.FAIL_AFTER_WRITE : Step.VERIFY,
                    phase -> (phase.equals("CHECKED") ? checked : written).hold(pid())));
            try {
                int holder = checked.locked.get(15, TimeUnit.SECONDS);
                var put = pool.submit(() -> game.request(b, reply));
                int blocked = waiter(holder);
                assertEquals(0, used(game));
                checked.release.complete(true);
                assertEquals(holder, written.locked.get(15, TimeUnit.SECONDS));
                assertEquals(blocked, waiter(holder));
                assertEquals(0, used(game));
                assertEquals(1L, revision(game));
                written.release.complete(true);
                assertEquals(rollback ? "PROCESSING" : "USED", reader.get(15, TimeUnit.SECONDS));
                response(put.get(15, TimeUnit.SECONDS), game, 201, true,
                        conflict ? "CONFLICTED" : "MATCHED", conflict ? "CONFLICTED" : "PEER_CONFIRMED");
            } finally {
                checked.release.complete(true);
                written.release.complete(true);
            }
        }
        assertEquals(rollback ? 0 : 1, used(game));
        assertEquals(2L, revision(game));
        assertEquals("STALE", inspect(lab, game, 1, Step.VERIFY));
        assertEquals("BOUND_REVISION", inspect(lab, game, 2, Step.VERIFY));
        prepareLocked(lab, game);
        response(game.request(b, reply), game, 200, true, conflict ? "CONFLICTED" : "MATCHED",
                conflict ? "CONFLICTED" : "PEER_CONFIRMED");
        error(game.request(b, reverse(reply)), 409);
        assertEquals("USED", inspect(lab, game, 2, Step.VERIFY));
        assertEquals(rollback ? 1 : 2, used(game));
    }

    @ParameterizedTest
    @CsvSource({"false,1,STALE", "false,2,READ:1:2:2:0", "true,1,READ:1:1:2:0"})
    void lockedPutFirst(boolean rollback, long expected, String result) throws Exception {
        players(true);
        var lab = lab();
        var game = pending(a);
        prepareLocked(lab, game);
        var pause = new Pause();
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                applicationContext.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        tx.setTimeout(30);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var put = pool.submit(() -> tx.execute(status -> {
                try {
                    response(game.request(b, seeded(game, b)), game, 201, true, "MATCHED", "PEER_CONFIRMED");
                    assertEquals(2L, revision(game));
                    pause.hold(pid());
                    if (rollback) status.setRollbackOnly();
                    return true;
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
            }));
            try {
                int holder = pause.locked.get(15, TimeUnit.SECONDS);
                var read = pool.submit(() -> inspect(lab, game, expected, Step.READ));
                waiter(holder);
                assertEquals(1L, revision(game));
                pause.release.complete(true);
                assertTrue(put.get(15, TimeUnit.SECONDS));
                assertEquals(result, read.get(15, TimeUnit.SECONDS));
            } finally {
                pause.release.complete(true);
            }
        }
        assertEquals(rollback ? 1L : 2L, revision(game));
        assertEquals(rollback ? "USED" : "STALE", inspect(lab, game, 1, Step.VERIFY));
        assertEquals(rollback ? 1 : 0, used(game));
    }

    @Test
    void lockedCollisionAndIndependentGame() throws Exception {
        players(true);
        var lab = lab();
        var first = pending(a);
        long high = first.id.getMostSignificantBits();
        long low = first.id.getLeastSignificantBits();
        var collision = new Game(new UUID(high ^ 1, low ^ 1), "NETWORK", 8, 4);
        var other = new Game(new UUID(high ^ 1, low), "NETWORK", 8, 4);
        for (var game : List.of(collision, other)) {
            response(game.request(b, seeded(game, b)), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        }
        for (var game : List.of(first, collision, other)) prepareLocked(lab, game);
        var pause = new Pause();
        try (var pool = Executors.newFixedThreadPool(3)) {
            var reader = pool.submit(() -> lab.inspect(applicationContext, first.id, 1, first.id, Step.VERIFY,
                    phase -> { if (phase.equals("CHECKED")) pause.hold(pid()); }));
            try {
                int holder = pause.locked.get(15, TimeUnit.SECONDS);
                var queued = pool.submit(() -> inspect(lab, collision, 1, Step.VERIFY));
                waiter(holder);
                var independent = pool.submit(() -> inspect(lab, other, 1, Step.VERIFY));
                assertEquals("USED", independent.get(10, TimeUnit.SECONDS));
                assertEquals(0, used(first) + used(collision));
                pause.release.complete(true);
                assertEquals("USED", reader.get(15, TimeUnit.SECONDS));
                assertEquals("USED", queued.get(15, TimeUnit.SECONDS));
            } finally {
                pause.release.complete(true);
            }
        }
        for (var game : List.of(first, collision, other)) assertEquals(1, used(game));
    }

    @Test
    void lockedOuterRollbackOnly() throws Exception {
        players(true);
        var lab = lab();
        var game = pending(a);
        prepareLocked(lab, game);
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                applicationContext.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        tx.setTimeout(30);
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.transaction.UnexpectedRollbackException.class,
                () -> tx.executeWithoutResult(status -> {
                    int outer = pid();
                    assertEquals("PROCESSING", lab.inspect(applicationContext, game.id, 1, game.id,
                            Step.FAIL_AFTER_WRITE, phase -> assertEquals(outer, pid())));
                    assertEquals(1, used(game));
                    assertTrue(status.isRollbackOnly());
                }));
        assertEquals(0, used(game));
        assertEquals("USED", inspect(lab, game, 1, Step.VERIFY));
    }

    @Test
    void lockedUncooperativeSql() throws Exception {
        players(true);
        var lab = lab();
        var game = pending(a);
        prepareLocked(lab, game);
        var pause = new Pause();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var reader = pool.submit(() -> lab.inspect(applicationContext, game.id, 1, game.id, Step.VERIFY,
                    phase -> { if (phase.equals("CHECKED")) pause.hold(pid()); }));
            try {
                int holder = pause.locked.get(15, TimeUnit.SECONDS);
                // Test-only metadata change. Bypasses both lockGame and advanceHistory.
                var outsider = pool.submit(() -> lab.transaction(() -> {
                    assertEquals(1, jdbc.update("UPDATE games SET updated_at=updated_at+interval '1 second' WHERE game_id=?",
                            game.id));
                    return pid();
                }));
                int writer = outsider.get(10, TimeUnit.SECONDS);
                assertTrue(writer != holder);
                System.out.println("BYPASS reader=" + holder + " writer=" + writer);
                assertEquals(1L, revision(game));
                assertEquals(0, used(game));
                pause.release.complete(true);
                // Intentional reproduction: a cooperating PUT could not have committed here.
                assertEquals("USED", reader.get(15, TimeUnit.SECONDS));
            } finally {
                pause.release.complete(true);
            }
        }
        assertEquals("DIGEST", inspect(lab, game, 1, Step.VERIFY));
        assertEquals(1, used(game));
    }

    private LockedComparison comparison() {
        lab();
        return new LockedComparison(applicationContext, mapper, jdbc);
    }

    private Proof reference(LockedComparison model, Game game, Player who, ObjectNode body) {
        return model.before(game.id, account(who), who.id, who.installation, dto(body));
    }

    private LockedComparison.Replacement evaluate(LockedComparison model, Game game, long version,
            List<Proof> expected, List<Proof> supplied, String reason) {
        var rows = allRows(game);
        var generation = revision(game);
        int prior = used(game);
        var result = model.inspect(game.id, version, expected, supplied, reason.equals("ROLLBACK"));
        assertEquals(reason, result.reason());
        assertEquals(rows, allRows(game));
        assertEquals(generation, revision(game));
        if (!reason.equals("READY")) assertEquals(prior, used(game));
        return result.comparison();
    }

    @ParameterizedTest
    @CsvSource({"NETWORK,true,PROFILE,MATCHED", "NETWORK,false,PROFILE,CONFLICTED",
            "LOCAL,true,GUEST,CONFLICTED", "LOCAL,false,PROFILE,CONFLICTED",
            "COMPUTER,true,CPU,CONFLICTED", "COMPUTER,false,CPU,CONFLICTED"})
    void lockedReplacement(String mode, boolean red, String type, String outcome) throws Exception {
        players(true);
        var model = comparison();
        var game = new Game("NETWORK", 8, 4);
        Player owner = red ? a : b;
        Player peer = red ? b : a;
        var body = nonProfileOpponent(game, owner, type).put("mode", mode);
        seat(body, 0).put("displayNameSnapshot", "  Žába  ");
        if (type.equals("CPU")) assertEquals("MEDIUM", dto(body).cpuDifficulty().name());
        String state = mode.equals("NETWORK") ? "PENDING_PEER" : "ACCEPTED";
        model.expectOrdinary(reference(model, game, owner, body));
        var accepted = response(game.request(owner, body), game, 201, true, state, "UNVERIFIED");
        assertEquals(accepted, response(read(game, owner), game, 200, true, state, "UNVERIFIED"));
        error(read(game, peer), 404);
        game.assertSeat("RED", red ? a.id : null, red ? "PROFILE" : type, 8, "WIN");
        game.assertSeat("BLUE", red ? null : b.id, red ? type : "PROFILE", 4, "LOSS");
        assertEquals("Žába", jdbc.queryForObject(
                "SELECT display_name_snapshot FROM game_players WHERE game_id=? AND seat='RED'", String.class, game.id));
        var frozen = evaluate(model, game, 1, List.of(), List.of(), "READY");
        assertEquals(1, used(game));
        var unchanged = allRows(game);
        var core = body.deepCopy().put("coreVersion", "4.7.1");
        assertEquals("200", frozen.decide(owner.id, dto(core)));
        assertEquals(accepted, response(game.request(owner, core), game, 200, true, state, "UNVERIFIED"));
        if (type.equals("CPU")) {
            var harder = body.deepCopy().put("cpuDifficulty", "HARD");
            assertEquals("409", frozen.decide(owner.id, dto(harder)));
            error(game.request(owner, harder), 409);
        }
        var trimmed = body.deepCopy();
        seat(trimmed, 0).put("displayNameSnapshot", "Žába");
        assertEquals("409", frozen.decide(owner.id, dto(trimmed)));
        error(game.request(owner, trimmed), 409);
        assertEquals("409", frozen.decide(owner.id, dto(reverse(body))));
        error(game.request(owner, reverse(body)), 409);
        assertEquals("STOP", frozen.withoutPacket(owner.id).decide(owner.id, dto(body)));
        var same = game.body(owner);
        seat(same, red ? 0 : 1).put("playerId", peer.id.toString());
        assertEquals("422", frozen.decide(peer.id, dto(same)));
        error(game.request(peer, same), 422);
        assertEquals(unchanged, allRows(game));
        var next = game.body(peer);
        if (mode.equals("LOCAL") && type.equals("PROFILE")) next.put("mode", "LOCAL");
        if (!mode.equals("NETWORK") || red) seat(next, 0).put("displayNameSnapshot", "  Žába  ");
        assertEquals(outcome, frozen.decide(peer.id, dto(next)));
        model.expectOrdinary(reference(model, game, peer, next));
        String verdict = outcome.equals("MATCHED") ? "PEER_CONFIRMED" : "CONFLICTED";
        response(game.request(peer, next), game, 201, true, outcome, verdict);
        evaluate(model, game, 1, List.of(), List.of(), "STALE");
        var paired = evaluate(model, game, 2, List.of(), List.of(), "READY");
        assertEquals(2, used(game));
        var third = player(false);
        assertEquals("422", paired.decide(third.id, dto(game.body(third))));
        error(game.request(third, game.body(third)), 422);
        assertEquals("200", paired.decide(owner.id, dto(body)));
        assertEquals(response(read(game, owner), game, 200, true, outcome, verdict),
                response(game.request(owner, body), game, 200, true, outcome, verdict));
        if (outcome.equals("MATCHED")) standings(WIN, LOSS);
        else standings(null, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ONLY", "BEFORE", "AFTER", "MULTIPLE"})
    void lockedReceiptEvidence(String order) throws Exception {
        players(true);
        var model = comparison();
        var game = new Game("NETWORK", 8, 4);
        var first = seeded(game, a);
        var second = seeded(game, b);
        var privatePlayer = player(true);
        var another = player(true);
        history(privatePlayer);
        history(another);
        var receipt = game.body(privatePlayer).put("finishedAt", "2026-08-03T12:02:10.000000123Z");
        var local = game.body(another).put("mode", "LOCAL");
        var p = reference(model, game, privatePlayer, receipt);
        var q = reference(model, game, another, local);
        boolean multi = order.equals("MULTIPLE");
        var manifest = multi ? List.of(p, q) : List.of(p);
        if (order.equals("AFTER") || multi) {
            model.expectOrdinary(reference(model, game, b, second));
            response(game.request(b, second), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        }
        if (order.equals("BEFORE")) {
            // The manifest predates both submissions even though the receipt arrives first.
            model.expectOrdinary(reference(model, game, b, second));
        }
        var original = response(game.request(privatePlayer, receipt), game, 201, false, "ACCEPTED", "UNVERIFIED");
        if (order.equals("BEFORE")) {
            response(game.request(b, second), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        }
        if (multi) {
            model.expectOrdinary(reference(model, game, a, first));
            response(game.request(a, first), game, 201, true, "MATCHED", "PEER_CONFIRMED");
            response(game.request(another, local), game, 201, false, "ACCEPTED", "UNVERIFIED");
        }
        int ordinary = multi ? 2 : order.equals("ONLY") ? 0 : 1;
        counts(game, ordinary, manifest.size());
        long version = ordinary + manifest.size();
        var saved = allRows(game);
        var old = evaluate(model, game, version, manifest, List.of(), "PROOF");
        assertEquals(0, used(game));
        assertEquals(original, response(read(game, privatePlayer), game, 200, false, "ACCEPTED", "UNVERIFIED"));
        var replay = receipt.deepCopy().put("coreVersion", "4.7.1");
        assertEquals("200", old.decide(privatePlayer.id, dto(replay)));
        assertEquals(original, response(game.request(privatePlayer, replay), game, 200, false, "ACCEPTED", "UNVERIFIED"));
        var changed = receipt.deepCopy().put("finishedAt", "2026-08-03T12:02:10.000000124Z");
        assertEquals("409", old.decide(privatePlayer.id, dto(changed)));
        error(game.request(privatePlayer, changed), 409);
        assertEquals("STOP", old.withoutPacket(privatePlayer.id).decide(privatePlayer.id, dto(receipt)));
        assertEquals(saved, allRows(game));
        assertNull(readStats(privatePlayer));
        assertNull(readStats(another));
        standings(multi ? WIN : null, ordinary == 0 ? null : LOSS);
        if (ordinary == 0) {
            model.expectOrdinary(reference(model, game, b, second));
            assertEquals("FIRST", old.decide(b.id, dto(second)));
            response(game.request(b, second), game, 201, true, "PENDING_PEER", "UNVERIFIED");
            assertEquals(LOSS, readStats(b));
        }
        if (!multi) return;

        evaluate(model, game, version, manifest, List.of(p), "PROOF");
        evaluate(model, game, version, List.of(p), List.of(p), "SCOPE");
        for (String field : List.of("GAME", "ACCOUNT", "PLAYER", "DEVICE", "RAW", "SEMANTIC", "VERSION", "COPY")) {
            var bad = q.fault(field);
            evaluate(model, game, version, manifest, List.of(p, bad),
                    field.equals("VERSION") || field.equals("COPY") ? field : "BINDING");
        }
        assertEquals(0, used(game));
        evaluate(model, game, version, manifest, manifest, "ROLLBACK");
        var ok = evaluate(model, game, version, manifest, manifest, "READY");
        evaluate(model, game, version, manifest, manifest, "READY");
        assertEquals(1, used(game));
        assertEquals("200", ok.decide(another.id, dto(local)));
        response(game.request(another, local), game, 200, false, "ACCEPTED", "UNVERIFIED");
    }

    @Test
    void lockedIndependentScope() throws Exception {
        players(true);
        var model = comparison();
        var bad = new Game("NETWORK", 8, 4);
        var good = new Game("LOCAL", 8, 4);
        history(a);
        var receipt = bad.body(a);
        var expected = List.of(reference(model, bad, a, receipt), reference(model, bad, b, bad.body(b)));
        history(b);
        // Keep the independent game outside both historical block intervals.
        var independent = good.body(b).put("startedAt", "2026-08-03T11:00:00Z")
                .put("finishedAt", "2026-08-03T11:02:10Z");
        model.expectOrdinary(reference(model, good, b, independent));
        response(bad.request(a, receipt), bad, 201, false, "ACCEPTED", "UNVERIFIED");
        response(good.request(b, independent), good, 201, true, "ACCEPTED", "UNVERIFIED");
        markDeleted(a);
        alias(a);
        error(read(bad, a), 403);
        error(bad.request(a, receipt), 403);
        var blocked = new HashSet<UUID>();
        for (var game : List.of(bad, good)) {
            var scope = game == bad ? expected : List.<Proof>of();
            var preview = evaluate(model, game, 1, scope, scope, game == bad ? "SCOPE" : "READY");
            if (used(game) == 0) scope.forEach(proof -> blocked.add(proof.account()));
            else assertEquals("200", preview.decide(b.id, dto(independent)));
        }
        assertTrue(blocked.contains(account(a)));
        assertEquals(0, used(bad));
        assertEquals(1, used(good));
        assertEquals("PROCESSING", jdbc.queryForObject(
                "SELECT phase FROM account_removals WHERE account_id=?", String.class, account(a)));
        response(good.request(b, independent), good, 200, true, "ACCEPTED", "UNVERIFIED");
    }

    @Test
    void lockedAmbiguousFirstAndTwoDeleted() throws Exception {
        players(true);
        var model = comparison();
        var game = new Game("NETWORK", 6, 6);
        doReturn(FINISH.plusSeconds(5)).when(decisionClock).now();
        for (Player who : List.of(a, b)) {
            var body = game.body(who);
            model.expectOrdinary(reference(model, game, who, body));
            response(game.request(who, body), game, 201, true, who == a ? "PENDING_PEER" : "MATCHED",
                    who == a ? "UNVERIFIED" : "PEER_CONFIRMED");
        }
        standings(DRAW, DRAW);
        evaluate(model, game, 2, List.of(), List.of(), "FIRST");
        for (Player who : List.of(a, b)) {
            markDeleted(who);
            error(read(game, who), 403);
            error(game.request(who, game.body(who)), 403);
            alias(who);
            assertEquals(DRAW, readStats(who));
        }
        evaluate(model, game, 2, List.of(), List.of(), "FIRST");
        assertEquals(0, used(game));
    }

    @Test
    void lockedUnannouncedReceiptAtSameRevision() throws Exception {
        players(true);
        var model = comparison();
        var game = new Game("NETWORK", 8, 4);
        var body = game.body(a);
        model.expectOrdinary(reference(model, game, a, body));
        response(game.request(a, body), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        evaluate(model, game, 1, List.of(), List.of(), "READY");
        // New synthetic orphan evidence. No UPDATE or DELETE of the original history.
        jdbc.update("""
                INSERT INTO unscored_game_submissions VALUES
                (?,?,?,?,'BLUE',true,now(),now(),sha256('synthetic'),sha256('unverified'))
                """, game.id, account(b), b.id, b.installation);
        assertEquals(1L, revision(game));
        evaluate(model, game, 1, List.of(), List.of(), "SCOPE");
        assertEquals(1, used(game)); // only the earlier, historical observation
        response(read(game, b), game, 200, false, "ACCEPTED", "UNVERIFIED");
        response(game.request(a, body), game, 200, true, "PENDING_PEER", "UNVERIFIED");
    }

    @ParameterizedTest
    @CsvSource({"true,false,true", "false,false,true", "true,true,true", "false,true,true",
            "true,false,false", "false,false,false", "true,true,false", "false,true,false"})
    void lockedMissingProfileLink(boolean redFirst, boolean conflict, boolean damage) throws Exception {
        players(true);
        var model = comparison();
        var game = new Game("NETWORK", 8, 4);
        Player first = redFirst ? a : b;
        Player second = redFirst ? b : a;
        var one = seeded(game, first);
        var two = seeded(game, second);
        if (conflict) seat(two, 0).put("displayNameSnapshot", "Different");
        model.expectOrdinary(reference(model, game, first, one));
        model.expectOrdinary(reference(model, game, second, two));
        response(game.request(first, one), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        String color = redFirst ? "BLUE" : "RED";
        String lookup = "SELECT player_id FROM game_players WHERE game_id=? AND seat=? AND player_type='PROFILE'";
        assertNull(jdbc.queryForObject(lookup, UUID.class, game.id, color));
        response(game.request(second, two), game, 201, true, conflict ? "CONFLICTED" : "MATCHED",
                conflict ? "CONFLICTED" : "PEER_CONFIRMED");
        assertEquals(second.id, jdbc.queryForObject(lookup, UUID.class, game.id, color));
        if (!damage) {
            evaluate(model, game, 2, List.of(), List.of(), "READY");
            assertEquals(1, used(game));
            return;
        }
        String bodies = "SELECT to_jsonb(s)::text FROM game_submissions s WHERE game_id=? ORDER BY submission_id";
        var original = jdbc.queryForList(bodies, String.class, game.id);
        assertEquals(2, original.size());
        assertEquals(1, jdbc.update("UPDATE game_players SET player_id=NULL WHERE game_id=? AND player_id=?",
                game.id, second.id));
        assertEquals(original, jdbc.queryForList(bodies, String.class, game.id));
        assertEquals(2L, revision(game));
        assertEquals(0, used(game));
        evaluate(model, game, 2, List.of(), List.of(), "SEAT");
        assertEquals(0, used(game));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lockedReceiptDoesNotFillProfile(boolean receiptFirst) throws Exception {
        players(true);
        history(b);
        var model = comparison();
        var game = new Game("NETWORK", 8, 4);
        var receipt = seeded(game, b);
        var manifest = List.of(reference(model, game, b, receipt));
        if (receiptFirst) {
            response(game.request(b, receipt), game, 201, false, "ACCEPTED", "UNVERIFIED");
            evaluate(model, game, 1, manifest, manifest, "READY");
        }
        var body = seeded(game, a);
        model.expectOrdinary(reference(model, game, a, body));
        response(game.request(a, body), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        if (!receiptFirst) response(game.request(b, receipt), game, 201, false, "ACCEPTED", "UNVERIFIED");
        game.assertSeat("BLUE", null, "PROFILE", 4, "LOSS");
        evaluate(model, game, 2, manifest, manifest, "READY");
    }

    @Test
    void lockedAlreadyOccupiedProfile() throws Exception {
        players(true);
        var model = comparison();
        var game = new Game("NETWORK", 8, 4);
        var original = player(true);
        var body = seeded(game, a);
        var legacy = body.deepCopy();
        seat(legacy, 1).put("playerId", original.id.toString());
        var second = seeded(game, b);
        model.expectOrdinary(reference(model, game, a, legacy));
        model.expectOrdinary(reference(model, game, b, second));
        response(game.request(a, body), game, 201, true, "PENDING_PEER", "UNVERIFIED");
        // Recreate an archived first submission with an already occupied opponent seat.
        String json = mapper.writeValueAsString(dto(legacy));
        assertEquals(1, jdbc.update("""
                UPDATE game_submissions SET payload=?::jsonb, payload_hash=sha256(convert_to(?,'UTF8'))
                WHERE game_id=?
                """, json, json, game.id));
        assertEquals(1, jdbc.update("UPDATE game_players SET player_id=? WHERE game_id=? AND seat='BLUE'",
                original.id, game.id));
        response(game.request(b, second), game, 201, true, "MATCHED", "PEER_CONFIRMED");
        game.assertSeat("BLUE", original.id, "PROFILE", 4, "LOSS");
        evaluate(model, game, 2, List.of(), List.of(), "READY");
    }

    @ParameterizedTest
    @ValueSource(strings = {"MISSING_GAME", "BAD_TYPE", "NULL_BODY", "INCOMPLETE"})
    void lockedIncompleteThenIndependent(String fault) throws Exception {
        players(true);
        var model = comparison();
        var broken = new Game("NETWORK", 8, 4);
        var body = seeded(broken, a);
        model.expectOrdinary(reference(model, broken, a, body));
        if (fault.equals("MISSING_GAME")) {
            String json = mapper.writeValueAsString(dto(body));
            jdbc.update("""
                    INSERT INTO game_submissions VALUES (gen_random_uuid(),?,?,?,?,?::jsonb,
                        sha256(convert_to(?,'UTF8')),'PENDING_PEER',now(),now())
                    """, broken.id, account(a), a.id, a.installation, json, json);
            jdbc.update("INSERT INTO game_history_revisions VALUES (?,1)", broken.id);
            assertEquals(0, count(broken, "games"));
        } else {
            response(broken.request(a, body), broken, 201, true, "PENDING_PEER", "UNVERIFIED");
            String bad = switch (fault) {
                case "BAD_TYPE" -> "[]";
                case "NULL_BODY" -> "null";
                case "INCOMPLETE" -> "{}";
                default -> throw new AssertionError();
            };
            assertEquals(1, jdbc.update("UPDATE game_submissions SET payload=?::jsonb WHERE game_id=?", bad, broken.id));
        }
        var good = new Game("NETWORK", 8, 4);
        var next = good.body(b);
        model.expectOrdinary(reference(model, good, b, next));
        response(good.request(b, next), good, 201, true, "PENDING_PEER", "UNVERIFIED");
        for (var game : List.of(broken, good)) {
            assertEquals(0, used(game));
            String expected = game == good ? "READY" : fault.equals("MISSING_GAME") ? "MISSING_GAME" : "BODY";
            var replacement = evaluate(model, game, 1, List.of(), List.of(), expected);
            if (game == broken) assertNull(replacement);
            else assertEquals("200", replacement.decide(b.id, dto(next)));
            assertEquals(game == good ? 1 : 0, used(game));
        }
        response(good.request(b, next), good, 200, true, "PENDING_PEER", "UNVERIFIED");
    }

    private final class Game {
        private final UUID id;
        private final String mode;
        private final int red;
        private final int blue;

        Game(String mode, int red, int blue) {
            this(UUID.randomUUID(), mode, red, blue);
        }

        Game(UUID id, String mode, int red, int blue) {
            this.id = id;
            this.mode = mode;
            this.red = red;
            this.blue = blue;
        }

        ObjectNode body(Player player) {
            ObjectNode body = (ObjectNode) mapper.readTree(networkSubmission(player == a ? "RED" : "BLUE", player.id));
            body.put("mode", mode);
            ObjectNode redSeat = (ObjectNode) body.path("players").get(0);
            ObjectNode blueSeat = (ObjectNode) body.path("players").get(1);
            redSeat.put("score", red).put("outcome", red == blue ? "DRAW" : "WIN");
            blueSeat.put("score", blue).put("outcome", red == blue ? "DRAW" : "LOSS");
            if ("COMPUTER".equals(mode)) {
                body.put("cpuDifficulty", "MEDIUM");
                blueSeat.put("playerType", "CPU");
            }
            return body;
        }

        ResultActions request(Player player, ObjectNode body) throws Exception {
            return mockMvc.perform(put(SUBMISSIONS, id).with(identity(player.subject))
                    .header("X-Squares-Installation-Id", player.installation)
                    .contentType(MediaType.APPLICATION_JSON).content(body.toString()));
        }

        void send(Player player, int http, String state, String verification, Player... peer) throws Exception {
            submit(player, body(player), http, state, verification,
                    peer.length == 0 ? new Player[]{player} : new Player[]{player, peer[0]});
        }

        void submit(Player player, ObjectNode body, int http, String state, String verification,
                    Player... owners) throws Exception {
            checkResponse(request(player, body), http, state, verification);
            stored(state, verification, owners);
        }

        void checkResponse(ResultActions response, int http, String state, String verification) throws Exception {
            response.andExpect(status().is(http))
                    .andExpect(jsonPath("$.gameId").value(id.toString()))
                    .andExpect(jsonPath("$.submissionStatus").value(state))
                    .andExpect(jsonPath("$.verificationStatus").value(verification))
                    .andExpect(jsonPath("$.ranked").value(false));
        }

        void stored(String state, String verification, Player... owners) throws Exception {
            assertEquals(verification, jdbc.queryForObject("""
                    SELECT verification_status FROM games
                    WHERE game_id = ? AND NOT ranked AND canonical_payload ->> 'mode' = ?
                    """, String.class, id, mode));
            assertEquals(owners.length, jdbc.queryForObject(
                    "SELECT count(*) FROM game_submissions WHERE game_id = ?", Integer.class, id));
            for (Player owner : owners) {
                checkResponse(mockMvc.perform(get(SUBMISSIONS, id).with(identity(owner.subject))),
                        200, state, verification);
                assertEquals(state, jdbc.queryForObject("""
                        SELECT status FROM game_submissions
                        WHERE game_id = ? AND submitted_by_player_id = ? AND installation_id = ?
                          AND payload ->> 'submittedBySeat' = ? AND payload ->> 'coreVersion' = '4.5.0'
                        """, String.class, id, owner.id, owner.installation, owner == a ? "RED" : "BLUE"));
            }
            List<Player> submitted = List.of(owners);
            assertSeat("RED", submitted.contains(a) ? a.id : null, "PROFILE", red, red == blue ? "DRAW" : "WIN");
            assertSeat("BLUE", submitted.contains(b) ? b.id : null, "COMPUTER".equals(mode) ? "CPU" : "PROFILE",
                    blue, red == blue ? "DRAW" : "LOSS");
        }

        void assertSeat(String seat, UUID player, String type, int score, String outcome) {
            assertEquals(1, jdbc.queryForObject("""
                    SELECT count(*) FROM game_players WHERE game_id = ? AND seat = ?
                    AND player_id IS NOT DISTINCT FROM ? AND player_type = ? AND score = ? AND outcome = ?
                    """, Integer.class, id, seat, player, type, score, outcome));
        }
    }

    private Stats readStats(Player player) {
        List<Stats> rows = jdbc.query("""
                SELECT games, wins, draws, losses, total_score FROM casual_leaderboard WHERE player_id = ?
                """, (rs, row) -> new Stats(rs.getLong(1), rs.getLong(2), rs.getLong(3),
                rs.getLong(4), rs.getLong(5)), player.id);
        assertEquals(rows.isEmpty() ? 0 : 1, rows.size());
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private void standings(Stats expectedA, Stats expectedB) throws Exception {
        checkStanding(a, expectedA);
        checkStanding(b, expectedB);
    }

    private void checkStanding(Player player, Stats expected) throws Exception {
        assertEquals(expected, readStats(player), player.subject);
        ResultActions own = mockMvc.perform(get("/api/v1/me/leaderboards/casual").with(identity(player.subject)));
        JsonNode entry = publicEntry(player);
        if (expected == null) {
            own.andExpect(status().isNotFound());
            assertNull(entry);
            return;
        }
        String json = own.andExpect(status().isOk())
                .andExpect(jsonPath("$.player.playerId").value(player.id.toString()))
                .andExpect(jsonPath("$.statistics.games").value(expected.games))
                .andExpect(jsonPath("$.statistics.wins").value(expected.wins))
                .andExpect(jsonPath("$.statistics.draws").value(expected.draws))
                .andExpect(jsonPath("$.statistics.losses").value(expected.losses))
                .andExpect(jsonPath("$.statistics.totalScore").value(expected.score))
                .andReturn().getResponse().getContentAsString();
        assertEquals(mapper.readTree(json), entry);
    }

    private JsonNode publicEntry(Player player) throws Exception {
        String cursor = null;
        var seen = new HashSet<String>();
        do {
            var request = get("/api/v1/leaderboards/casual").param("limit", "5");
            if (cursor != null) {
                request.param("cursor", cursor);
            }
            JsonNode page = mapper.readTree(mockMvc.perform(request).andExpect(status().isOk())
                    .andExpect(jsonPath("$.entries").isArray()).andReturn().getResponse().getContentAsString());
            for (JsonNode entry : page.path("entries")) {
                if (player.id.toString().equals(entry.path("player").path("playerId").asText())) {
                    return entry;
                }
            }
            cursor = page.path("nextCursor").asText(null);
            assertTrue(seen.add(cursor), "Repeated leaderboard cursor");
        } while (cursor != null);
        return null;
    }

    private UUID resolvePlayerId(String subject) throws Exception {
        mockMvc.perform(get("/api/v1/me").with(identity(subject)))
                .andExpect(status().isOk());
        return jdbc.queryForObject("""
                SELECT pi.player_id
                FROM player_identities pi
                JOIN account_identities ai ON ai.account_id = pi.account_id
                WHERE ai.issuer = ? AND ai.subject = ?
                """, UUID.class, ISSUER, subject);
    }

    private UUID registerInstallation(String subject) throws Exception {
        UUID installationId = UUID.randomUUID();
        registration(subject, installationId).andExpect(status().isCreated());
        return installationId;
    }

    private ResultActions registration(String subject, UUID installationId) throws Exception {
        return mockMvc.perform(put("/api/v1/me/installations/{installationId}", installationId)
                .with(identity(subject))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"platform":"WINDOWS","appVersion":"4.5.0",
                         "coreVersion":"4.5.0","locale":"cs-CZ"}
                        """));
    }

    private void putProfile(String subject, String handle, String displayName) throws Exception {
        mockMvc.perform(put("/api/v1/me/profile")
                        .with(identity(subject))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"handle":"%s","displayName":"%s"}
                                """.formatted(handle, displayName)))
                .andExpect(status().isCreated());
    }

    private static String networkSubmission(String seat, UUID playerId) {
        String redId = "RED".equals(seat) ? ",\"playerId\":\"" + playerId + "\"" : "";
        String blueId = "BLUE".equals(seat) ? ",\"playerId\":\"" + playerId + "\"" : "";
        return """
                {
                  "rulesVersion":1,"coreVersion":"4.5.0","mode":"NETWORK",
                  "finishReason":"BOARD_FULL","startedAt":"2026-08-03T12:00:00Z",
                  "finishedAt":"2026-08-03T12:02:10Z","rows":5,"columns":5,
                  "thinkingTimeLimitSeconds":120,"totalSeconds":130,
                  "randomInitialEdges":false,"submittedBySeat":"%s",
                  "players":[
                    {"seat":"RED","playerType":"PROFILE"%s,
                     "displayNameSnapshot":"Red","score":8,"thinkingSeconds":60,"outcome":"WIN"},
                    {"seat":"BLUE","playerType":"PROFILE"%s,
                     "displayNameSnapshot":"Blue","score":4,"thinkingSeconds":70,"outcome":"LOSS"}
                  ]
                }
                """.formatted(seat, redId, blueId);
    }

    private RequestPostProcessor identity(String subject) {
        return jwt().jwt(token -> token
                .issuer(ISSUER)
                .subject(subject)
                .audience(List.of("squares-api")));
    }

}
