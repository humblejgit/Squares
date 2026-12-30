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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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

    private static final String RANGES = "application/vnd.squares.leaderboard-ranges+json";
    private static final String JSON = "application/json";
    private static final String OWN = "/api/v1/me/leaderboards/casual";

    private JsonNode negotiated(MockHttpServletRequestBuilder request,
                                String accept, String expected) throws Exception {
        if (accept != null) request.header("Accept", accept);
        var response = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
        assertTrue(MediaType.parseMediaType(response.getContentType()).equalsTypeAndSubtype(MediaType.parseMediaType(expected)));
        assertTrue(response.getHeaders("Vary").stream().anyMatch(value -> value.contains("Accept")));
        return mapper.readTree(response.getContentAsByteArray());
    }

    private List<JsonNode> walk(String type, int limit, int size) throws Exception {
        List<JsonNode> rows = new ArrayList<>();
        var ids = new HashSet<String>();
        String cursor = null;
        do {
            var request = get(BOARD).param("limit", String.valueOf(limit));
            if (cursor != null) request.param("cursor", cursor);
            var page = negotiated(request, type, type);
            assertEquals("casual", page.get("board").asText());
            assertEquals("TOTAL_SCORE", page.get("rankingMetric").asText());
            java.time.Instant.parse(page.get("generatedAt").asText());
            assertEquals(Math.min(size - rows.size(), limit), page.get("entries").size());
            for (var entry : page.get("entries")) {
                assertTrue(ids.add(entry.get("player").get("playerId").asText()));
                rows.add(entry);
                assertEquals(rows.size(), entry.get("rank").asLong());
                for (String key : List.of("rankFrom", "rankTo")) assertEquals(type.equals(RANGES), entry.has(key));
            }
            cursor = page.path("nextCursor").asText(null);
            if (rows.size() == size) assertNull(cursor);
            else assertEquals((type.equals(JSON) ? "v1:" : "ranges1:") + rows.size(),
                    new String(java.util.Base64.getUrlDecoder().decode(cursor), java.nio.charset.StandardCharsets.US_ASCII));
        } while (cursor != null);
        assertEquals(size, rows.size());
        return rows;
    }

    private List<JsonNode> bothFormats(int size) throws Exception {
        var ranges = walk(RANGES, 50, size);
        var plain = walk(JSON, 50, size);
        var expected = standings("ORDER BY row_no");
        assertEquals(size, expected.size());
        for (int i = 0; i < size; i++) {
            var row = ranges.get(i);
            var position = expected.get(i);
            assertEquals(position.from, row.get("rankFrom").asLong());
            assertEquals(position.to, row.get("rankTo").asLong());
            assertEquals(position.id.toString(), row.get("player").get("playerId").asText());
            assertEquals(position.handle, row.get("player").get("handle").asText());
            var copy = (ObjectNode) row.deepCopy();
            copy.remove("rankFrom");
            copy.remove("rankTo");
            assertEquals(plain.get(i), copy);
        }
        for (int limit : List.of(1, 2)) {
            assertEquals(ranges, walk(RANGES, limit, size));
            assertEquals(plain, walk(JSON, limit, size));
        }
        return ranges;
    }

    @Test
    void emptySingleAndNegotiation() throws Exception {
        assertTrue(bothFormats(0).isEmpty());
        mvc.perform(get(OWN).with(identity("solo")).accept(RANGES)).andExpect(status().isNotFound());
        games("solo", 8);
        var only = bothFormats(1).getFirst();
        assertEquals(1, only.get("rankFrom").asInt());
        assertEquals(1, only.get("rankTo").asInt());
        for (String path : List.of(BOARD, OWN)) {
            for (String accept : new String[]{null, "*/*", JSON, RANGES + ";q=0, */*",
                    RANGES + ";q=0.1, application/json;q=0.8", JSON + ", " + RANGES}) {
                var body = negotiated(get(path).with(identity("solo")), accept, JSON);
                assertFalse(body.toString().contains("rankFrom"));
                assertFalse(body.toString().contains("rankTo"));
            }
            for (String accept : List.of(RANGES, JSON + ";q=0.2," + RANGES, JSON + ";q=0,*/*," + RANGES)) {
                var body = negotiated(get(path).with(identity("solo")), accept, RANGES);
                assertEquals(only, path.equals(OWN) ? body : body.get("entries").get(0));
            }
            for (String accept : List.of("text/plain", RANGES + ";q=0", JSON + ";q=0,*/*")) {
                mvc.perform(get(path).with(identity("solo")).header("Accept", accept))
                        .andExpect(status().isNotAcceptable());
            }
            var headerRequest = head(path).accept(RANGES);
            if (path.equals(OWN)) headerRequest.with(identity("solo"));
            mvc.perform(headerRequest).andExpect(status().isOk())
                    .andExpect(content()
                            .contentTypeCompatibleWith(RANGES));
        }
        mvc.perform(get(OWN).accept(RANGES)).andExpect(status().isUnauthorized());
        mvc.perform(head(OWN).accept(RANGES))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/meta").accept(JSON)).andExpect(status().isOk())
                .andExpect(content()
                        .contentTypeCompatibleWith(JSON));
    }

    @Test
    void rangesAcrossRenameAndOldCursors() throws Exception {
        seed();
        var before = bothFormats(7);
        for (String subject : List.of("dana", "ivan")) {
            int index = BEFORE.indexOf(subject);
            assertEquals(before.get(index), negotiated(get(OWN).with(identity(subject))
                    .param("playerId", UUID.randomUUID().toString()), RANGES, RANGES));
            assertEquals(walk(JSON, 50, 7).get(index), own(subject));
        }
        String v1 = page(1, null).get("nextCursor").asText();
        String old = negotiated(get(BOARD).param("limit", "1"), RANGES, RANGES).get("nextCursor").asText();
        for (String type : List.of(JSON, RANGES)) {
            for (String cursor : List.of("!", "x".repeat(513), type.equals(JSON) ? old : v1)) {
                mvc.perform(get(BOARD).accept(type).param("cursor", cursor)).andExpect(status().isBadRequest())
                        .andExpect(content()
                                .contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
            }
            for (String limit : List.of("0", "101", "abc")) {
                mvc.perform(get(BOARD).accept(type).param("limit", limit)).andExpect(status().isBadRequest())
                        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                        .andExpect(jsonPath("$.code").value("validation-failed"));
            }
        }
        profile("dana", "adam", 200);
        var after = bothFormats(7);
        assertEquals(AFTER, after.stream().map(e -> e.get("player").get("handle").asText()).toList());
        for (var entry : before) {
            var updated = after.stream().filter(e -> e.get("player").get("playerId")
                    .equals(entry.get("player").get("playerId"))).findFirst().orElseThrow();
            for (String key : List.of("rankFrom", "rankTo", "statistics")) assertEquals(entry.get(key), updated.get(key));
        }
        assertEquals(before.getFirst().get("player"), negotiated(get(BOARD).param("cursor", old)
                .param("limit", "1"), RANGES, RANGES).get("entries").get(0).get("player"));
    }

    @Test
    void restrictionsPrecedeIncompleteStandings() throws Exception {
        games("solo", 8);
        var original = bothFormats(1);
        UUID account = db.queryForObject("SELECT account_id FROM player_identities", UUID.class);
        db.update("INSERT INTO accounts VALUES (gen_random_uuid(),'DELETED',now(),now())");
        assertEquals("APPLIED", db.queryForObject("""
                SELECT outcome FROM installation_transition(?,(SELECT installation_id FROM installations),
                    'REVOKE',0,gen_random_uuid(),'test','test')
                """, String.class, account));
        assertEquals(walk(JSON, 50, 1).getFirst(), own("solo"));
        assertEquals(original.getFirst(), negotiated(get(OWN).with(identity("solo")), RANGES, RANGES));
        assertEquals(original, bothFormats(1));
        UUID block = UUID.randomUUID();
        assertEquals("CREATED", db.queryForObject("SELECT block_account(?,?,'test','test')",
                String.class, account, block));
        assertEquals(original, bothFormats(1));
        for (String type : List.of(JSON, RANGES)) {
            mvc.perform(get(OWN).with(identity("solo")).accept(type)).andExpect(status().isForbidden())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("account-blocked"));
        }
        assertEquals("UNBLOCKED", db.queryForObject("SELECT unblock_account(?,?,'test','test')",
                String.class, account, block));
        assertEquals(original.getFirst(), negotiated(get(OWN).with(identity("solo")), RANGES, RANGES));
    }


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
        db.update("UPDATE players SET revision=17 WHERE handle IN ('eva','ivan')");
        var legacy = stableBoard(AFTER);
        var previous = bothFormats(7);
        for (String handle : List.of("eva", "ivan")) {
            UUID player = db.queryForObject("SELECT player_id FROM players WHERE handle=?", UUID.class, handle);
            UUID account = db.queryForObject("SELECT account_id FROM player_identities WHERE player_id=?", UUID.class, player);
            db.update("INSERT INTO account_removals(request_id,account_id) VALUES (gen_random_uuid(),?)", account);
            db.update("UPDATE account_removals SET phase='PROCESSING' WHERE account_id=?", account);
            db.update("UPDATE accounts SET status='DELETED' WHERE account_id=?", account);
            assertTrue(standings("WHERE player_id=? OR handle=?", player, handle).isEmpty());
            for (String type : List.of(JSON, RANGES)) {
                mvc.perform(get(BOARD).accept(type)).andExpect(status().isServiceUnavailable())
                        .andExpect(content()
                                .contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
                mvc.perform(get(OWN).with(identity("boris")).accept(type)).andExpect(status().isServiceUnavailable());
                mvc.perform(head(BOARD).accept(type)).andExpect(status().isServiceUnavailable());
                mvc.perform(head(OWN).with(identity(handle)).accept(type)).andExpect(status().isForbidden());
                mvc.perform(get(OWN).with(identity(handle)).accept(type)).andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.code")
                                .value("account-deleted"));
            }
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
        var visible = bothFormats(7);
        var visibleV1 = walk(JSON, 2, 7);
        for (int i = 0; i < 7; i++) {
            var old = previous.get(i);
            String handle = AFTER.get(i);
            boolean removed = handle.equals("eva") || handle.equals("ivan");
            String name = removed ? names.get(handle.equals("eva") ? 0 : 1) : handle;
            var current = visible.stream().filter(e -> name.equals(e.get("player").get("handle").asText()))
                    .findFirst().orElseThrow();
            for (String key : List.of("statistics", "rankFrom", "rankTo")) assertEquals(old.get(key), current.get(key));
            if (removed) {
                for (String field : List.of("handle", "displayName", "playerId", "createdAt")) {
                    String value = old.get("player").get(field).asText();
                    assertFalse(visible.toString().contains("\"" + value + "\""));
                    assertFalse(visibleV1.toString().contains("\"" + value + "\""));
                }
                assertEquals(17, old.get("player").get("revision").asLong());
                assertEquals(name, current.get("player").get("displayName").asText());
                assertEquals(1, current.get("player").get("revision").asLong());
                assertEquals("2000-01-01T00:00:00Z", current.get("player").get("createdAt").asText());
            } else {
                assertEquals(legacy.get(i).get("player"), current.get("player"));
            }
        }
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
