package cz.humblej.squares.server.identity;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static cz.humblej.squares.server.identity.IdentityApiIntegrationTest.localSubmission;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(ContextShutdownCheck.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "humblej.identity.block-expiry-delay=PT1S"})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class BearerJwtIntegrationTest {
    private static final String ISSUER = "https://issuer.invalid/realm";
    private static final String AUDIENCE = "squares-api";
    private static final RSAKey SIGNER = key();
    private static final RSAKey OTHER = key();
    private static final AtomicInteger READS = new AtomicInteger();
    private static HttpServer jwks;

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4-alpine");

    private static RSAKey key() {
        try {
            return new RSAKeyGenerator(2048).keyID("test").generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        byte[] body = new JWKSet(SIGNER.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwks.createContext("/keys", exchange -> {
            try (exchange) {
                READS.incrementAndGet();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        jwks.start();
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("humblej.identity.oidc.issuer", () -> ISSUER);
        registry.add("humblej.identity.oidc.audience", () -> AUDIENCE);
        registry.add("humblej.identity.oidc.jwk-set-uri",
                () -> "http://127.0.0.1:" + jwks.getAddress().getPort() + "/keys");
    }

    @AfterAll
    static void stop() {
        if (jwks != null) {
            jwks.stop(0);
        }
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    private MockMvc mvc;
    @LocalServerPort private int port;

    @BeforeEach
    void setup(@Autowired WebApplicationContext context) {
        assertInstanceOf(NimbusJwtDecoder.class, context.getBean(JwtDecoder.class));
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    private Map<String, Object> claims() {
        var claims = new LinkedHashMap<String, Object>();
        claims.put("iss", ISSUER);
        claims.put("sub", " " + UUID.randomUUID() + " ");
        claims.put("aud", AUDIENCE);
        claims.put("exp", Instant.now().plusSeconds(900).getEpochSecond());
        return claims;
    }

    // Sign the exact JSON shape, avoiding audience normalization by a claims builder.
    private String sign(Map<String, Object> claims, RSAKey key) throws Exception {
        var header = new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(SIGNER.getKeyID()).build();
        var jws = new JWSObject(header, new Payload(mapper.writeValueAsBytes(claims)));
        jws.sign(new RSASSASigner(key));
        String token = jws.serialize();
        var payload = mapper.readTree(JWSObject.parse(token).getPayload().toBytes());
        assertEquals(mapper.valueToTree(claims).get("aud"), payload.get("aud"));
        assertEquals(claims.containsKey("exp"), payload.has("exp"));
        if (claims.containsKey("exp")) {
            Object expiry = claims.get("exp");
            if (expiry == null) {
                assertTrue(payload.get("exp").isNull());
            } else if (expiry instanceof Map<?, ?>) {
                assertTrue(payload.get("exp").isObject());
            } else {
                assertTrue(payload.get("exp").isIntegralNumber());
                assertEquals(expiry, payload.get("exp").longValue());
            }
        }
        return token;
    }

    private ResultActions request(String token, String language, CapturedOutput output) throws Exception {
        var request = get("/api/v1/me");
        if (language != null) {
            request.header("Accept-Language", language);
        }
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        var result = mvc.perform(request);
        var response = result.andReturn().getResponse();
        StringBuilder text = new StringBuilder(response.getContentAsString(StandardCharsets.UTF_8));
        response.getHeaderNames().forEach(name -> text.append(response.getHeaders(name)));
        text.append(output.getAll());
        if (token != null) {
            assertTrue(text.indexOf(token) < 0, "Bearer leaked");
        }
        assertTrue(text.indexOf("PRIVATE KEY") < 0);
        for (RSAKey key : List.of(SIGNER, OTHER)) {
            assertTrue(text.indexOf(key.getPrivateExponent().toString()) < 0);
            assertTrue(text.indexOf(Base64.getEncoder().encodeToString(key.toPrivateKey().getEncoded())) < 0);
        }
        return result;
    }

    private List<String> snapshot() {
        return jdbc.queryForList("""
                SELECT 'accounts:' || a.xmin::text || ':' || row_to_json(a)::text FROM accounts a
                UNION ALL SELECT 'account_blocks:' || b.xmin::text || ':' || row_to_json(b)::text FROM account_blocks b
                UNION ALL SELECT 'account_identities:' || i.xmin::text || ':' || row_to_json(i)::text FROM account_identities i
                UNION ALL SELECT 'player_identities:' || p.xmin::text || ':' || row_to_json(p)::text FROM player_identities p
                UNION ALL SELECT 'players:' || s.xmin::text || ':' || row_to_json(s)::text FROM players s
                UNION ALL SELECT 'installations:' || i.xmin::text || ':' || row_to_json(i)::text FROM installations i
                UNION ALL SELECT 'games:' || g.xmin::text || ':' || row_to_json(g)::text FROM games g
                UNION ALL SELECT 'game_players:' || p.xmin::text || ':' || row_to_json(p)::text FROM game_players p
                UNION ALL SELECT 'game_submissions:' || s.xmin::text || ':' || row_to_json(s)::text FROM game_submissions s
                UNION ALL SELECT 'installation_events:' || e.xmin::text || ':' || row_to_json(e)::text FROM installation_events e
                UNION ALL SELECT 'unscored_game_submissions:' || u.xmin::text || ':' || row_to_json(u)::text FROM unscored_game_submissions u
                UNION ALL SELECT 'account_block_history_start:' || h.xmin::text || ':' || row_to_json(h)::text FROM account_block_history_start h
                UNION ALL SELECT row_to_json(l)::text FROM casual_leaderboard l
                ORDER BY 1
                """, String.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resolvesSamePlayerTwice(boolean array, CapturedOutput output) throws Exception {
        var claims = claims();
        if (array) {
            claims.put("aud", List.of("one", AUDIENCE, "two"));
        }
        var token = sign(claims, SIGNER);
        int before = snapshot().size();
        var first = request(token, null, output).andExpect(status().isOk())
                .andExpect(jsonPath("$.accountStatus").value("ACTIVE"));
        assertTrue(READS.get() > 0);
        var player = jdbc.queryForObject("""
                SELECT player_id FROM account_identities JOIN accounts USING (account_id)
                JOIN player_identities USING (account_id) WHERE issuer = ? AND subject = ?
                """, UUID.class, ISSUER, claims.get("sub"));
        first.andExpect(jsonPath("$.playerId").value(player.toString()));
        var created = snapshot();
        assertEquals(before + 3, created.size());
        request(token, null, output).andExpect(status().isOk())
                .andExpect(jsonPath("$.playerId").value(player.toString()));
        assertEquals(created, snapshot());
    }

    private static final String ME = "/api/v1/me";
    private static final String PROFILE = ME + "/profile";
    private static final String INSTALL = ME + "/installations/";
    private static final String GAMES = ME + "/game-submissions/";
    private static final String DEVICE = """
            {"platform":"ANDROID","appVersion":"1.0.0","coreVersion":"4.7.1","locale":"en"}
            """;

    private record Registration(String token, UUID account, UUID player, UUID device) {}

    private Registration register(UUID device) throws Exception {
        var claims = claims();
        var token = sign(claims, SIGNER);
        authenticated(put(INSTALL + device).contentType(MediaType.APPLICATION_JSON).content(DEVICE), token)
                .andExpect(status().isCreated());
        return jdbc.queryForObject("""
                SELECT account_id, player_id FROM account_identities JOIN player_identities USING (account_id)
                WHERE issuer=? AND subject=?
                """, (rs, row) -> new Registration(token, rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class), device), ISSUER, claims.get("sub"));
    }

    private ResultActions verifyDevice(String token, String device, String language) throws Exception {
        var before = snapshot();
        var response = authenticated(get(INSTALL + device).header("Accept-Language", language)
                .header("If-None-Match", "\"old\"").header("If-Modified-Since", "Wed, 21 Oct 2037 07:28:00 GMT"), token);
        assertEquals(before, snapshot());
        return response.andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
    }

    private void allowed(Registration r) throws Exception {
        verifyDevice(r.token(), r.device().toString(), "en").andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""
                        {"playerId":"%s","installationId":"%s","status":"ALLOWED"}
                        """.formatted(r.player(), r.device()), org.springframework.test.json.JsonCompareMode.STRICT));
    }

    @Test
    void verifiesExistingInstallationWithoutProfile() throws Exception {
        var r = register(UUID.randomUUID());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM players WHERE player_id=?", Integer.class, r.player()));
        allowed(r);
        allowed(r);
        var before = snapshot();
        authenticated(get(INSTALL + r.device()).header("If-None-Match", "*"), r.token())
                .andExpect(status().isOk()).andExpect(header().doesNotExist("ETag"))
                .andExpect(header().doesNotExist("Last-Modified"));
        assertEquals(before, snapshot());
    }

    private ResultActions problem(String token, String device, int http, String code, String language) throws Exception {
        var response = verifyDevice(token, device, language).andExpect(status().is(http))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(http))
                .andExpect(jsonPath("$.code").value(code));
        var body = mapper.readTree(response.andReturn().getResponse().getContentAsByteArray());
        assertEquals(java.util.Set.of("title", "detail", "instance", "status", "code"), body.propertyNames());
        assertEquals(INSTALL + device, body.get("instance").asString());
        return response;
    }

    private void revoked(Registration r) throws Exception {
        problem(r.token(), r.device().toString(), 403, "installation-revoked", "en")
                .andExpect(jsonPath("$.title").value("Installation revoked"));
    }

    @Test
    void isolatesRegistrationsAndNeverProvisions() throws Exception {
        UUID x = UUID.randomUUID();
        var other = register(x);
        var a = register(UUID.randomUUID());
        String unknown = sign(claims(), SIGNER);
        String missing = "installation-not-registered";
        for (String token : List.of(a.token(), unknown)) {
            for (UUID id : List.of(x, UUID.randomUUID())) {
                problem(token, id.toString(), 404, missing, "en")
                        .andExpect(jsonPath("$.title").value("Installation is not registered"))
                        .andExpect(jsonPath("$.detail").value("The installation is not registered for the authenticated account."));
                problem(token, id.toString(), 404, missing, "cs")
                        .andExpect(jsonPath("$.title").value("Instalace není zaregistrována"))
                        .andExpect(jsonPath("$.detail").value("Instalace není zaregistrována k přihlášenému účtu."));
            }
        }
        authenticated(submit(UUID.randomUUID(), x, a.player()), a.token())
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(missing));
        var ax = new Registration(a.token(), a.account(), a.player(), x);
        authenticated(put(INSTALL + x).contentType(MediaType.APPLICATION_JSON).content(DEVICE), a.token())
                .andExpect(status().isCreated());
        authenticated(put(INSTALL + x).contentType(MediaType.APPLICATION_JSON).content(DEVICE), a.token())
                .andExpect(status().isOk());
        revoke(ax);
        revoked(ax);
        allowed(other);
        allowed(a);
    }

    @Test
    void requiresFullUuidOnlyForLookup() throws Exception {
        var r = register(UUID.fromString("abcdef01-abcd-4abc-8abc-abcdefabcdef"));
        verifyDevice(r.token(), r.device().toString().toUpperCase(java.util.Locale.ROOT), "cs")
                .andExpect(status().isOk()).andExpect(jsonPath("$.installationId").value(r.device().toString()));
        for (String id : List.of("1-2-3-4-5", "bad", "g" + r.device().toString().substring(1))) {
            problem(r.token(), id, 400, "validation-failed", "cs")
                    .andExpect(jsonPath("$.title").value("Neplatný požadavek"));
            problem(r.token(), id, 400, "validation-failed", "en")
                    .andExpect(jsonPath("$.title").value("Invalid request"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"BLOCKED", "DELETED"})
    void accountDenialPrecedesInstallationLookup(String state) throws Exception {
        var r = register(UUID.randomUUID());
        UUID y = UUID.randomUUID();
        authenticated(put(INSTALL + y).contentType(MediaType.APPLICATION_JSON).content(DEVICE), r.token())
                .andExpect(status().isCreated());
        revoke(r);
        if (state.equals("BLOCKED")) {
            block(r);
        } else {
            jdbc.update("UPDATE accounts SET status='DELETED' WHERE account_id=?", r.account());
        }
        for (UUID device : List.of(r.device(), y, UUID.randomUUID())) {
            problem(r.token(), device.toString(), 403,
                    state.equals("BLOCKED") ? "account-blocked" : "account-deleted", "cs");
        }
    }

    private void block(Registration r) {
        assertEquals("CREATED", jdbc.queryForObject("SELECT block_account(?,?,'test','test')",
                String.class, r.account(), UUID.randomUUID()));
    }

    @Test
    void deniesInconsistentActiveAndMissingPlayerWithoutRepair() throws Exception {
        var r = register(UUID.randomUUID());
        block(r);
        jdbc.update("UPDATE accounts SET status='ACTIVE' WHERE account_id=?", r.account());
        problem(r.token(), r.device().toString(), 403, "forbidden", "en");
        problem(r.token(), UUID.randomUUID().toString(), 403, "forbidden", "en");
        jdbc.update("""
                UPDATE account_blocks SET blocked_at=now()-interval '2 hours', scheduled_end_at=now()-interval '1 hour',
                    unblocked_at=now()+interval '1 day', unblocked_by='test', unblock_reason='test' WHERE account_id=?
                """, r.account());
        problem(r.token(), r.device().toString(), 403, "forbidden", "en");
        var missing = register(UUID.randomUUID());
        jdbc.update("DELETE FROM player_identities WHERE account_id=?", missing.account());
        problem(missing.token(), missing.device().toString(), 403, "forbidden", "en");
    }

    @Autowired private javax.sql.DataSource dataSource;

    @Test
    void dueBlockWaitsForCommittedExpiryAndKeepsRevocation() throws Exception {
        var r = register(UUID.randomUUID());
        UUID y = UUID.randomUUID();
        authenticated(put(INSTALL + y).contentType(MediaType.APPLICATION_JSON).content(DEVICE), r.token())
                .andExpect(status().isCreated());
        revoke(r);
        block(r);
        try (Connection writer = dataSource.getConnection()) {
            writer.setAutoCommit(false);
            // The scheduler uses SKIP LOCKED. Hold the account before making its block due.
            try (var lock = writer.prepareStatement("SELECT FROM accounts WHERE account_id=? FOR UPDATE")) {
                lock.setObject(1, r.account());
                try (var row = lock.executeQuery()) {
                    assertTrue(row.next());
                }
            }
            jdbc.update("""
                    UPDATE account_blocks SET blocked_at=now()-interval '2 hours', scheduled_end_at=now()-interval '1 hour'
                    WHERE account_id=?
                    """, r.account());
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                problem(r.token(), r.device().toString(), 403, "account-blocked", "en");
                problem(r.token(), y.toString(), 403, "account-blocked", "en");
            });
            try (var expire = writer.prepareStatement("SELECT expire_account(?)")) {
                expire.setObject(1, r.account());
                try (var row = expire.executeQuery()) {
                    assertTrue(row.next());
                    assertEquals("EXPIRED", row.getString(1));
                }
            }
            writer.commit();
        }
        revoked(r);
        allowed(new Registration(r.token(), r.account(), r.player(), y));
    }

    private void transition(Connection writer, Registration r, String action, long revision) throws Exception {
        try (var sql = writer.prepareStatement("""
                SELECT outcome FROM installation_transition(?,?,?,?,?,'tester','test')
                """)) {
            sql.setQueryTimeout(5);
            sql.setObject(1, r.account());
            sql.setObject(2, r.device());
            sql.setString(3, action);
            sql.setLong(4, revision);
            sql.setObject(5, UUID.randomUUID());
            try (var result = sql.executeQuery()) {
                assertTrue(result.next());
                assertEquals("APPLIED", result.getString(1));
            }
        }
    }

    private void revoke(Registration r) throws Exception {
        try (Connection writer = dataSource.getConnection()) {
            transition(writer, r, "REVOKE", 0);
        }
    }

    @RepeatedTest(2)
    void observesOnlyCommittedTransitionsAndPutRechecksAccess() throws Exception {
        var r = register(UUID.randomUUID());
        UUID game = UUID.randomUUID();
        authenticated(profile(handle()), r.token()).andExpect(status().isCreated());
        authenticated(submit(game, r.device(), r.player()), r.token()).andExpect(status().isCreated());
        try (Connection writer = dataSource.getConnection()) {
            writer.setAutoCommit(false);
            for (boolean commit : List.of(false, true)) {
                transition(writer, r, "REVOKE", 0);
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> allowed(r));
                if (commit) {
                    writer.commit();
                    revoked(r);
                } else {
                    writer.rollback();
                    allowed(r);
                }
            }
            var before = snapshot();
            authenticated(put(INSTALL + r.device()).contentType(MediaType.APPLICATION_JSON).content(DEVICE), r.token())
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("installation-revoked"));
            authenticated(submit(game, r.device(), r.player()), r.token())
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("installation-revoked"));
            assertEquals(before, snapshot());
            for (boolean commit : List.of(false, true)) {
                transition(writer, r, "ALLOW", 1);
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> revoked(r));
                if (commit) {
                    writer.commit();
                    allowed(r);
                } else {
                    writer.rollback();
                    revoked(r);
                }
            }
        }
    }

    @Test
    void freshBearerForSameAccountCannotRestoreRevokedRegistration() throws Exception {
        var claims = claims();
        UUID device = UUID.randomUUID();
        authenticated(put(INSTALL + device).contentType(MediaType.APPLICATION_JSON)
                .content(DEVICE), sign(claims, SIGNER)).andExpect(status().isCreated());
        assertEquals(1, jdbc.update("UPDATE installations SET revoked_at=now() WHERE installation_id=?", device));
        var before = snapshot();
        claims.put("jti", UUID.randomUUID().toString());
        String fresh = sign(claims, SIGNER);
        authenticated(get(ME), fresh).andExpect(status().isOk());
        var result = authenticated(put(INSTALL + device).contentType(MediaType.APPLICATION_JSON)
                .content(DEVICE.replace("ANDROID", "WINDOWS")), fresh)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("installation-revoked"));
        var body = mapper.readTree(result.andReturn().getResponse().getContentAsByteArray());
        assertTrue(java.util.Set.of("type", "title", "detail", "instance", "status", "code")
                .containsAll(body.propertyNames()));
        assertEquals(before, snapshot());
    }

    @Test
    void bearerReceiptIsPrivateEvenForNetwork() throws Exception {
        String token = sign(claims(), SIGNER);
        String name = handle();
        authenticated(profile(name), token).andExpect(status().isCreated());
        UUID player = jdbc.queryForObject("SELECT player_id FROM players WHERE handle=?", UUID.class, name);
        UUID device = UUID.randomUUID();
        authenticated(put(INSTALL + device).contentType(MediaType.APPLICATION_JSON).content(DEVICE), token)
                .andExpect(status().isCreated());
        jdbc.update("""
                INSERT INTO account_blocks(block_id, account_id, blocked_at, unblocked_at, reason, blocked_by,
                    unblocked_by, unblock_reason, origin)
                SELECT gen_random_uuid(),account_id,'2026-08-03 12:01Z','2026-08-03 12:03Z',
                    'private reason','admin','admin','test','ADMIN' FROM player_identities WHERE player_id=?
                """, player);
        String headerName = "X-Squares-Score-Eligibility";
        UUID game = UUID.randomUUID();
        String body = localSubmission(player, 8).replace("LOCAL","NETWORK").replace("GUEST","PROFILE");
        authenticated(put(GAMES + game).header("X-Squares-Installation-Id", device)
                .contentType(MediaType.APPLICATION_JSON).content(body), "invalid")
                .andExpect(status().isUnauthorized()).andExpect(header().doesNotExist(headerName));
        authenticated(put(GAMES + game).header("X-Squares-Installation-Id", device)
                .contentType(MediaType.APPLICATION_JSON).content(body), token)
                .andExpect(status().isCreated()).andExpect(header().string(headerName, "INELIGIBLE"))
                .andExpect(jsonPath("$.submissionStatus").value("ACCEPTED"));
        authenticated(get(GAMES + game), token).andExpect(status().isOk())
                .andExpect(header().string(headerName, "INELIGIBLE"));
        authenticated(get(GAMES + game), sign(claims(), SIGNER)).andExpect(status().isNotFound())
                .andExpect(header().doesNotExist(headerName));
        mvc.perform(get("/api/v1/leaderboards/casual")).andExpect(status().isOk())
                .andExpect(header().doesNotExist(headerName));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM games WHERE game_id=?", Integer.class, game));
    }

    @Test
    void freshBearerForDeletedIdentityCannotProvisionAnotherPlayer() throws Exception {
        var claims = claims();
        String original = sign(claims, SIGNER);
        String name = handle();
        authenticated(profile(name), original).andExpect(status().isCreated());
        assertEquals(1, jdbc.update("""
                UPDATE accounts SET status='DELETED' WHERE account_id=(
                    SELECT account_id FROM account_identities WHERE issuer=? AND subject=?)
                """, ISSUER, claims.get("sub")));
        var deleted = snapshot();
        claims.put("jti", UUID.randomUUID().toString());
        String fresh = sign(claims, SIGNER);
        assertNotEquals(original, fresh);
        for (String token : List.of(original, fresh)) {
            denied(get(ME), token, "DELETED", true);
            denied(profile(handle()), token, "DELETED", true);
            denied(get(INSTALL + UUID.randomUUID()), token, "DELETED", true);
            assertEquals(deleted, snapshot());
        }
    }

    private String handle() {
        return "p" + UUID.randomUUID().toString().substring(0, 8);
    }

    private MockHttpServletRequestBuilder profile(String handle) {
        return put(PROFILE).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"handle":"%s","displayName":"Test"}
                        """.formatted(handle));
    }

    private MockHttpServletRequestBuilder submit(UUID game, UUID installation, UUID player) {
        return put(GAMES + game).header("X-Squares-Installation-Id", installation)
                .contentType(MediaType.APPLICATION_JSON).content(localSubmission(player, 8));
    }

    private ResultActions authenticated(MockHttpServletRequestBuilder request, String token) throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + token));
    }

    // MockMvc sees MVC output before the container suppresses the HEAD body.
    private void headOnWire(String path, String token, int expected) throws Exception {
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10000);
            String message = "HEAD " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + port
                    + "\r\nAuthorization: Bearer " + token + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(message.getBytes(StandardCharsets.US_ASCII));
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            assertTrue(response.startsWith("HTTP/1.1 " + expected + " "), path);
            int end = response.indexOf("\r\n\r\n");
            assertTrue(end >= 0, path);
            assertEquals(end + 4, response.length(), path);
        }
    }

    private void denied(MockHttpServletRequestBuilder operation, String token, String state,
                        boolean english) throws Exception {
        if (english) {
            operation.header("Accept-Language", "en");
        }
        boolean blocked = state.equals("BLOCKED");
        var result = authenticated(operation, token).andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.code").value(blocked ? "account-blocked" : "account-deleted"))
                .andExpect(jsonPath("$.title").value(english
                        ? (blocked ? "Account blocked" : "Account deleted")
                        : (blocked ? "Účet je zablokován" : "Účet byl odstraněn")))
                .andExpect(jsonPath("$.detail").value(english
                        ? (blocked ? "Personal operations are unavailable while the account is blocked."
                                   : "Personal operations are no longer available for this account.")
                        : (blocked ? "Po dobu blokace nejsou osobní operace povoleny."
                                   : "Osobní operace pro tento účet již nejsou dostupné.")));
        var body = mapper.readTree(result.andReturn().getResponse().getContentAsByteArray());
        assertTrue(java.util.Set.of("type", "title", "detail", "instance", "status", "code")
                .containsAll(body.propertyNames()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BLOCKED", "DELETED"})
    void allPersonalOperationsCheckCurrentState(String state, CapturedOutput output) throws Exception {
        String taken = handle();
        String otherToken = sign(claims(), SIGNER);
        authenticated(profile(taken), otherToken).andExpect(status().isCreated());
        UUID foreignGame = UUID.randomUUID();
        UUID foreignInstallation = UUID.randomUUID();
        authenticated(put(INSTALL + foreignInstallation).contentType(MediaType.APPLICATION_JSON)
                .content(DEVICE), otherToken).andExpect(status().isCreated());
        UUID foreignPlayer = jdbc.queryForObject("SELECT player_id FROM players WHERE handle=?", UUID.class, taken);
        authenticated(submit(foreignGame, foreignInstallation, foreignPlayer), otherToken)
                .andExpect(status().isCreated());
        for (boolean populated : List.of(false, true)) {
            var claims = claims();
            String token = sign(claims, SIGNER);
            UUID account = UUID.randomUUID();
            UUID player = UUID.randomUUID();
            UUID installation = UUID.randomUUID();
            UUID game = UUID.randomUUID();
            jdbc.update("INSERT INTO accounts VALUES (?, 'ACTIVE', now(), now())", account);
            UUID block = UUID.randomUUID();
            jdbc.update("INSERT INTO account_identities VALUES (?, ?, ?, now())", ISSUER, claims.get("sub"), account);
            List<String> reads = List.of(ME, PROFILE, ME + "/leaderboards/casual", GAMES + game);
            if (populated) {
                jdbc.update("INSERT INTO player_identities VALUES (?, ?, now(), now())", player, account);
                String name = handle();
                jdbc.update("INSERT INTO players VALUES (?, ?, ?, 'Owner', 1, now(), now())", player, name, name);
                jdbc.update("""
                        INSERT INTO installations VALUES (?, ?, 'WINDOWS', '4.7.0', '4.7.0', 'cs', now(), now(), NULL)
                        """, account, installation);
                // Create the exact replay payload with the production serializer, without a prior GET.
                authenticated(submit(game, installation, player), token).andExpect(status().isCreated());
                authenticated(submit(game, installation, player), token).andExpect(status().isOk());
                for (String path : reads) {
                    authenticated(get(path), token).andExpect(status().isOk());
                    authenticated(head(path), token).andExpect(status().isOk());
                    headOnWire(path, token, 200);
                }
                authenticated(get(GAMES + game), otherToken).andExpect(status().isNotFound());
            }
            if (state.equals("BLOCKED")) {
                assertEquals("CREATED", jdbc.queryForObject(
                        "SELECT block_account(?,?,'test','test')", String.class, account, block));
            } else {
                jdbc.update("UPDATE accounts SET status='DELETED' WHERE account_id=?", account);
            }
            UUID publicPlayer = player;
            if (populated && state.equals("DELETED")) {
                mvc.perform(get("/api/v1/leaderboards/casual")).andExpect(status().isServiceUnavailable());
                jdbc.update("INSERT INTO account_removals(request_id,account_id) VALUES (gen_random_uuid(),?)", account);
                jdbc.update("UPDATE account_removals SET phase='PROCESSING' WHERE account_id=?", account);
                publicPlayer = jdbc.queryForObject("""
                        INSERT INTO removal_aliases(player_id,account_id) VALUES (?,?) RETURNING public_id
                        """, UUID.class, player, account);
                assertNotEquals(player, publicPlayer);
            }
            UUID revoked = UUID.randomUUID();
            if (populated) {
                jdbc.update("""
                        INSERT INTO installations VALUES (?, ?, 'WINDOWS', '4.7.0', '4.7.0', 'cs', now(), now(), now())
                        """, account, revoked);
            }
            var before = snapshot();
            for (int attempt = 0; attempt < 2; attempt++) {
                denied(submit(game, installation, player), token, state, attempt == 1);
                denied(submit(game, revoked, player), token, state, attempt == 1);
            }
            denied(submit(UUID.randomUUID(), installation, player), token, state, false);
            denied(submit(game, UUID.randomUUID(), player), token, state, false);
            denied(profile(taken), token, state, true);
            denied(profile(handle()), token, state, false);
            for (UUID id : List.of(installation, revoked, UUID.randomUUID())) {
                denied(put(INSTALL + id).contentType(MediaType.APPLICATION_JSON).content(DEVICE), token, state, true);
            }
            for (String path : reads) {
                denied(get(path), token, state, false);
                authenticated(head(path), token).andExpect(status().isForbidden());
                headOnWire(path, token, 403);
            }
            denied(get(GAMES + UUID.randomUUID()), token, state, true);
            denied(get(GAMES + foreignGame), token, state, false);
            denied(submit(foreignGame, foreignInstallation, foreignPlayer), token, state, true);
            authenticated(put(PROFILE).contentType(MediaType.APPLICATION_JSON).content("{}"), token)
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("validation-failed"));
            authenticated(put(GAMES + game).contentType(MediaType.APPLICATION_JSON)
                    .content(localSubmission(player, 8)), token).andExpect(status().isBadRequest());
            request(sign(claims, OTHER), null, output).andExpect(status().isUnauthorized())
                    .andExpect(content().string(""));
            for (String path : List.of("/api/v1/meta", "/api/v1/leaderboards/casual", "/actuator/health")) {
                mvc.perform(get(path)).andExpect(status().isOk());
                mvc.perform(head(path)).andExpect(status().isOk());
                authenticated(get(path), token).andExpect(status().isOk());
                authenticated(head(path), token).andExpect(status().isOk());
                headOnWire(path, token, 200);
            }
            if (populated) {
                String body = authenticated(get("/api/v1/leaderboards/casual"), token).andReturn()
                        .getResponse().getContentAsString();
                assertTrue(body.contains(publicPlayer.toString()));
                assertEquals(state.equals("BLOCKED"), body.contains(player.toString()));
            }
            assertEquals(before, snapshot());
            if (populated && state.equals("BLOCKED")) {
                assertEquals("UNBLOCKED", jdbc.queryForObject(
                        "SELECT unblock_account(?,?,'test','end')", String.class, account, block));
                authenticated(submit(game, installation, player), token).andExpect(status().isOk());
                authenticated(submit(game, revoked, player), token).andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.code").value("installation-revoked"));
                authenticated(put(INSTALL + revoked).contentType(MediaType.APPLICATION_JSON).content(DEVICE), token)
                        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("installation-revoked"));
                String invalid = sign(claims, OTHER);
                authenticated(submit(game, revoked, player), invalid).andExpect(status().isUnauthorized());
                authenticated(put(INSTALL + revoked).contentType(MediaType.APPLICATION_JSON).content(DEVICE), invalid)
                        .andExpect(status().isUnauthorized());
                request(token, null, output).andExpect(status().isOk())
                        .andExpect(jsonPath("$.playerId").value(player.toString()));
            }
        }
    }

    @Test
    void schedulerClosesDueBlockWithoutPersonalRequest() throws Exception {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts VALUES (?, 'BLOCKED', now(), now())", id);
        assertEquals("BLOCKED", jdbc.queryForObject(
                "SELECT status FROM accounts WHERE account_id=?", String.class, id));
        jdbc.update("""
                INSERT INTO account_blocks (block_id,account_id,blocked_at,scheduled_end_at,reason,blocked_by,origin)
                VALUES (gen_random_uuid(),?,now()-interval '2 hours',now()-interval '1 hour','test','test','ADMIN')
                """, id);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        while (!jdbc.queryForObject("""
                SELECT status='ACTIVE' AND unblocked_by='system:expiry' AND updated_at=unblocked_at
                  AND unblocked_at > scheduled_end_at AND upper(effective_period)=scheduled_end_at
                FROM accounts JOIN account_blocks USING(account_id) WHERE account_id=?
                """, Boolean.class, id)) {
            assertTrue(System.nanoTime() < deadline, "Scheduled expiry did not run");
            java.util.concurrent.TimeUnit.MILLISECONDS.sleep(50);
        }
    }

    enum Invalid {
        SIGNATURE, ISSUER, NO_ISSUER, NO_AUDIENCE, EMPTY_STRING, EMPTY_ARRAY, OTHER_API,
        SIMILAR_API, NO_SUBJECT, EMPTY_SUBJECT, BLANK_SUBJECT, EXPIRED, FUTURE,
        NO_EXPIRY, NULL_EXPIRY, OBJECT_EXPIRY
    }

    @ParameterizedTest
    @EnumSource(Invalid.class)
    void rejectsInvalidBearer(Invalid invalid, CapturedOutput output) throws Exception {
        var claims = claims();
        switch (invalid) {
            case SIGNATURE -> { } // Same kid, different signing key.
            case ISSUER -> claims.put("iss", ISSUER + "/");
            case NO_ISSUER -> claims.remove("iss");
            case NO_AUDIENCE -> claims.remove("aud");
            case EMPTY_STRING -> claims.put("aud", "");
            case EMPTY_ARRAY -> claims.put("aud", List.of());
            case OTHER_API -> claims.put("aud", "other-api");
            case SIMILAR_API -> claims.put("aud", "squares-api-extra");
            case NO_SUBJECT -> claims.remove("sub");
            case EMPTY_SUBJECT -> claims.put("sub", "");
            case BLANK_SUBJECT -> claims.put("sub", " \t ");
            case EXPIRED -> claims.put("exp", Instant.now().minusSeconds(600).getEpochSecond());
            case FUTURE -> claims.put("nbf", Instant.now().plusSeconds(600).getEpochSecond());
            case NO_EXPIRY -> claims.remove("exp");
            case NULL_EXPIRY -> claims.put("exp", null);
            case OBJECT_EXPIRY -> claims.put("exp", Map.of("invalid", true));
        }
        var before = snapshot();
        String invalidToken = sign(claims, invalid == Invalid.SIGNATURE ? OTHER : SIGNER);
        verifyDevice(invalidToken, UUID.randomUUID().toString(), "en")
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate",
                        org.hamcrest.Matchers.startsWith("Bearer error=\"invalid_token\"")))
                .andExpect(header().doesNotExist("Content-Type"))
                .andExpect(content().string(""))
                .andExpect(result -> assertNull(result.getHandler()));
        request(invalidToken, null, output)
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate",
                        org.hamcrest.Matchers.startsWith("Bearer error=\"invalid_token\"")))
                .andExpect(content().string(""))
                .andExpect(result -> assertNull(result.getHandler()));
        assertEquals(before, snapshot());
    }

    @Test
    void missingBearerUsesLocalizedProblem(CapturedOutput output) throws Exception {
        var before = snapshot();
        for (boolean english : List.of(false, true)) {
            mvc.perform(get(INSTALL + UUID.randomUUID()).header("Accept-Language", english ? "en" : "cs"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().doesNotExist("WWW-Authenticate"))
                    .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                    .andExpect(content().contentType("application/problem+json"))
                    .andExpect(jsonPath("$.code").value("unauthorized"))
                    .andExpect(jsonPath("$.title").value(english
                            ? "Authentication required" : "Vyžadováno přihlášení"));
            request(null, english ? "en" : null, output)
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().doesNotExist("WWW-Authenticate"))
                    .andExpect(content().contentType("application/problem+json"))
                    .andExpect(jsonPath("$.code").value("unauthorized"))
                    .andExpect(jsonPath("$.title").value(english
                            ? "Authentication required" : "Vyžadováno přihlášení"));
            assertEquals(before, snapshot());
        }
    }
}
