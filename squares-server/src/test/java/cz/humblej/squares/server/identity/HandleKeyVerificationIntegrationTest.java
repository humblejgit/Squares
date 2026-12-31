package cz.humblej.squares.server.identity;

import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Isolated
@ExtendWith(ContextShutdownCheck.class)
@ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Import(IdentityApiIntegrationTest.TestJwtConfiguration.class)
class HandleKeyVerificationIntegrationTest {
    private static final String ISSUER = "https://identity.squares.test";
    private static final String PROFILE = "/api/v1/me/profile";
    private static final String OLD = "1:" + material(0);
    private static final String CURRENT = "2:" + material(32);

    private static String material(int start) {
        byte[] bytes = new byte[32];
        IntStream.range(0, 32).forEach(i -> bytes[i] = (byte) (start + i));
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("humblej.identity.oidc.issuer", () -> ISSUER);
        registry.add("humblej.identity.oidc.audience", () -> "squares-api");
        registry.add("humblej.identity.oidc.jwk-set-uri", () -> ISSUER + "/jwks");
        registry.add("squares.handles.keys", () -> (restored && !wrongOld ? OLD : "1:" + material(1)) + "," + CURRENT);
        registry.add("squares.handles.reference-file", () -> referenceFile);
        registry.add("squares.handles.active", () -> restored ? "2" : "1");
    }

    @Autowired private JdbcTemplate db;
    @Autowired private HandleRegistry registry;
    @Autowired private ObjectMapper mapper;
    private MockMvc mvc;
    private TransactionTemplate tx;

    @BeforeEach
    void setup(@Autowired WebApplicationContext context, @Autowired PlatformTransactionManager transactions) {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        tx = new TransactionTemplate(transactions);
    }

    private ResultActions profile(String subject, String handle, String display) throws Exception {
        var body = mapper.createObjectNode().put("handle", handle).put("displayName", display);
        return mvc.perform(put(PROFILE).with(jwt().jwt(j -> j.issuer(ISSUER).subject(subject)))
                .contentType("application/json").content(body.toString()));
    }

    private ResultActions profile(String subject, String handle) throws Exception {
        return profile(subject, handle, "Mango");
    }

    private UUID account(String subject) {
        return db.queryForObject("SELECT account_id FROM account_identities WHERE subject=?", UUID.class, subject);
    }

    private int count(String table, String condition, Object... args) {
        return db.queryForObject("SELECT count(*) FROM " + table + " WHERE " + condition, Integer.class, args);
    }

    private void absent(String subject) {
        assertEquals(0, count("player_identities", "account_id=?", account(subject)));
    }

