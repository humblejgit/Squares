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
