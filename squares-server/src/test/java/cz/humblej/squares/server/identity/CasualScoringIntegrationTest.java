package cz.humblej.squares.server.identity;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

    private final class Game {
        private final UUID id = UUID.randomUUID();
        private final String mode;
        private final int red;
        private final int blue;

        Game(String mode, int red, int blue) {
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
        mockMvc.perform(put("/api/v1/me/installations/{installationId}", installationId)
                        .with(identity(subject))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"platform":"WINDOWS","appVersion":"4.5.0",
                                 "coreVersion":"4.5.0","locale":"cs-CZ"}
                                """))
                .andExpect(status().isCreated());
        return installationId;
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