    private String conflict(String subject, String handle) throws Exception {
        return profile(subject, handle).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("handle-unavailable"))
                .andReturn().getResponse().getContentAsString();
    }

    private static HandleKeys configured(String ring, String active, String file) {
        var env = new MockEnvironment().withProperty("squares.handles.keys", ring)
                .withProperty("squares.handles.active", active);
        if (file != null) env.setProperty("squares.handles.reference-file", file);
        return new HandleKeys(env);
    }

    private static String referenceFile;
    private static String originalRow;
    // Fresh Spring contexts share this one synthetic database across the restart sequence.
    private static boolean restored;
    private static boolean wrongOld;

    @org.junit.jupiter.api.io.TempDir
    static java.nio.file.Path referenceDirectory;

    @org.junit.jupiter.api.BeforeAll
    static void references() throws Exception {
        referenceFile = HandleTestReferences.file(referenceDirectory, HandleTestReferences.BOTH);
    }

    private String reservationRow() {
        return db.queryForObject("SELECT xmin::text || ':' || ctid::text FROM reserved_handles", String.class);
    }

    @Test
    @Order(1)
    @DirtiesContext
    void substitutedKey() throws Exception {
        assertThrows(HandleKeys.Unavailable.class, () -> registry.reserve("first"));
        assertEquals(0, count("reserved_handles", "true"));
        var trusted = new HandleRegistry(db, configured(OLD + "," + CURRENT, "1", referenceFile));
        tx.executeWithoutResult(s -> assertTrue(trusted.reserve("mango")));
        originalRow = reservationRow();
        assertEquals(1, count("reserved_handles", "key_version=1"));
        assertEquals(0, count("players", "normalized_handle='mango'"));
        assertEquals(0, count("removal_aliases", "public_handle='mango'"));

        mvc.perform(get(PROFILE).with(jwt().jwt(j -> j.issuer(ISSUER).subject("owner"))))
                .andExpect(status().isNotFound());
        UUID owner = account("owner");
        db.update("""
                INSERT INTO players SELECT player_id,'taken','taken','Mango',7,now(),now()
                FROM player_identities WHERE account_id=?
                """, owner);
        UUID second = UUID.randomUUID();
        UUID secondPlayer = UUID.randomUUID();
        db.update("INSERT INTO accounts VALUES (?,'ACTIVE',now(),now())", second);
        db.update("INSERT INTO player_identities VALUES (?,?,now(),now())", secondPlayer, second);
        db.update("INSERT INTO players VALUES (?,'other','other','Other',1,now(),now())", secondPlayer);
        String response = null;
        for (String who : List.of("applicant", "owner")) {
            for (String name : List.of("free-name", "Mango", "MANGO", "mango", who.equals("owner") ? "other" : "taken")) {
                var result = profile(who, name).andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.code").value("handle-check-unavailable"))
                        .andReturn().getResponse().getContentAsString();
                if (response == null) response = result;
                assertTrue(response.equals(result));
                assertFalse(result.contains(name) || result.contains(material(1)) || result.contains("mismatch"));
            }
        }
        absent("applicant");
        assertEquals(1, count("players", "handle='taken' AND revision=7 AND display_name='Mango'"));
        assertEquals(2, count("players", "true"));
        assertThrows(HandleKeys.Unavailable.class, () -> registry.reserve("other"));
        UUID player = db.queryForObject("SELECT player_id FROM player_identities WHERE account_id=?", UUID.class, owner);
        assertThrows(HandleKeys.Unavailable.class, () ->
                tx.executeWithoutResult(s -> registry.reserveLast(owner, player)));
        assertEquals(originalRow, reservationRow());
        mvc.perform(get(PROFILE).with(jwt().jwt(j -> j.issuer(ISSUER).subject("owner"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(7));
        profile("owner", "TAKEN").andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(7));
        profile("owner", "taken", "New").andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(8));
        profile("owner", "bad name").andExpect(status().isBadRequest());
        mvc.perform(put(PROFILE).contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
        assertEquals("CREATED", db.queryForObject("SELECT block_account(?,?,'test','test')",
                String.class, owner, UUID.randomUUID()));
        profile("owner", "free-name").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("account-blocked"));
        db.update("UPDATE accounts SET status='DELETED' WHERE account_id=?", account("applicant"));
        profile("applicant", "free-name").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("account-deleted"));
        restored = true;
    }

    @Test
    @Order(2)
    @DirtiesContext
    void restartedWithBothVersions() throws Exception {
        assertTrue(restored);
        assertEquals(originalRow, reservationRow());
        for (String name : List.of("mango", "Mango", "MANGO")) conflict("restored", name);
        absent("restored");
        profile("restored", "free-name").andExpect(status().isCreated());
        assertFalse(registry.reserve("Mango"));
        assertEquals(originalRow, reservationRow());
        assertTrue(registry.reserve("fresh"));
        assertEquals(1, count("reserved_handles", "key_version=2"));
        assertEquals(conflict("other", "fresh"), conflict("other", "mango"));
        wrongOld = true;
    }

    @Test
    @Order(3)
    void substitutedOlderVersionBlocksEvenValidActiveWriter() throws Exception {
        assertTrue(restored && wrongOld);
        for (String name : List.of("another-free", "mango", "fresh", "taken")) {
            for (String subject : List.of("newcomer", "restored")) {
                profile(subject, name).andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.code").value("handle-check-unavailable"));
            }
        }
        absent("newcomer");
        assertThrows(HandleKeys.Unavailable.class, () -> registry.reserve("another-free"));
        assertEquals(2, count("reserved_handles", "true"));
        assertEquals(1, count("players", "handle='free-name' AND revision=1"));
    }

    @Test
    @Order(4)
    void invalidInputsAndDiagnostics(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir,
                                     org.springframework.boot.test.system.CapturedOutput output) throws Exception {
        String both = OLD + "," + CURRENT;
        String bad = "synthetic-invalid-configuration";
        String missing = dir.resolve("not-readable").toString();
        String one = HandleTestReferences.ONE;
        String two = HandleTestReferences.TWO;
        for (String ring : List.of("1:" + material(1) + "," + CURRENT, OLD + ",2:" + material(33),
                "1:" + material(32) + ",2:" + material(0), OLD + "," + OLD, "01:" + material(0),
                "0:" + material(0), "1:AA==", bad, both.substring(0, both.length() - 1))) {
            reject(configured(ring, "2", referenceFile));
        }
        for (String refs : List.of(one, two, one + "," + one, "01:" + one.substring(2) + "," + two,
                "1:AA==," + two, "1:!," + two, "1:" + material(0) + "," + two,
                "1:" + two.substring(2) + ",2:" + one.substring(2), "", one + "," + two + "," + two)) {
            reject(configured(both, "2", HandleTestReferences.file(dir, refs)));
        }
        reject(configured(both, "2", null));
        reject(configured(both, "2", missing));
        reject(configured(both, "3", referenceFile));
        reject(configured(both, "02", referenceFile));
        var verified = configured(both, "2", referenceFile);
        var file = java.nio.file.Path.of(referenceFile);
        java.nio.file.Files.writeString(file, bad);
        verified.requireCoverage(List.of(1, 2));
        assertEquals(2, verified.active());
        reject(configured(both, "2", referenceFile));
        String logs = output.getAll();
        assertTrue(logs.contains("reference mismatch"));
        for (String sensitive : List.of(material(0), material(1), material(32), one.substring(2),
                two.substring(2), bad, missing, "mango")) assertFalse(logs.contains(sensitive));
    }

    private void reject(HandleKeys keys) {
        assertThrows(HandleKeys.Unavailable.class, keys::active);
        assertThrows(HandleKeys.Unavailable.class, () -> keys.requireCoverage(List.of()));
        assertThrows(HandleKeys.Unavailable.class, () -> keys.tag(1, "mango"));
    }
}
