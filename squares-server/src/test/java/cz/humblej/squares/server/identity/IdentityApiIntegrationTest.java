package cz.humblej.squares.server.identity;

import java.net.Socket;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(ContextShutdownCheck.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "spring.datasource.hikari.maximum-pool-size=8",
        "humblej.identity.block-expiry-delay=PT1H"})
@Testcontainers
@Import({IdentityApiIntegrationTest.TestJwtConfiguration.class, IdentityApiIntegrationTest.TestLeaderboard.class})
class IdentityApiIntegrationTest {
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

    @Value("${local.server.port}")
    private int port;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders
                .webAppContextSetup(applicationContext)
                .apply(springSecurity())
                .build();
    }

    private static final List<String> PUBLIC_READS = List.of(
            "/api/v1/meta", "/api/v1/leaderboards/casual", "/actuator/health");

    @Test
    void publicReadsSupportGetAndBodylessHead() throws Exception {
        mockMvc.perform(get("/api/v1/meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.apiVersion").value("v1"))
                .andExpect(jsonPath("$.minimumWindowsVersion").value("4.3.0"))
                .andExpect(jsonPath("$.minimumAndroidVersion").value("1.0.0"));
        mockMvc.perform(get("/api/v1/leaderboards/casual").param("limit", "1"))
                .andExpect(status().isOk());
        var health = mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertEquals(mapper.readTree("{\"status\":\"UP\"}"), mapper.readTree(health.getContentAsByteArray()));
        for (String path : PUBLIC_READS) {
            mockMvc.perform(request(HttpMethod.HEAD, path)).andExpect(status().isOk());
            assertHeadOnWire(path);
        }
    }

    // MockMvc captures the bytes MVC writes before the servlet container suppresses a HEAD body.
    private void assertHeadOnWire(String path) throws Exception {
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10000);
            String request = "HEAD " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + port
                    + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            assertTrue(response.startsWith("HTTP/1.1 200 "), path);
            int end = response.indexOf("\r\n\r\n");
            assertTrue(end >= 0, path);
            assertEquals(end + 4, response.length(), path);
        }
    }

    @Test
    void unhealthyStatusIsNotMasked() throws Exception {
        TestHealthIndicator indicator = applicationContext.getBean(TestHealthIndicator.class);
        indicator.down = true;
        try {
            var health = mockMvc.perform(get("/actuator/health"))
                    .andExpect(status().isServiceUnavailable()).andReturn().getResponse();
            assertEquals(mapper.readTree("{\"status\":\"DOWN\"}"), mapper.readTree(health.getContentAsByteArray()));
        } finally {
            indicator.down = false;
        }
    }

    static class TestHealthIndicator implements HealthIndicator {
        volatile boolean down;

        @Override
        public Health health() {
            return down ? Health.down().withDetail("internal", "test-only").build() : Health.up().build();
        }
    }

    @Test
    void anonymousWritesAreRejectedBeforeDispatch() throws Exception {
        for (String path : PUBLIC_READS) {
            for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE)) {
                expectUnauthorized(method, path);
            }
        }
        expectUnauthorized(HttpMethod.PUT, "/api/v1/me/profile");
        expectUnauthorized(HttpMethod.PUT, "/api/v1/me/installations/" + UUID.randomUUID());
        expectUnauthorized(HttpMethod.PUT, "/api/v1/me/game-submissions/" + UUID.randomUUID());
    }

    @Test
    void onlyTheExplicitLeaderboardIsPublic() throws Exception {
        for (String path : List.of("/api/v1/me", "/api/v1/me/profile", "/api/v1/me/leaderboards/casual",
                "/api/v1/leaderboards/novy-test")) {
            expectUnauthorized(HttpMethod.GET, path);
        }
        mockMvc.perform(get("/api/v1/leaderboards/novy-test").with(identity("test-reader")))
                .andExpect(status().isOk()).andExpect(content().string("protected"));
    }

    @Test
    void probesRequireAuthenticationAndInfoIsNotExposed() throws Exception {
        for (String probe : List.of("liveness", "readiness")) {
            String path = "/actuator/health/" + probe;
            expectUnauthorized(HttpMethod.GET, path);
            mockMvc.perform(get(path).with(identity("test-reader")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
        }
        expectUnauthorized(HttpMethod.GET, "/actuator/info");
        mockMvc.perform(get("/actuator/info").with(identity("test-reader")))
                .andExpect(status().isNotFound());
    }

    private void expectUnauthorized(HttpMethod method, String path) throws Exception {
        for (boolean english : List.of(false, true)) {
            var builder = request(method, path);
            if (english) {
                builder.header("Accept-Language", "en");
            }
            mockMvc.perform(builder)
                    .andExpect(status().isUnauthorized())
                    .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("unauthorized"))
                    .andExpect(jsonPath("$.title").value(english
                            ? "Authentication required" : "Vyžadováno přihlášení"))
                    .andExpect(result -> assertNull(result.getHandler()));
        }
    }

    @RestController
    static class TestLeaderboard {
        @GetMapping("/api/v1/leaderboards/novy-test")
        String read() {
            return "protected";
        }
    }

    @Test
    void rejectsUnauthenticatedRequest() throws Exception {
        mockMvc.perform(get("/api/v1/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Content-Type", MediaType.APPLICATION_PROBLEM_JSON_VALUE))
                .andExpect(jsonPath("$.title").value("Vyžadováno přihlášení"))
                .andExpect(jsonPath("$.detail").value("Je vyžadován platný přístupový token."))
                .andExpect(jsonPath("$.code").value("unauthorized"));
    }

    @Test
    void localizesProblemResponseFromAcceptLanguage() throws Exception {
        mockMvc.perform(get("/api/v1/me").header("Accept-Language", "en"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.title").value("Authentication required"))
                .andExpect(jsonPath("$.detail").value("A valid access token is required."))
                .andExpect(jsonPath("$.code").value("unauthorized"));
    }

    @Test
    void createsAccountAndIdentityOnFirstAuthenticatedRequest() throws Exception {
        String subject = unique("first-login");

        mockMvc.perform(get("/api/v1/me").with(identity(subject)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.playerId").isNotEmpty())
                .andExpect(jsonPath("$.onboardingRequired").doesNotExist())
                .andExpect(jsonPath("$.player").doesNotExist())
                .andExpect(jsonPath("$.createdAt").isNotEmpty());

        mockMvc.perform(get("/api/v1/me/profile").with(identity(subject)))
                .andExpect(status().isNotFound());

        assertEquals(1, count("""
                SELECT count(*)
                FROM account_identities
                WHERE issuer = ? AND subject = ?
                """, ISSUER, subject));
        assertEquals(1, count("""
                SELECT count(*)
                FROM player_identities pi
                JOIN account_identities ai ON ai.account_id = pi.account_id
                WHERE ai.issuer = ? AND ai.subject = ?
                """, ISSUER, subject));
    }

    @Test
    void profileEndpointCanProvisionIdentityDirectly() throws Exception {
        String subject = unique("profile-first");

        mockMvc.perform(get("/api/v1/me/profile").with(identity(subject)))
                .andExpect(status().isNotFound());

        assertEquals(1, count("""
                SELECT count(*)
                FROM player_identities pi
                JOIN account_identities ai ON ai.account_id = pi.account_id
                WHERE ai.issuer = ? AND ai.subject = ?
                """, ISSUER, subject));
    }

    @Test
    void concurrentFirstLoginCreatesExactlyOneAccount() throws Exception {
        String subject = unique("concurrent");
        int accountCountBefore = count("SELECT count(*) FROM accounts");
        int workers = 8;
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(workers);

        try {
            List<Future<Integer>> responses = java.util.stream.IntStream.range(0, workers)
                    .mapToObj(index -> executor.submit(() -> {
                        ready.countDown();
                        assertTrue(start.await(10, TimeUnit.SECONDS));
                        return mockMvc.perform(get("/api/v1/me").with(identity(subject)))
                                .andReturn()
                                .getResponse()
                                .getStatus();
                    }))
                    .toList();

            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            for (Future<Integer> response : responses) {
                assertEquals(200, response.get(20, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        assertEquals(accountCountBefore + 1, count("SELECT count(*) FROM accounts"));
        assertEquals(1, count("""
                SELECT count(*)
                FROM account_identities
                WHERE issuer = ? AND subject = ?
                """, ISSUER, subject));
    }

    @Test
    void unconfiguredServerAllowsProfilesButCannotReserve(@Autowired HandleRegistry registry) throws Exception {
        String subject = unique("legacy");
        putProfile(subject, "legacy-available", "Legacy");
        mockMvc.perform(put("/api/v1/me/profile").with(identity(subject))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"handle\":\"legacy-new\",\"displayName\":\"Legacy\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(2));
        org.junit.jupiter.api.Assertions.assertThrows(HandleKeys.Unavailable.class,
                () -> registry.reserve("legacy-unused"));
        assertEquals(0, count("SELECT count(*) FROM reserved_handles"));
    }

    @Test
    void createsAndIdempotentlyReplacesOwnProfile() throws Exception {
        String subject = unique("profile");
        String handle = unique("player").substring(0, 20);
        String body = """
                {"handle":"%s","displayName":"Jan"}
                """.formatted(handle);

        mockMvc.perform(put("/api/v1/me/profile")
                        .with(identity(subject))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.handle").value(handle))
                .andExpect(jsonPath("$.displayName").value("Jan"))
                .andExpect(jsonPath("$.revision").value(1));

        mockMvc.perform(put("/api/v1/me/profile")
                        .with(identity(subject))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.revision").value(1));

        mockMvc.perform(get("/api/v1/me/profile").with(identity(subject)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.handle").value(handle));
    }

    @Test
    void returnsConflictWhenTwoAccountsChooseSameHandle() throws Exception {
        String handle = unique("shared").substring(0, 20);
        String firstSubject = unique("owner-a");
        String secondSubject = unique("owner-b");
        String body = """
                {"handle":"%s","displayName":"Shared name"}
                """.formatted(handle);

        mockMvc.perform(put("/api/v1/me/profile")
                        .with(identity(firstSubject))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated());

        mockMvc.perform(put("/api/v1/me/profile")
                        .with(identity(secondSubject))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("handle-unavailable"));

        assertEquals(1, count("""
                SELECT count(*)
                FROM account_identities
                WHERE issuer = ? AND subject = ?
                """, ISSUER, secondSubject));
    }

    @Test
    void createsAndUpdatesInstallationIdempotently() throws Exception {
        String subject = unique("installation");
        UUID installationId = UUID.randomUUID();
        String initial = """
                {"platform":"WINDOWS","appVersion":"4.4.0",
                 "coreVersion":"4.4.0","locale":"cs-CZ"}
                """;

        mockMvc.perform(put("/api/v1/me/installations/{installationId}", installationId)
                        .with(identity(subject))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(initial))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location",
                        "/api/v1/me/installations/" + installationId))
                .andExpect(jsonPath("$.installationId").value(installationId.toString()))
                .andExpect(jsonPath("$.platform").value("WINDOWS"))
                .andExpect(jsonPath("$.appVersion").value("4.4.0"));

        String update = """
                {"platform":"WINDOWS","appVersion":"4.4.1",
                 "coreVersion":"4.4.0","locale":"en-US"}
                """;
        mockMvc.perform(put("/api/v1/me/installations/{installationId}", installationId)
                        .with(identity(subject))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(update))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.installationId").value(installationId.toString()))
                .andExpect(jsonPath("$.appVersion").value("4.4.1"))
                .andExpect(jsonPath("$.locale").value("en-US"));

        assertEquals(1, count("SELECT count(*) FROM installations WHERE installation_id = ?",
                installationId));
        assertEquals(1, count("""
                SELECT count(*)
                FROM player_identities pi
                JOIN account_identities ai ON ai.account_id = pi.account_id
                WHERE ai.issuer = ? AND ai.subject = ?
                """, ISSUER, subject));
    }

    @Test
    void rejectsInvalidInstallationMetadata() throws Exception {
        String subject = unique("invalid-installation");
        UUID installationId = UUID.randomUUID();
        String invalid = """
                {"platform":"LINUX","appVersion":"snapshot",
                 "coreVersion":"4.4","locale":"x"}
                """;

        mockMvc.perform(put("/api/v1/me/installations/{installationId}", installationId)
                        .with(identity(subject))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalid))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("Neplatný požadavek"))
                .andExpect(jsonPath("$.detail").value("Požadavek obsahuje neplatná pole."))
                .andExpect(jsonPath("$.code").value("validation-failed"))
                .andExpect(jsonPath("$.violations").isArray());

        assertEquals(0, count(
                "SELECT count(*) FROM installations WHERE installation_id = ?",
                installationId));
    }

    @Test
    void storesGameSubmissionIdempotentlyAndReturnsItsStatus() throws Exception {
        String subject = unique("submission");
        UUID playerId = resolvePlayerId(subject);
        UUID installationId = registerInstallation(subject);
        UUID gameId = UUID.randomUUID();
        String body = localSubmission(playerId, 8);

        mockMvc.perform(put("/api/v1/me/game-submissions/{gameId}", gameId)
                        .with(identity(subject))
                        .header("X-Squares-Installation-Id", installationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.gameId").value(gameId.toString()))
                .andExpect(jsonPath("$.submissionStatus").value("ACCEPTED"))
                .andExpect(jsonPath("$.verificationStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.ranked").value(false));

        mockMvc.perform(put("/api/v1/me/game-submissions/{gameId}", gameId)
                        .with(identity(subject))
                        .header("X-Squares-Installation-Id", installationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.submissionStatus").value("ACCEPTED"));

        mockMvc.perform(get("/api/v1/me/game-submissions/{gameId}", gameId)
                        .with(identity(subject)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.submissionStatus").value("ACCEPTED"));

        assertEquals(1, count("SELECT count(*) FROM game_submissions WHERE game_id = ?", gameId));
        assertEquals(1, count("SELECT count(*) FROM games WHERE game_id = ?", gameId));
    }

    @Test
    void retryAfterUpgradePreservesOriginalSubmissionAndStillRejectsScoreChanges() throws Exception {
        String subject = unique("upgraded");
        UUID playerId = resolvePlayerId(subject);
        UUID installationId = registerInstallation(subject);
        UUID gameId = UUID.randomUUID();
        String original = localSubmission(playerId, 8);
        submit(subject, installationId, gameId, original, 201);
        submit(subject, installationId, gameId, original.replace("4.5.0", "4.6.1"), 200);
        submit(subject, installationId, gameId,
                localSubmission(playerId, 9).replace("4.5.0", "4.6.1"), 409);
        assertEquals("4.5.0", jdbc.queryForObject(
                "SELECT payload ->> 'coreVersion' FROM game_submissions WHERE game_id = ?",
                String.class, gameId));
    }

    @Test
    void peerComparisonIgnoresOnlyBuildChanges() throws Exception {
        String red = unique("red");
        String blue = unique("blue");
        UUID redId = resolvePlayerId(red);
        UUID blueId = resolvePlayerId(blue);
        UUID redInstallation = registerInstallation(red);
        UUID blueInstallation = registerInstallation(blue);
        String otherBuild = networkSubmission("BLUE", blueId).replace("4.5.0", "4.6.1");
        for (boolean changeResult : new boolean[]{false, true}) {
            UUID gameId = UUID.randomUUID();
            submit(red, redInstallation, gameId, networkSubmission("RED", redId), 201);
            submit(blue, blueInstallation, gameId,
                    changeResult ? otherBuild.replace("score\":8", "score\":9") : otherBuild, 201);
            assertEquals(changeResult ? "CONFLICTED" : "PEER_CONFIRMED", jdbc.queryForObject(
                    "SELECT verification_status FROM games WHERE game_id = ?", String.class, gameId));
        }
    }

    @Test
    void rejectsDifferentPayloadForSamePlayerAndGame() throws Exception {
        String subject = unique("submission-conflict");
        UUID playerId = resolvePlayerId(subject);
        UUID installationId = registerInstallation(subject);
        UUID gameId = UUID.randomUUID();

        submit(subject, installationId, gameId, localSubmission(playerId, 8), 201);
        mockMvc.perform(put("/api/v1/me/game-submissions/{gameId}", gameId)
                        .with(identity(subject))
                        .header("X-Squares-Installation-Id", installationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(localSubmission(playerId, 9)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("submission-payload-conflict"));
    }

    @Test
    void matchesEqualNetworkSubmissionsFromBothPlayers() throws Exception {
        String redSubject = unique("network-red");
        String blueSubject = unique("network-blue");
        UUID redPlayerId = resolvePlayerId(redSubject);
        UUID bluePlayerId = resolvePlayerId(blueSubject);
        UUID redInstallation = registerInstallation(redSubject);
        UUID blueInstallation = registerInstallation(blueSubject);
        UUID gameId = UUID.randomUUID();

        mockMvc.perform(put("/api/v1/me/game-submissions/{gameId}", gameId)
                        .with(identity(redSubject))
                        .header("X-Squares-Installation-Id", redInstallation)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(networkSubmission("RED", redPlayerId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.submissionStatus").value("PENDING_PEER"));

        mockMvc.perform(put("/api/v1/me/game-submissions/{gameId}", gameId)
                        .with(identity(blueSubject))
                        .header("X-Squares-Installation-Id", blueInstallation)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(networkSubmission("BLUE", bluePlayerId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.submissionStatus").value("MATCHED"))
                .andExpect(jsonPath("$.verificationStatus").value("PEER_CONFIRMED"));

        mockMvc.perform(get("/api/v1/me/game-submissions/{gameId}", gameId)
                        .with(identity(redSubject)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.submissionStatus").value("MATCHED"))
                .andExpect(jsonPath("$.verificationStatus").value("PEER_CONFIRMED"));
    }

    @Test
    void rejectsUnregisteredInstallationAndInvalidDomainResult() throws Exception {
        String subject = unique("invalid-submission");
        UUID playerId = resolvePlayerId(subject);
        UUID gameId = UUID.randomUUID();

        mockMvc.perform(put("/api/v1/me/game-submissions/{gameId}", gameId)
                        .with(identity(subject))
                        .header("X-Squares-Installation-Id", UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(localSubmission(playerId, 8)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("installation-not-registered"));

        UUID installationId = registerInstallation(subject);
        String invalid = localSubmission(playerId, 8)
                .replace("\"outcome\":\"WIN\"", "\"outcome\":\"DRAW\"");
        mockMvc.perform(put("/api/v1/me/game-submissions/{gameId}", gameId)
                        .with(identity(subject))
                        .header("X-Squares-Installation-Id", installationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalid))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-game-submission"));

        String forgedOpponent = localSubmission(playerId, 8).replace(
                "\"playerType\":\"GUEST\",\"displayNameSnapshot\":\"Blue\"",
                "\"playerType\":\"PROFILE\",\"playerId\":\""
                        + UUID.randomUUID()
                        + "\",\"displayNameSnapshot\":\"Blue\"");
        mockMvc.perform(put("/api/v1/me/game-submissions/{gameId}", UUID.randomUUID())
                        .with(identity(subject))
                        .header("X-Squares-Installation-Id", installationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(forgedOpponent))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-game-submission"));
    }

    @Test
    void returnsPaginatedCasualLeaderboardAndOwnPlacement() throws Exception {
        String firstSubject = unique("leader-first");
        String secondSubject = unique("leader-second");
        String thirdSubject = unique("leader-third");
        UUID firstPlayer = resolvePlayerId(firstSubject);
        UUID secondPlayer = resolvePlayerId(secondSubject);
        UUID thirdPlayer = resolvePlayerId(thirdSubject);
        String firstHandle = unique("alpha").substring(0, 20);
        String secondHandle = unique("bravo").substring(0, 20);
        String thirdHandle = unique("charlie").substring(0, 20);
        putProfile(firstSubject, firstHandle, "Alpha");
        putProfile(secondSubject, secondHandle, "Bravo");
        putProfile(thirdSubject, thirdHandle, "Charlie");
        UUID firstInstallation = registerInstallation(firstSubject);
        UUID secondInstallation = registerInstallation(secondSubject);
        UUID thirdInstallation = registerInstallation(thirdSubject);

        submit(firstSubject, firstInstallation, UUID.randomUUID(),
                localSubmission(firstPlayer, 20), 201);
        submit(firstSubject, firstInstallation, UUID.randomUUID(),
                localSubmission(firstPlayer, 20), 201);
        submit(secondSubject, secondInstallation, UUID.randomUUID(),
                localSubmission(secondPlayer, 35), 201);
        submit(thirdSubject, thirdInstallation, UUID.randomUUID(),
                localSubmission(thirdPlayer, 40), 201);

        String firstPage = mockMvc.perform(get("/api/v1/leaderboards/casual")
                        .param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.board").value("casual"))
                .andExpect(jsonPath("$.rankingMetric").value("TOTAL_SCORE"))
                .andExpect(jsonPath("$.entries.length()").value(2))
                .andExpect(jsonPath("$.entries[0].rank").value(1))
                .andExpect(jsonPath("$.entries[0].player.handle").value(firstHandle))
                .andExpect(jsonPath("$.entries[0].statistics.games").value(2))
                .andExpect(jsonPath("$.entries[0].statistics.totalScore").value(40))
                .andExpect(jsonPath("$.entries[1].rank").value(2))
                .andExpect(jsonPath("$.entries[1].player.handle").value(thirdHandle))
                .andExpect(jsonPath("$.nextCursor").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        String cursor = mapper.readTree(firstPage).path("nextCursor").asText();

        mockMvc.perform(get("/api/v1/leaderboards/casual")
                        .param("limit", "2")
                        .param("cursor", cursor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entries.length()").value(1))
                .andExpect(jsonPath("$.entries[0].rank").value(3))
                .andExpect(jsonPath("$.entries[0].player.handle").value(secondHandle))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());

        mockMvc.perform(get("/api/v1/me/leaderboards/casual")
                        .with(identity(secondSubject)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rank").value(3))
                .andExpect(jsonPath("$.player.playerId").value(secondPlayer.toString()))
                .andExpect(jsonPath("$.statistics.games").value(1))
                .andExpect(jsonPath("$.statistics.wins").value(1))
                .andExpect(jsonPath("$.statistics.totalScore").value(35));
    }

    @Test
    void handlesEmptyMissingAndInvalidLeaderboardStates() throws Exception {
        String subject = unique("leader-empty");
        String handle = unique("empty").substring(0, 20);
        putProfile(subject, handle, "No games");

        mockMvc.perform(get("/api/v1/me/leaderboards/casual"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/me/leaderboards/casual")
                        .with(identity(subject)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/leaderboards/casual")
                        .param("cursor", "not-a-cursor"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid-leaderboard-cursor"));
    }

    @Test
    void failedFirstSubmissionCommitsOnlyAccountAndMapping() throws Exception {
        String subject = unique("rollback");
        UUID game = UUID.randomUUID();
        submit(subject, UUID.randomUUID(), game, localSubmission(UUID.randomUUID(), 8), 403);

        UUID account = accountId(subject);
        assertEquals(1, count("SELECT count(*) FROM accounts WHERE account_id = ? AND status = 'ACTIVE'", account));
        assertEquals(0, count("SELECT count(*) FROM player_identities WHERE account_id = ?", account));
        assertEquals(0, count("SELECT count(*) FROM installations WHERE account_id = ?", account));
        assertEquals(0, count("SELECT count(*) FROM game_submissions WHERE game_id = ?", game));
        assertEquals(0, count("SELECT count(*) FROM games WHERE game_id = ?", game));

        UUID player = resolvePlayerId(subject);
        assertEquals(account, accountId(subject));
        assertEquals(1, count("SELECT count(*) FROM player_identities WHERE account_id = ? AND player_id = ?",
                account, player));
    }

    @Test
    void installationAndSubmissionStatusAreScopedToTheirOwner() throws Exception {
        String owner = unique("owner");
        String other = unique("other");
        UUID player = resolvePlayerId(owner);
        UUID otherPlayer = resolvePlayerId(other);
        UUID installation = registerInstallation(owner);
        UUID game = UUID.randomUUID();
        submit(owner, installation, game, localSubmission(player, 8), 201);
        submit(other, installation, UUID.randomUUID(), localSubmission(otherPlayer, 8), 403);

        registerAndroid(other, installation, 201);
        registerAndroid(other, installation, 200);
        assertEquals(2, count("SELECT count(*) FROM installations WHERE installation_id = ?", installation));
        assertEquals(1, count("""
                SELECT count(*) FROM installations
                WHERE account_id = ? AND installation_id = ? AND platform = 'WINDOWS'
                """, accountId(owner), installation));
        assertEquals(1, count("""
                SELECT count(*) FROM installations
                WHERE account_id = ? AND installation_id = ? AND platform = 'ANDROID'
                """, accountId(other), installation));
        mockMvc.perform(get("/api/v1/me/game-submissions/{game}", game).with(identity(other)))
                .andExpect(status().isNotFound());
        assertEquals(1, count("SELECT count(*) FROM game_submissions WHERE game_id = ?", game));
    }

    @Test
    void revokedInstallationCannotSubmitOrReplayButAnotherInstallationCan() throws Exception {
        String subject = unique("revoked");
        UUID player = resolvePlayerId(subject);
        UUID original = registerInstallation(subject);
        UUID game = UUID.randomUUID();
        UUID next = UUID.randomUUID();
        String body = localSubmission(player, 8);
        submit(subject, original, game, body, 201);
        assertEquals(1, jdbc.update("""
                UPDATE installations SET revoked_at = now() WHERE account_id = ? AND installation_id = ?
                """, accountId(subject), original));

        submit(subject, original, game, body, 403);
        submit(subject, original, next, body, 403);
        assertEquals(0, count("SELECT count(*) FROM games WHERE game_id = ?", next));
        assertEquals(0, count("SELECT count(*) FROM game_submissions WHERE game_id = ?", next));

        UUID other = registerInstallation(subject);
        submit(subject, other, game, body, 200);
        submit(subject, other, next, body, 201);
        assertEquals(1, count("SELECT count(*) FROM game_submissions WHERE game_id = ? AND installation_id = ?",
                game, original));
        assertEquals(1, count("SELECT count(*) FROM installations WHERE installation_id = ? AND revoked_at IS NOT NULL",
                original));
    }

    private static final String DEVICE_UPDATE = """
            {"platform":"ANDROID","appVersion":"1.2.3","coreVersion":"4.7.1","locale":"en-US"}
            """;

    private String deviceRow(UUID account, UUID device) {
        return jdbc.queryForObject("""
                SELECT row_to_json(i)::text FROM installations i WHERE account_id=? AND installation_id=?
                """, String.class, account, device);
    }

    private void revoke(UUID account, UUID device) {
        assertEquals(1, jdbc.update("""
                UPDATE installations SET revoked_at=clock_timestamp() WHERE account_id=? AND installation_id=?
                """, account, device));
    }

    private ResultActions devicePut(
            String subject, UUID device, UUID game, UUID player, String language) throws Exception {
        var request = game == null
                ? put("/api/v1/me/installations/{id}", device).content(DEVICE_UPDATE)
                : put("/api/v1/me/game-submissions/{id}", game)
                        .header("X-Squares-Installation-Id", device).content(localSubmission(player, 8));
        return mockMvc.perform(request.with(identity(subject)).header("Accept-Language", language)
                .contentType(MediaType.APPLICATION_JSON));
    }

    private void revoked(ResultActions result, String language) throws Exception {
        result.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("installation-revoked"))
                .andExpect(jsonPath("$.title").value(language.equals("cs")
                        ? "Instalace byla odvolána" : "Installation revoked"))
                .andExpect(jsonPath("$.detail").value(language.equals("cs")
                        ? "Tato instalace byla pro přihlášený účet odvolána."
                        : "This installation has been revoked for the signed-in account."))
                .andExpect(header().doesNotExist("X-Squares-Score-Eligibility"));
    }

    @Test
    void revokedRegistrationPreservesEntireRow() throws Exception {
        String subject = unique("registration");
        UUID device = registerInstallation(subject);
        UUID account = accountId(subject);
        registerAndroid(subject, device, 200);
        revoke(account, device);
        String before = deviceRow(account, device);
        for (String language : List.of("cs", "en")) {
            resolvePlayerId(subject);
            var result = devicePut(subject, device, null, null, language);
            org.junit.jupiter.api.Assertions.assertAll(
                    () -> revoked(result, language),
                    () -> assertEquals(before, deviceRow(account, device)));
        }
    }

    @Test
    void revokedSubmissionIsNotAnUnknownInstallation() throws Exception {
        String subject = unique("device");
        UUID player = resolvePlayerId(subject);
        UUID device = UUID.randomUUID();
        UUID game = UUID.randomUUID();
        for (String language : List.of("cs", "en")) {
            devicePut(subject, device, game, player, language).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("installation-not-registered"))
                    .andExpect(jsonPath("$.title").value(language.equals("cs")
                            ? "Instalace není zaregistrována" : "Installation is not registered"));
        }
        registerAndroid(subject, device, 201);
        UUID account = accountId(subject);
        revoke(account, device);
        String before = deviceRow(account, device);
        for (String language : List.of("cs", "en")) {
            var result = devicePut(subject, device, game, player, language);
            assertEquals(before, deviceRow(account, device));
            assertEquals(0, count("SELECT count(*) FROM games WHERE game_id=?", game));
            assertEquals(0, count("SELECT count(*) FROM unscored_game_submissions WHERE game_id=?", game));
            revoked(result, language);
        }
    }

    private String registrationMetadata(UUID account, UUID device) {
        return jdbc.queryForObject("""
                SELECT (to_jsonb(i)-'revoked_at')::text FROM installations i WHERE account_id=? AND installation_id=?
                """, String.class, account, device);
    }

    private void deviceCommand(Connection c, UUID account, UUID device, boolean allow, String expected)
            throws SQLException {
        try (var stmt = c.prepareStatement("""
                SELECT outcome FROM installation_transition(?,?,?,?,gen_random_uuid(),'test','test')
                """)) {
            stmt.setObject(1, account);
            stmt.setObject(2, device);
            stmt.setString(3, allow ? "ALLOW" : "REVOKE");
            stmt.setLong(4, allow ? 1 : 0);
            stmt.setQueryTimeout(25);
            try (var rows = stmt.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(expected, rows.getString(1));
            }
        }
    }

    private void changeDevice(Connection connection, UUID account, UUID device, boolean direct, boolean allow)
            throws SQLException {
        if (!direct) {
            deviceCommand(connection, account, device, allow, "APPLIED");
            return;
        }
        // Keep the independent, installation-only lock probe from R4B.3-1.
        try (var update = connection.prepareStatement("""
                UPDATE installations SET revoked_at=clock_timestamp()
                WHERE account_id=? AND installation_id=? AND revoked_at IS NULL
                """)) {
            update.setObject(1, account);
            update.setObject(2, device);
            assertEquals(1, update.executeUpdate());
        }
    }

    @ParameterizedTest
    @CsvSource({
            "true,REVOKE,true", "true,REVOKE,false", "true,DIRECT,true", "true,DIRECT,false",
            "false,REVOKE,true", "false,REVOKE,false", "false,DIRECT,true", "false,DIRECT,false",
            "true,ALLOW,true", "true,ALLOW,false", "false,ALLOW,true", "false,ALLOW,false"})
    void revocationFirst(boolean registration, String mode, boolean commit) throws Exception {
        boolean allow = mode.equals("ALLOW");
        boolean direct = mode.equals("DIRECT");
        boolean denied = commit != allow;
        String subject = unique("race");
        UUID player = resolvePlayerId(subject);
        UUID account = accountId(subject);
        UUID device = registerInstallation(subject);
        UUID game = registration ? null : UUID.randomUUID();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (Connection admin = dataSource.getConnection()) {
            if (allow) deviceCommand(admin, account, device, false, "APPLIED");
            String metadata = registrationMetadata(account, device);
            int pid = backend(admin);
            try {
                changeDevice(admin, account, device, direct, allow);
                Future<ResultActions> request =
                        worker.submit(() -> devicePut(subject, device, game, player, "en"));
                int writer = waitingForDeviceLock(request, pid, !direct
                        ? "FROM accounts%FOR UPDATE" : "FROM installations%FOR UPDATE");
                assertTrue(writer != pid);
                if (commit) {
                    admin.commit();
                } else {
                    admin.rollback();
                }
                var response = request.get(10, TimeUnit.SECONDS);
                if (denied) {
                    assertEquals(metadata, registrationMetadata(account, device));
                    revoked(response, "en");
                } else {
                    response.andExpect(status().is(registration ? 200 : 201));
                }
                assertEquals(denied, jdbc.queryForObject("""
                        SELECT revoked_at IS NOT NULL FROM installations WHERE account_id=? AND installation_id=?
                        """, Boolean.class, account, device));
                assertEquals(registration && !denied ? "ANDROID" : "WINDOWS", jdbc.queryForObject(
                        "SELECT platform FROM installations WHERE account_id=?", String.class, account));
                if (!registration) {
                    assertEquals(denied ? 0 : 1, count("SELECT count(*) FROM game_submissions WHERE game_id=?", game));
                    assertEquals(denied ? 0 : 1, count("SELECT count(*) FROM games WHERE game_id=?", game));
                }
            } finally {
                admin.rollback();
            }
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(25, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "true,REVOKE", "true,DIRECT", "false,REVOKE", "false,DIRECT", "true,ALLOW", "false,ALLOW"})
    void writerBeforeRevocation(boolean registration, String mode) throws Exception {
        boolean direct = mode.equals("DIRECT");
        boolean allow = mode.equals("ALLOW");
        String subject = unique("first");
        UUID player = resolvePlayerId(subject);
        UUID account = accountId(subject);
        UUID device = registerInstallation(subject);
        UUID game = registration ? null : UUID.randomUUID();
        if (allow) {
            try (Connection setup = dataSource.getConnection()) {
                deviceCommand(setup, account, device, false, "APPLIED");
            }
        }
        String metadata = registrationMetadata(account, device);
        // Keep the real synchronous MVC transaction open after the write, before its commit.
        var manager = applicationContext.getBean(org.springframework.transaction.PlatformTransactionManager.class);
        var tx = manager.getTransaction(new org.springframework.transaction.support.DefaultTransactionDefinition());
        ExecutorService worker = Executors.newFixedThreadPool(2);
        try {
            int writer = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            var response = devicePut(subject, device, game, player, "en");
            if (allow) revoked(response, "en");
            else response.andExpect(status().is(registration ? 200 : 201));
            Future<Integer> admin = worker.submit(() -> {
                try (Connection connection = dataSource.getConnection()) {
                    int pid = backend(connection);
                    try {
                        changeDevice(connection, account, device, direct, allow);
                        connection.commit();
                        return pid;
                    } finally {
                        connection.rollback();
                    }
                }
            });
            // Observe in autocommit, outside the writer's cached pg_stat_activity snapshot.
            Future<Integer> observer = worker.submit(() -> waitingForDeviceLock(admin, writer,
                    direct ? "UPDATE installations" : "installation_transition"));
            int blocked = observer.get(12, TimeUnit.SECONDS);
            assertTrue(blocked != writer);
            if (allow) manager.rollback(tx);
            else manager.commit(tx);
            assertEquals(blocked, admin.get(10, TimeUnit.SECONDS));
            if (allow) {
                assertEquals(metadata, registrationMetadata(account, device));
                assertEquals(0, count("SELECT count(*) FROM games WHERE game_id=?", game));
                devicePut(subject, device, game, player, "en").andExpect(status().is(registration ? 200 : 201));
                return;
            }
            String before = deviceRow(account, device);
            revoked(devicePut(subject, device, game, player, "en"), "en");
            revoked(devicePut(subject, device, null, null, "cs"), "cs");
            assertEquals(before, deviceRow(account, device));
            if (registration) {
                assertEquals("ANDROID", jdbc.queryForObject(
                        "SELECT platform FROM installations WHERE account_id=?", String.class, account));
            } else {
                assertEquals(1, count("SELECT count(*) FROM game_submissions WHERE game_id=?", game));
                assertEquals(1, count("SELECT count(*) FROM games WHERE game_id=?", game));
                mockMvc.perform(get("/api/v1/me/game-submissions/{id}", game).with(identity(subject)))
                        .andExpect(status().isOk());
            }
        } finally {
            if (!tx.isCompleted()) {
                manager.rollback(tx);
            }
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(25, TimeUnit.SECONDS));
        }
    }

    @Test
    void absentPairCannotBeRevokedBeforeFirstRegistration() throws Exception {
        String subject = mappedAccount("ACTIVE");
        UUID account = accountId(subject);
        UUID device = UUID.randomUUID();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (Connection admin = dataSource.getConnection()) {
            int pid = backend(admin);
            try {
                deviceCommand(admin, account, device, false, "MISSING");
                var request = worker.submit(() -> devicePut(subject, device, null, null, "en"));
                assertTrue(waitingForDeviceLock(request, pid, "FROM accounts%FOR UPDATE") != pid);
                admin.commit();
                request.get(10, TimeUnit.SECONDS).andExpect(status().isCreated());
                assertEquals(1, count("SELECT count(*) FROM installations WHERE account_id=? AND revoked_at IS NULL",
                        account));
            } finally {
                admin.rollback();
            }
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(25, TimeUnit.SECONDS));
        }
    }

    // Direct BLOCKED fixtures deliberately exercise a missing history row (fail closed).
    @Test
    void revokedPairDoesNotAffectOtherAccountsOrDevices() throws Exception {
        String a = unique("owner");
        String b = unique("shared");
        String c = unique("foreign");
        UUID x = registerInstallation(a);
        UUID account = accountId(a);
        revoke(account, x);
        String before = deviceRow(account, x);
        UUID game = UUID.randomUUID();
        UUID player = resolvePlayerId(a);
        revoked(devicePut(a, x, game, player, "en"), "en");
        devicePut(c, x, game, resolvePlayerId(c), "en").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("installation-not-registered"));
        registerAndroid(b, x, 201);
        registerAndroid(b, x, 200);
        submit(b, x, game, localSubmission(resolvePlayerId(b), 8), 201);
        mockMvc.perform(get("/api/v1/me/game-submissions/{id}", game).with(identity(a)))
                .andExpect(status().isNotFound());
        UUID y = registerInstallation(a);
        registerAndroid(a, y, 200);
        submit(a, y, UUID.randomUUID(), localSubmission(player, 8), 201);
        assertEquals(before, deviceRow(account, x));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void expirationCommitsEvenWhenDeviceIsRevoked(boolean registration) throws Exception {
        String subject = unique("expired");
        UUID player = resolvePlayerId(subject);
        UUID device = registerInstallation(subject);
        UUID account = accountId(subject);
        revoke(account, device);
        String before = deviceRow(account, device);
        jdbc.update("UPDATE accounts SET status='BLOCKED' WHERE account_id=?", account);
        UUID block = dueBlock(account);
        UUID game = registration ? null : UUID.randomUUID();
        revoked(devicePut(subject, device, game, player, "en"), "en");
        assertEquals(1, count("""
                SELECT count(*) FROM accounts JOIN account_blocks USING(account_id)
                WHERE account_id=? AND block_id=? AND status='ACTIVE'
                AND unblocked_by='system:expiry' AND unblocked_at IS NOT NULL
                """, account, block));
        assertEquals(before, deviceRow(account, device));
    }

    // Direct BLOCKED fixtures deliberately exercise a missing history row (fail closed).
    private String mappedAccount(String state) {
        String subject = unique("mapped");
        UUID account = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts VALUES (?, ?, now(), now())", account, state);
        jdbc.update("INSERT INTO account_identities VALUES (?, ?, ?, now())", ISSUER, subject, account);
        return subject;
    }

    @ParameterizedTest
    @ValueSource(strings = {"BLOCKED", "DELETED"})
    void restrictedFirstRead(String state) throws Exception {
        String subject = mappedAccount(state);
        mockMvc.perform(get("/api/v1/me").with(identity(subject))).andExpect(status().isForbidden());
        assertEquals(0, count("SELECT count(*) FROM player_identities WHERE account_id=?", accountId(subject)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BLOCKED", "DELETED"})
    void restrictedDirectRegistration(String state) throws Exception {
        String subject = mappedAccount(state);
        registerAndroid(subject, UUID.randomUUID(), 403);
        assertEquals(0, count("SELECT count(*) FROM installations WHERE account_id=?", accountId(subject)));
    }

    @Test
    void firstPersonalRankingCreatesPlayerInWritableTransaction() throws Exception {
        for (String subject : List.of(mappedAccount("ACTIVE"), unique("first-rank"))) {
            for (int attempt = 0; attempt < 2; attempt++) {
                mockMvc.perform(get("/api/v1/me/leaderboards/casual").with(identity(subject)))
                        .andExpect(status().isNotFound());
                assertEquals(1, count("SELECT count(*) FROM player_identities WHERE account_id=?", accountId(subject)));
            }
        }
    }

    @Autowired private DataSource dataSource;

    private int backend(Connection connection) throws SQLException {
        connection.setAutoCommit(false);
        try (var statement = connection.createStatement()) {
            statement.execute("SET LOCAL lock_timeout = '20s'");
            try (var result = statement.executeQuery("SELECT pg_backend_pid()")) {
                result.next();
                return result.getInt(1);
            }
        }
    }

    private int waitingForDeviceLock(Future<?> operation, int blocker, String queryPart) throws Exception {
        try {
            return waitingBehind(blocker, queryPart);
        } catch (AssertionError missingLock) {
            // Surface a worker exception instead of reporting only a missing wait.
            if (operation.isDone()) {
                operation.get(1, TimeUnit.SECONDS);
            }
            throw missingLock;
        }
    }

    private int waitingBehind(int blocker, String queryPart) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            List<Integer> waiting = jdbc.queryForList("""
                    SELECT pid FROM pg_stat_activity
                    WHERE ? = ANY(pg_blocking_pids(pid)) AND query ILIKE ?
                    """, Integer.class, blocker, "%" + queryPart + "%");
            if (!waiting.isEmpty()) {
                return waiting.getFirst();
            }
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Expected blocked SQL: " + queryPart);
    }

    @RepeatedTest(3)
    void stateChangeFirstSerializesRegistrationAndRollback() throws Exception {
        for (String state : List.of("BLOCKED", "DELETED", "ROLLBACK")) {
            String subject = mappedAccount("ACTIVE");
            UUID id = accountId(subject);
            boolean rollback = state.equals("ROLLBACK");
            boolean existing = state.equals("BLOCKED");
            UUID installation = UUID.randomUUID();
            if (existing) {
                registerAndroid(subject, installation, 201);
            }
            String rows = "SELECT row_to_json(i)::text FROM installations i WHERE account_id=?";
            List<String> before = jdbc.queryForList(rows, String.class, id);
            ExecutorService workers = Executors.newFixedThreadPool(2);
            try (Connection change = dataSource.getConnection()) {
                int pid = backend(change);
                try (var update = change.prepareStatement("UPDATE accounts SET status=? WHERE account_id=?")) {
                    update.setString(1, rollback ? "BLOCKED" : state);
                    update.setObject(2, id);
                    assertEquals(1, update.executeUpdate());
                    Future<?> writer = workers.submit(() -> {
                        registerAndroid(subject, installation, rollback ? 201 : 403);
                        return null;
                    });
                    waitingBehind(pid, "FROM accounts%FOR UPDATE");
                    Future<?> other = workers.submit(() -> {
                        registerAndroid(unique("independent"), UUID.randomUUID(), 201);
                        return null;
                    });
                    other.get(10, TimeUnit.SECONDS);
                    if (rollback) {
                        change.rollback();
                    } else {
                        change.commit();
                    }
                    writer.get(10, TimeUnit.SECONDS);
                    assertEquals(existing || rollback ? 1 : 0,
                            count("SELECT count(*) FROM player_identities WHERE account_id=?", id));
                    if (!rollback) {
                        assertEquals(before, jdbc.queryForList(rows, String.class, id));
                    }
                } finally {
                    change.rollback();
                }
            } finally {
                workers.shutdownNow();
            }
        }
    }

    @Test
    void disappearingAccountDoesNotReuseEarlierActiveStatus() throws Exception {
        String subject = mappedAccount("ACTIVE");
        UUID account = accountId(subject);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (Connection removal = dataSource.getConnection()) {
            int pid = backend(removal);
            try (var unlink = removal.prepareStatement("DELETE FROM account_identities WHERE account_id=?");
                 var remove = removal.prepareStatement("DELETE FROM accounts WHERE account_id=?")) {
                unlink.setObject(1, account);
                remove.setObject(1, account);
                assertEquals(1, unlink.executeUpdate());
                assertEquals(1, remove.executeUpdate());
                Future<?> read = worker.submit(() -> {
                    mockMvc.perform(get("/api/v1/me").with(identity(subject)))
                            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("forbidden"));
                    return null;
                });
                waitingBehind(pid, "FROM accounts%FOR UPDATE");
                removal.commit();
                read.get(10, TimeUnit.SECONDS);
                assertEquals(0, count("SELECT count(*) FROM account_identities WHERE subject=?", subject));
                assertEquals(0, count("SELECT count(*) FROM player_identities WHERE account_id=?", account));
            } finally {
                removal.rollback();
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @RepeatedTest(3)
    void authorizedWriterHoldsAccountUntilInstallationUpdateCompletes() throws Exception {
        String subject = mappedAccount("ACTIVE");
        UUID account = accountId(subject);
        UUID installation = registerInstallation(subject);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        // Hold only the installation so we can observe the real service transaction mid-write.
        try (Connection barrier = dataSource.getConnection()) {
            int pid = backend(barrier);
            try (var lock = barrier.prepareStatement("SELECT 1 FROM installations WHERE account_id=? FOR UPDATE")) {
                lock.setObject(1, account);
                lock.executeQuery().close();
                Future<?> writer = workers.submit(() -> {
                    registerAndroid(subject, installation, 200);
                    return null;
                });
                int writerPid = waitingBehind(pid, "FROM installations%FOR UPDATE");
                Future<Integer> block = workers.submit(() ->
                        jdbc.update("UPDATE accounts SET status='BLOCKED' WHERE account_id=?", account));
                waitingBehind(writerPid, "UPDATE accounts");
                barrier.rollback();
                writer.get(10, TimeUnit.SECONDS);
                assertEquals(1, block.get(10, TimeUnit.SECONDS));
                registerAndroid(subject, UUID.randomUUID(), 403);
                assertEquals(List.of("ANDROID"), jdbc.queryForList(
                        "SELECT platform FROM installations WHERE account_id=?", String.class, account));
            } finally {
                barrier.rollback();
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Autowired private cz.humblej.identity.server.AccountBlockExpiry expiry;

    @ParameterizedTest
    @ValueSource(strings = {"effective", "pastPlan", "futureStart"})
    void futureClosureDeniesAccessAndPreservesHistory(String scenario) throws Exception {
        String subject = mappedAccount("ACTIVE");
        UUID account = accountId(subject);
        UUID block = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO account_blocks (block_id,account_id,blocked_at,scheduled_end_at,unblocked_at,
                    reason,blocked_by,unblocked_by,unblock_reason,origin)
                VALUES (?,?,now()+CASE WHEN ? THEN interval '1 hour' ELSE interval '-2 hours' END,
                    CASE WHEN ? THEN now()-interval '1 hour' END,now()+interval '2 hours',
                    'original','owner','operator','closed','ADMIN')
                """, block, account, scenario.equals("futureStart"), scenario.equals("pastPlan"));
        assertEquals(scenario.equals("effective"), jdbc.queryForObject(
                "SELECT effective_period @> now() FROM account_blocks WHERE block_id=?", Boolean.class, block));
        String snapshot = """
                SELECT to_jsonb(a)::text, to_jsonb(b)::text AS history
                FROM accounts a JOIN account_blocks b USING(account_id) WHERE account_id=?
                """;
        var before = jdbc.queryForList(snapshot, account);
        String expiry = jdbc.queryForObject("SELECT expire_account(?)", String.class, account);
        int response = mockMvc.perform(get("/api/v1/me").with(identity(subject))).andReturn().getResponse().getStatus();
        assertEquals(List.of("INCONSISTENT", 403), List.of(expiry, response));
        assertEquals("INCONSISTENT", jdbc.queryForObject(
                "SELECT unblock_account(?,?,'test','end')", String.class, account, block));
        assertEquals("INCONSISTENT", jdbc.queryForObject(
                "SELECT block_account(?,gen_random_uuid(),'test','new')", String.class, account));
        assertEquals(before, jdbc.queryForList(snapshot, account));
        assertEquals(account, accountId(subject));
        assertEquals(0, count("SELECT count(*) FROM player_identities WHERE account_id=?", account));
    }

    @Test
    void delayedClosureInThePastAllowsAccessAndNewBlock() throws Exception {
        String subject = mappedAccount("ACTIVE");
        UUID account = accountId(subject);
        UUID block = dueBlock(account);
        jdbc.update("""
                UPDATE account_blocks SET unblocked_at=now()-interval '10 minutes',
                    unblocked_by='system:expiry',unblock_reason='late' WHERE block_id=?
                """, block);
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT expire_account(?)", String.class, account));
        mockMvc.perform(get("/api/v1/me").with(identity(subject))).andExpect(status().isOk());
        assertEquals("CREATED", jdbc.queryForObject(
                "SELECT block_account(?,gen_random_uuid(),'test','new')", String.class, account));
        assertTrue(jdbc.queryForObject("""
                SELECT upper(effective_period)=scheduled_end_at AND unblocked_at>scheduled_end_at
                FROM account_blocks WHERE block_id=?
                """, Boolean.class, block));
    }

    private UUID dueBlock(UUID account) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO account_blocks (block_id,account_id,blocked_at,scheduled_end_at,reason,blocked_by,origin)
                VALUES (?,?,now()-interval '2 hours',now()-interval '1 hour','test','test','ADMIN')
                """, id, account);
        return id;
    }

    @Test
    void requestExpiresBeforePlayerCreationAndSurvivesBusinessRollback() throws Exception {
        String subject = mappedAccount("BLOCKED");
        UUID account = accountId(subject);
        dueBlock(account);
        UUID game = UUID.randomUUID();
        submit(subject, UUID.randomUUID(), game, localSubmission(UUID.randomUUID(), 8), 403);
        assertTrue(jdbc.queryForObject("""
                SELECT status='ACTIVE' AND updated_at=unblocked_at AND unblocked_by='system:expiry'
                    AND unblocked_at>scheduled_end_at AND upper(effective_period)=scheduled_end_at
                FROM accounts JOIN account_blocks USING(account_id) WHERE account_id=?
                """, Boolean.class, account));
        assertEquals(0, count("SELECT count(*) FROM player_identities WHERE account_id=?", account));
        assertEquals(0, count("SELECT count(*) FROM games WHERE game_id=?", game));
        resolvePlayerId(subject);
        String direct = mappedAccount("BLOCKED");
        dueBlock(accountId(direct));
        registerAndroid(direct, UUID.randomUUID(), 201);
    }

    @Test
    void failedSqlAfterExpiryRollsBackPlayerButKeepsClosure() throws Exception {
        String handle = unique("reserved").substring(0, 20);
        putProfile(unique("holder"), handle, "Owner");
        String subject = mappedAccount("BLOCKED");
        UUID account = accountId(subject);
        dueBlock(account);
        mockMvc.perform(put("/api/v1/me/profile").with(identity(subject))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"handle":"%s","displayName":"Second"}
                                """.formatted(handle)))
                .andExpect(status().isConflict());
        assertEquals(0, count("SELECT count(*) FROM player_identities WHERE account_id=?", account));
        assertEquals(1, count("""
                SELECT count(*) FROM accounts JOIN account_blocks USING(account_id)
                WHERE account_id=? AND status='ACTIVE' AND updated_at=unblocked_at
                """, account));
    }

    @Test
    void mismatchAndDeletedNeverGrantAccessOrRewriteHistory() throws Exception {
        for (String state : List.of("ACTIVE", "DELETED")) {
            String subject = mappedAccount(state);
            UUID account = accountId(subject);
            UUID block = dueBlock(account);
            mockMvc.perform(get("/api/v1/me").with(identity(subject))).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value(state.equals("ACTIVE") ? "forbidden" : "account-deleted"));
            expiry.expireBatch();
            assertEquals(state, jdbc.queryForObject("SELECT status FROM accounts WHERE account_id=?", String.class, account));
            assertEquals(1, count("SELECT count(*) FROM account_blocks WHERE block_id=? AND unblocked_at IS NULL", block));
            assertEquals(0, count("SELECT count(*) FROM player_identities WHERE account_id=?", account));
        }
    }

    @Test
    void boundedSweepsSkipLockedAccountAndResumeLater() throws Exception {
        UUID locked = accountId(mappedAccount("BLOCKED"));
        dueBlock(locked);
        for (int n = 0; n < 33; n++) {
            dueBlock(accountId(mappedAccount("BLOCKED")));
        }
        try (Connection first = dataSource.getConnection()) {
            backend(first);
            try (var lock = first.prepareStatement("SELECT 1 FROM accounts WHERE account_id=? FOR UPDATE")) {
                lock.setObject(1, locked);
                lock.executeQuery().close();
                assertEquals(32, expiry.expireBatch());
                assertEquals(1, expiry.expireBatch());
                assertEquals(0, expiry.expireBatch());
                assertEquals("BLOCKED", jdbc.queryForObject("SELECT status FROM accounts WHERE account_id=?",
                        String.class, locked));
            } finally {
                first.rollback();
            }
        }
        assertEquals(1, expiry.expireBatch());
        assertEquals(0, expiry.expireBatch());
    }

    @Test
    void twoSweepTransactionsShareWorkWithoutWaiting() throws Exception {
        for (int n = 0; n < 34; n++) {
            dueBlock(accountId(mappedAccount("BLOCKED")));
        }
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                applicationContext.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            tx.executeWithoutResult(status -> {
                assertEquals(32, expiry.expireBatch());
                Future<Integer> second = worker.submit(expiry::expireBatch);
                try {
                    assertEquals(2, second.get(10, TimeUnit.SECONDS));
                } catch (Exception failure) {
                    throw new AssertionError("Second sweep did not skip locked accounts", failure);
                }
                status.setRollbackOnly();
            });
            assertEquals(32, expiry.expireBatch());
            assertEquals(0, expiry.expireBatch());
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void gameWriteWaitsForBlockAndDoesNotSaveAfterCommit() throws Exception {
        String subject = mappedAccount("ACTIVE");
        UUID account = accountId(subject);
        UUID player = resolvePlayerId(subject);
        UUID device = registerInstallation(subject);
        UUID game = UUID.randomUUID();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (Connection first = dataSource.getConnection()) {
            int pid = backend(first);
            try (var block = first.prepareStatement("SELECT block_account(?,gen_random_uuid(),'test','test')")) {
                block.setObject(1, account);
                try (var result = block.executeQuery()) {
                    assertTrue(result.next());
                    assertEquals("CREATED", result.getString(1));
                }
                Future<?> writer = worker.submit(() -> {
                    submit(subject, device, game, localSubmission(player, 8), 403);
                    return null;
                });
                waitingBehind(pid, "FROM accounts%FOR UPDATE");
                first.commit();
                writer.get(10, TimeUnit.SECONDS);
                assertEquals(0, count("SELECT count(*) FROM game_submissions WHERE game_id=?", game));
                assertEquals(0, count("SELECT count(*) FROM games WHERE game_id=?", game));
            } finally {
                first.rollback();
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"block", "expire", "replace", "delete"})
    void competingTransitionsRecheckLockedState(String action) throws Exception {
        boolean create = action.equals("block");
        UUID account = accountId(mappedAccount(create ? "ACTIVE" : "BLOCKED"));
        UUID old = create ? UUID.randomUUID() : dueBlock(account);
        UUID next = UUID.randomUUID();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (Connection first = dataSource.getConnection()) {
            int pid = backend(first);
            String firstSql = switch (action) {
                case "delete" -> "UPDATE accounts SET status='DELETED' WHERE account_id=? RETURNING status";
                case "expire" -> "SELECT expire_account(?)";
                default -> "SELECT block_account(?,?,'test','first')";
            };
            try (var command = first.prepareStatement(firstSql)) {
                command.setObject(1, account);
                if (create || action.equals("replace")) {
                    command.setObject(2, next);
                }
                try (var result = command.executeQuery()) {
                    assertTrue(result.next());
                    assertEquals(switch (action) {
                        case "delete" -> "DELETED";
                        case "expire" -> "EXPIRED";
                        default -> "CREATED";
                    }, result.getString(1));
                }
                String operation = switch (action) {
                    case "delete" -> "expire_account";
                    case "block" -> "block_account";
                    default -> "unblock_account";
                };
                Future<String> concurrent = worker.submit(() -> switch (action) {
                    case "delete" -> jdbc.queryForObject("SELECT expire_account(?)", String.class, account);
                    case "block" -> jdbc.queryForObject("SELECT block_account(?,?,'test','second')",
                            String.class, account, old);
                    default -> jdbc.queryForObject("SELECT unblock_account(?,?,'test','late')",
                            String.class, account, old);
                });
                waitingBehind(pid, "SELECT " + operation);
                first.commit();
                assertEquals(switch (action) {
                    case "delete" -> "DELETED";
                    case "block" -> "BLOCKED";
                    default -> "STALE";
                }, concurrent.get(10, TimeUnit.SECONDS));
                if (create || action.equals("replace")) {
                    assertEquals(next, jdbc.queryForObject(
                            "SELECT block_id FROM account_blocks WHERE account_id=? AND unblocked_at IS NULL",
                            UUID.class, account));
                }
                if (!create) {
                    assertEquals(action.equals("delete") ? null : "system:expiry", jdbc.queryForObject(
                            "SELECT unblocked_by FROM account_blocks WHERE block_id=?", String.class, old));
                }
            } finally {
                first.rollback();
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void gameHoldingAccountLockCommitsBeforeBlock() throws Exception {
        String subject = mappedAccount("ACTIVE");
        UUID account = accountId(subject);
        UUID player = resolvePlayerId(subject);
        UUID device = registerInstallation(subject);
        UUID game = UUID.randomUUID();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try (Connection barrier = dataSource.getConnection()) {
            int pid = backend(barrier);
            try (var lock = barrier.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
                lock.setLong(1, game.getMostSignificantBits() ^ game.getLeastSignificantBits());
                lock.executeQuery().close();
                Future<?> writer = workers.submit(() -> {
                    submit(subject, device, game, localSubmission(player, 8), 201);
                    return null;
                });
                int writerPid = waitingBehind(pid, "pg_advisory_xact_lock");
                Future<String> block = workers.submit(() -> jdbc.queryForObject(
                        "SELECT block_account(?,gen_random_uuid(),'test','test')", String.class, account));
                waitingBehind(writerPid, "SELECT block_account");
                barrier.rollback();
                writer.get(10, TimeUnit.SECONDS);
                assertEquals("CREATED", block.get(10, TimeUnit.SECONDS));
                submit(subject, device, game, localSubmission(player, 8), 403);
                assertEquals(1, count("SELECT count(*) FROM game_submissions WHERE game_id=?", game));
            } finally {
                barrier.rollback();
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void allPoolSlotsCanBeUsedWithoutNestedBorrowing() throws Exception {
        assertEquals(8, dataSource.unwrap(com.zaxxer.hikari.HikariDataSource.class).getMaximumPoolSize());
        var held = new java.util.ArrayList<Connection>();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            for (int n = 0; n < 7; n++) {
                held.add(dataSource.getConnection());
            }
            Future<?> firstLogin = worker.submit(() -> resolvePlayerId(unique("last-slot")));
            firstLogin.get(10, TimeUnit.SECONDS);
        } finally {
            for (var connection : held) {
                connection.close();
            }
            worker.shutdownNow();
        }
    }

    private void historicalBlock(String subject) {
        jdbc.update("""
                INSERT INTO account_blocks(block_id,account_id,blocked_at,unblocked_at,reason,blocked_by,
                                           unblocked_by,unblock_reason,origin)
                VALUES (gen_random_uuid(),?,'2026-08-03 12:01Z','2026-08-03 12:03Z','test','test','test','test','ADMIN')
                """, accountId(subject));
    }

    @ParameterizedTest
    @ValueSource(strings = {"same", "changed", "mixed", "ordinary", "ordinaryChanged"})
    void simultaneousSubmissionsSerializeOnRealLocks(String scenario) throws Exception {
        String first = unique("race");
        UUID player = resolvePlayerId(first);
        UUID device = registerInstallation(first);
        boolean mixed = scenario.equals("mixed");
        boolean ordinary = scenario.startsWith("ordinary");
        boolean changed = scenario.equals("changed") || scenario.equals("ordinaryChanged");
        if (!ordinary) historicalBlock(first);
        String second = mixed ? unique("peer") : first;
        UUID peer = resolvePlayerId(second);
        UUID other = mixed ? registerInstallation(second) : device;
        if (mixed) putProfile(second, unique("blue").substring(0, 20), "Blue");
        UUID game = UUID.randomUUID();
        String original = networkSubmission("RED", player);
        String retry = mixed ? networkSubmission("BLUE", peer)
                : changed ? original.replace("score\":8", "score\":9") : original;
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try (Connection barrier = dataSource.getConnection()) {
            int pid = backend(barrier);
            try (var lock = barrier.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
                lock.setLong(1, game.getMostSignificantBits() ^ game.getLeastSignificantBits());
                lock.executeQuery().close();
                Future<?> writer = workers.submit(() -> {
                    submit(first, device, game, original, 201);
                    return null;
                });
                int writerPid = waitingBehind(pid, "pg_advisory_xact_lock");
                Future<?> contender = workers.submit(() -> {
                    submit(second, other, game, retry, mixed ? 201 : changed ? 409 : 200);
                    return null;
                });
                waitingBehind(writerPid, mixed ? "pg_advisory_xact_lock" : "FROM accounts%FOR UPDATE");
                var beforeRelease = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class);
                barrier.rollback();
                writer.get(10, TimeUnit.SECONDS);
                contender.get(10, TimeUnit.SECONDS);
                String table = ordinary ? "game_submissions" : "unscored_game_submissions";
                assertEquals(1, count("SELECT count(*) FROM " + table
                        + " WHERE game_id=? AND submitted_by_player_id=? AND received_at>=?", game, player, beforeRelease));
            } finally {
                barrier.rollback();
            }
        } finally {
            workers.shutdownNow();
        }
        int normal = mixed || ordinary ? 1 : 0;
        assertEquals(normal, count("SELECT count(*) FROM game_submissions WHERE game_id=? AND status='PENDING_PEER'", game));
        assertEquals(normal, count("SELECT count(*) FROM games WHERE game_id=? AND verification_status='UNVERIFIED'", game));
        assertEquals(2 * normal, count("SELECT count(*) FROM game_players WHERE game_id=?", game));
        assertEquals(ordinary ? 0 : 1,
                count("SELECT count(*) FROM unscored_game_submissions WHERE game_id=? AND submitted_by_player_id=?", game, player));
        if (mixed) {
            // The pagination fixture in this shared database owns all visible profiles with scores.
            try {
                assertEquals(1, count("""
                        SELECT count(*) FROM casual_leaderboard
                        WHERE player_id=? AND losses=1 AND games=1 AND total_score=4
                        """, peer));
            } finally {
                jdbc.update("DELETE FROM players WHERE player_id=?", peer);
            }
        }
    }

    @Test
    void bothDecisionsAndReadsUseLastPoolSlot() throws Exception {
        String subject = unique("pool");
        UUID player = resolvePlayerId(subject);
        UUID device = registerInstallation(subject);
        historicalBlock(subject);
        var held = new java.util.ArrayList<Connection>();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < 7; i++) held.add(dataSource.getConnection());
            worker.submit(() -> {
                for (boolean blocked : List.of(true, false)) {
                    UUID game = UUID.randomUUID();
                    String body = localSubmission(player, 8);
                    if (!blocked) body = body.replace("12:02:00", "12:04:00");
                    submit(subject, device, game, body, 201);
                    submit(subject, device, game, body, 200);
                    mockMvc.perform(get("/api/v1/me/game-submissions/{id}", game).with(identity(subject)))
                            .andExpect(status().isOk()).andExpect(header().string("X-Squares-Score-Eligibility",
                                    blocked ? "INELIGIBLE" : "ELIGIBLE"));
                }
                return null;
            }).get(15, TimeUnit.SECONDS);
        } finally {
            for (var c : held) c.close();
            worker.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void commitFailureRollsBackExpiryAndAllGameWrites(boolean unscored) throws Exception {
        String subject = unique("commit");
        UUID player = resolvePlayerId(subject);
        UUID device = registerInstallation(subject);
        UUID account = accountId(subject);
        if (unscored) historicalBlock(subject);
        jdbc.update("UPDATE accounts SET status='BLOCKED' WHERE account_id=?", account);
        UUID due = dueBlock(account);
        UUID game = UUID.randomUUID();
        String table = unscored ? "unscored_game_submissions" : "game_players";
        jdbc.execute("""
                CREATE FUNCTION reject_test_game() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'synthetic commit failure'; END; $$
                """);
        try {
            jdbc.execute("CREATE CONSTRAINT TRIGGER fail_game AFTER INSERT ON " + table
                    + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.game_id='" + game
                    + "') EXECUTE FUNCTION reject_test_game()");
            var failure = org.junit.jupiter.api.Assertions.assertThrows(jakarta.servlet.ServletException.class,
                    () -> submit(subject, device, game, localSubmission(player, 8), 201));
            assertTrue(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(failure)
                    .getMessage().contains("synthetic commit failure"));
            assertEquals(1, count("SELECT count(*) FROM account_blocks WHERE block_id=? AND unblocked_at IS NULL", due));
            assertEquals(1, count("SELECT count(*) FROM accounts WHERE account_id=? AND status='BLOCKED'", account));
            for (String name : List.of("game_players","games","game_submissions","unscored_game_submissions")) {
                assertEquals(0, count("SELECT count(*) FROM " + name + " WHERE game_id=?", game));
            }
        } finally {
            jdbc.execute("DROP FUNCTION reject_test_game() CASCADE");
        }
        submit(subject, device, game, localSubmission(player, 8), 201);
        assertEquals(1, count("SELECT count(*) FROM account_blocks WHERE block_id=? AND unblocked_at IS NOT NULL", due));
    }

    private UUID accountId(String subject) {
        return jdbc.queryForObject("SELECT account_id FROM account_identities WHERE issuer = ? AND subject = ?",
                UUID.class, ISSUER, subject);
    }

    private void registerAndroid(String subject, UUID installation, int expected) throws Exception {
        mockMvc.perform(put("/api/v1/me/installations/{id}", installation).with(identity(subject))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"platform":"ANDROID","appVersion":"1.0.0","coreVersion":"4.7.0","locale":"en"}
                                """))
                .andExpect(status().is(expected));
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

    private void submit(String subject, UUID installationId, UUID gameId,
                        String body, int expectedStatus) throws Exception {
        mockMvc.perform(put("/api/v1/me/game-submissions/{gameId}", gameId)
                        .with(identity(subject))
                        .header("X-Squares-Installation-Id", installationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().is(expectedStatus));
    }

    static String localSubmission(UUID playerId, int redScore) {
        return """
                {
                  "rulesVersion":1,"coreVersion":"4.5.0","mode":"LOCAL",
                  "finishReason":"BOARD_FULL","startedAt":"2026-08-03T12:00:00Z",
                  "finishedAt":"2026-08-03T12:02:00Z","rows":5,"columns":5,
                  "thinkingTimeLimitSeconds":120,"totalSeconds":120,
                  "randomInitialEdges":false,"submittedBySeat":"RED",
                  "players":[
                    {"seat":"RED","playerType":"PROFILE","playerId":"%s",
                     "displayNameSnapshot":"Red","score":%d,"thinkingSeconds":50,"outcome":"WIN"},
                    {"seat":"BLUE","playerType":"GUEST","displayNameSnapshot":"Blue",
                     "score":4,"thinkingSeconds":60,"outcome":"LOSS"}
                  ]
                }
                """.formatted(playerId, redScore);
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

    private int count(String sql, Object... parameters) {
        Integer result = jdbc.queryForObject(sql, Integer.class, parameters);
        return result == null ? 0 : result;
    }

    private static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestJwtConfiguration {
        @Bean
        TestHealthIndicator testHealthIndicator() {
            return new TestHealthIndicator();
        }

        @Bean
        @Primary
        JwtDecoder testJwtDecoder() {
            return token -> {
                throw new JwtException("The test uses authenticated MockMvc JWT requests.");
            };
        }
    }
}
