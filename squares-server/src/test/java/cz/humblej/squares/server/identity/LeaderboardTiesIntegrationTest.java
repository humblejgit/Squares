package cz.humblej.squares.server.identity;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// Exact positions require a board independent of every other test's submissions.
@ExtendWith(ContextShutdownCheck.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest
@Testcontainers
@Transactional
@Import(IdentityApiIntegrationTest.TestJwtConfiguration.class)
class LeaderboardTiesIntegrationTest {
    private static final String ISSUER = "https://identity.squares.test";
    private static final String BOARD = "/api/v1/leaderboards/casual";
    private static final List<String> BEFORE = List.of("boris", "dana", "eva", "filip", "hana", "ivan", "jan");
    private static final List<String> AFTER = List.of("adam", "boris", "eva", "filip", "hana", "ivan", "jan");

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("humblej.identity.oidc.issuer", () -> ISSUER);
        registry.add("humblej.identity.oidc.audience", () -> "squares-api");
        registry.add("humblej.identity.oidc.jwk-set-uri", () -> ISSUER + "/jwks");
    }

    @Autowired private ObjectMapper mapper;
    private MockMvc mvc;

    @Autowired private org.springframework.jdbc.core.JdbcTemplate db;

    private record Position(long row, long from, long to, UUID id, String handle, long score, long wins, long games) {}

    private List<Position> standings(String suffix, Object... args) {
        return db.query("SELECT * FROM casual_public_standings " + suffix, (rs, i) ->
                new Position(rs.getLong("row_no"), rs.getLong("rank_from"), rs.getLong("rank_to"),
                        rs.getObject("player_id", UUID.class), rs.getString("handle"),
                        rs.getLong("total_score"), rs.getLong("wins"), rs.getLong("games")), args);
    }

    private Map<UUID, List<Long>> checkPositions(List<String> handles) {
        var all = standings("ORDER BY row_no");
        assertEquals(handles, all.stream().map(Position::handle).toList());
        assertEquals(7, all.stream().map(Position::id).distinct().count());
        for (int limit : List.of(1, 2)) {
            var paged = new ArrayList<Position>();
            for (int offset = 0; offset < 7; offset += limit) {
                var page = standings("WHERE row_no > ? ORDER BY row_no LIMIT ?", offset, limit);
                assertEquals(Math.min(limit, 7 - offset), page.size());
                paged.addAll(page);
            }
            assertEquals(all, paged);
            assertTrue(standings("WHERE row_no > 7").isEmpty());
        }
        long[] lower = {1,1,1,4,5,5,7};
        long[] upper = {3,3,3,4,6,6,7};
        long[] games = {3,3,3,2,4,4,3};
        long[] wins = {2,2,2,2,1,1,3};
        var result = new java.util.HashMap<UUID, List<Long>>();
        for (int i = 0; i < 7; i++) {
            var p = all.get(i);
            assertEquals(new Position(i + 1, lower[i], upper[i], p.id, handles.get(i),
                    i == 6 ? 23 : 24, wins[i], games[i]), p);
            assertTrue(p.from <= p.row && p.row <= p.to);
            assertEquals(List.of(p), standings("WHERE player_id=?", p.id));
            UUID internal = db.queryForObject("""
                    SELECT coalesce((SELECT player_id FROM removal_aliases WHERE public_id=?),?::uuid)
                    """, UUID.class, p.id, p.id);
            assertNull(result.put(internal, List.of(p.from, p.to, p.score, p.wins, p.games)));
        }
        return result;
    }

    @Test
    void v9EmptyAndSingle() throws Exception {
        assertTrue(standings("").isEmpty());
        games("solo", 8);
        var only = standings("").getFirst();
        assertEquals(List.of(new Position(1, 1, 1, only.id, "solo", 8, 1, 1)), standings(""));
        assertTrue(db.queryForObject("""
                SELECT pg_typeof(row_no)='bigint'::regtype AND pg_typeof(rank_from)='bigint'::regtype
                  AND pg_typeof(rank_to)='bigint'::regtype FROM casual_public_standings
                """, Boolean.class));
    }

    @Test
    void v9GlobalRangesSurviveRenameAndTwoAliases() throws Exception {
        seed();
        var original = checkPositions(BEFORE);
        profile("dana", "adam", 200);
        assertEquals(original, checkPositions(AFTER));
        var legacy = stableBoard(AFTER);
        for (String handle : List.of("eva", "ivan")) {
            UUID player = db.queryForObject("SELECT player_id FROM players WHERE handle=?", UUID.class, handle);
            UUID account = db.queryForObject("SELECT account_id FROM player_identities WHERE player_id=?", UUID.class, player);
            db.update("INSERT INTO account_removals(request_id,account_id) VALUES (gen_random_uuid(),?)", account);
            db.update("UPDATE account_removals SET phase='PROCESSING' WHERE account_id=?", account);
            db.update("UPDATE accounts SET status='DELETED' WHERE account_id=?", account);
            assertTrue(standings("WHERE player_id=? OR handle=?", player, handle).isEmpty());
            db.update("INSERT INTO removal_aliases(player_id,account_id) VALUES (?,?)", player, account);
            assertTrue(standings("WHERE player_id=? OR handle=?", player, handle).isEmpty());
            assertTrue(db.queryForObject("""
                    SELECT s.handle=a.public_handle AND s.display_name=a.public_handle AND s.revision=1
                       AND s.created_at=timestamptz '2000-01-01 00:00Z' AND s.player_id<>a.player_id
                    FROM casual_public_standings s JOIN removal_aliases a ON s.player_id=a.public_id
                    WHERE a.player_id=?
                    """, Boolean.class, player));
        }
        var names = db.queryForList("""
                SELECT public_handle FROM removal_aliases JOIN players USING(player_id) ORDER BY handle
                """, String.class);
        assertNotEquals(names.getFirst(), names.getLast());
        assertEquals(original, checkPositions(List.of("adam", names.getFirst(), "boris", "filip",
                names.getLast(), "hana", "jan")));
        assertEquals(legacy, stableBoard(AFTER));
    }

    @BeforeEach
    void setup(@Autowired WebApplicationContext context) {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    private RequestPostProcessor identity(String subject) {
        return jwt().jwt(token -> token.issuer(ISSUER).subject(subject).audience(List.of("squares-api")));
    }

    private UUID profile(String subject, String handle, int expectedStatus) throws Exception {
        var response = mvc.perform(put("/api/v1/me/profile").with(identity(subject))
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.createObjectNode().put("handle", handle).put("displayName", subject).toString()))
                .andExpect(status().is(expectedStatus)).andReturn().getResponse();
        return UUID.fromString(mapper.readTree(response.getContentAsByteArray()).get("playerId").asText());
    }

    // Negative scores below denote losses. The submitted score itself is always positive.
    private void games(String subject, int... scores) throws Exception {
        UUID player = profile(subject, subject, 201);
        UUID device = UUID.randomUUID();
        mvc.perform(put("/api/v1/me/installations/{id}", device).with(identity(subject))
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"platform":"WINDOWS","appVersion":"4.7.1","coreVersion":"4.7.1","locale":"cs-CZ"}
                    """)).andExpect(status().isCreated());
        for (int score : scores) {
            var body = (ObjectNode) mapper.readTree(IdentityApiIntegrationTest.localSubmission(player, Math.abs(score)));
            body.put("coreVersion", "4.7.1");
            if (score < 0) {
                ((ObjectNode) body.get("players").get(0)).put("outcome", "LOSS");
                ((ObjectNode) body.get("players").get(1)).put("score", 10).put("outcome", "WIN");
            }
            mvc.perform(put("/api/v1/me/game-submissions/{id}", UUID.randomUUID()).with(identity(subject))
                    .header("X-Squares-Installation-Id", device)
                    .contentType(MediaType.APPLICATION_JSON).content(body.toString())).andExpect(status().isCreated());
        }
    }

    private void seed() throws Exception {
        for (String name : List.of("eva", "dana", "boris")) games(name, 8, 8, -8);
        games("filip", 12, 12);
        games("ivan", 6, -6, -6, -6);
        games("hana", 6, -6, -6, -6);
        games("jan", 7, 8, 8);
    }

    private JsonNode page(int limit, String cursor) throws Exception {
        var request = get(BOARD).param("limit", String.valueOf(limit));
        if (cursor != null) request.param("cursor", cursor);
        return mapper.readTree(mvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
    }

    private List<JsonNode> traverse(int limit, int size) throws Exception {
        List<JsonNode> rows = new ArrayList<>();
        var ids = new HashSet<String>();
        String cursor = null;
        do {
            JsonNode page = page(limit, cursor);
            JsonNode entries = page.get("entries");
            assertEquals(Math.min(limit, size - rows.size()), entries.size());
            for (var entry : entries) {
                assertTrue(ids.add(entry.get("player").get("playerId").asText()), "Repeated player");
                rows.add(entry);
            }
            cursor = page.path("nextCursor").asText(null);
            if (rows.size() == size) assertNull(cursor);
            else assertTrue(cursor != null && !cursor.isBlank());
        } while (cursor != null);
        assertEquals(size, rows.size());
        return rows;
    }

    private JsonNode own(String subject) throws Exception {
        return mapper.readTree(mvc.perform(get("/api/v1/me/leaderboards/casual").with(identity(subject)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    @Test
    void emptyAndSinglePlayerBoardsHaveNoContinuation() throws Exception {
        assertTrue(traverse(1, 0).isEmpty());
        games("solo", 8);
        var only = traverse(1, 1).getFirst();
        assertEquals(1, only.get("rank").asLong());
        assertEquals(only, own("solo"));
    }

    private List<JsonNode> stableBoard(List<String> handles) throws Exception {
        var rows = traverse(50, handles.size());
        assertEquals(handles, rows.stream().map(row -> row.get("player").get("handle").asText()).toList());
        assertEquals(rows, traverse(1, handles.size()));
        assertEquals(rows, traverse(2, handles.size()));
        return rows;
    }

    private Map<String, JsonNode> statistics(List<JsonNode> rows) {
        return rows.stream().collect(java.util.stream.Collectors.toMap(
                row -> row.get("player").get("playerId").asText(), row -> row.get("statistics")));
    }

    @Test
    void renamePreservesEveryPlayersStatisticsAndCompletePages() throws Exception {
        seed();
        var rows = stableBoard(BEFORE);
        int[] scores = {24, 24, 24, 24, 24, 24, 23};
        int[] wins = {2, 2, 2, 2, 1, 1, 3};
        int[] games = {3, 3, 3, 2, 4, 4, 3};
        for (int i = 0; i < rows.size(); i++) {
            var stats = rows.get(i).get("statistics");
            assertEquals(scores[i], stats.get("totalScore").asInt());
            assertEquals(wins[i], stats.get("wins").asInt());
            assertEquals(games[i], stats.get("games").asInt());
            assertEquals(games[i] - wins[i], stats.get("losses").asInt());
            assertEquals(0, stats.get("draws").asInt());
            assertEquals(100.0 * wins[i] / games[i], stats.get("winPercentage").asDouble(), 0.000001);
        }
        assertEquals(rows.get(1), own("dana"));
        UUID renamed = profile("dana", "adam", 200);
        assertEquals(rows.get(1).get("player").get("playerId").asText(), renamed.toString());
        var after = stableBoard(AFTER);
        assertEquals(statistics(rows), statistics(after));
        assertEquals(after.get(0), own("dana"));
        assertEquals(after.get(1), own("boris"));
    }

    @Test
    void characterizeOrdinalRanksAndOldCursorAcrossRename() throws Exception {
        seed();
        var first = page(1, null);
        String oldCursor = first.get("nextCursor").asText();
        assertEquals("boris", first.get("entries").get(0).get("player").get("handle").asText());
        for (String subject : List.of("dana", "boris")) {
            var rows = traverse(2, 7);
            for (int i = 0; i < rows.size(); i++) assertEquals(i + 1, rows.get(i).get("rank").asLong());
            assertEquals(2, own(subject).get("rank").asLong());
            if (subject.equals("dana")) profile("dana", "adam", 200);
        }
        // The cursor stores a position, not a snapshot. Boris appears twice and Adam is missed.
        assertEquals("boris", page(1, oldCursor).get("entries").get(0).get("player").get("handle").asText());
    }
}
