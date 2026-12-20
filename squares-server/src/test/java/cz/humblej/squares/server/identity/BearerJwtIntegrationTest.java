package cz.humblej.squares.server.identity;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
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
                SELECT row_to_json(a)::text FROM accounts a
                UNION ALL SELECT row_to_json(i)::text FROM account_identities i
                UNION ALL SELECT row_to_json(p)::text FROM player_identities p
                UNION ALL SELECT row_to_json(s)::text FROM players s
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
        request(sign(claims, invalid == Invalid.SIGNATURE ? OTHER : SIGNER), null, output)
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
