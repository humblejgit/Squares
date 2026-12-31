package cz.humblej.squares.server.identity;

import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Import(IdentityApiIntegrationTest.TestJwtConfiguration.class)
class HandleRegistryIntegrationTest {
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

    private static String referenceFile;

    @org.junit.jupiter.api.io.TempDir
    static java.nio.file.Path referenceDirectory;

    @org.junit.jupiter.api.BeforeAll
    static void references() throws Exception {
        referenceFile = HandleTestReferences.file(referenceDirectory, HandleTestReferences.BOTH);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("humblej.identity.oidc.issuer", () -> ISSUER);
        registry.add("humblej.identity.oidc.audience", () -> "squares-api");
        registry.add("humblej.identity.oidc.jwk-set-uri", () -> ISSUER + "/jwks");
        registry.add("squares.handles.keys", () -> OLD + "," + CURRENT);
        registry.add("squares.handles.active", () -> "2");
        registry.add("squares.handles.reference-file", () -> referenceFile);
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

    @Test
    @Order(1)
    void validationAndTurkishLocale() throws Exception {
        Locale before = Locale.getDefault();
        Locale format = Locale.getDefault(Locale.Category.FORMAT);
        Locale display = Locale.getDefault(Locale.Category.DISPLAY);
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertEquals("iii", HandleRegistry.normalize("III"));
            profile("bounds", "I_1").andExpect(status().isCreated()).andExpect(jsonPath("$.handle").value("i_1"));
            profile("bounds", "1-" + "I".repeat(22)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.handle").value("1-" + "i".repeat(22)));
        } finally {
            Locale.setDefault(before);
            Locale.setDefault(Locale.Category.FORMAT, format);
            Locale.setDefault(Locale.Category.DISPLAY, display);
        }
        for (String invalid : new String[]{null, "", "ab", "a".repeat(25), "-abc", "_abc", "ab.c",
                " abc", "abc ", "a b", "abc\n", "abc\r\n", "čau", "Key", "İii", "Ａbc"}) {
            profile("invalid", invalid).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("validation-failed"));
        }
        assertEquals(0, count("account_identities", "subject='invalid'"));
        mvc.perform(put(PROFILE).contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
    }

    @Test
    @Order(2)
    void canonicalReplayRenameAndRelease() throws Exception {
        for (String name : List.of("mango", "Mango", "MANGO")) {
            String owner = "owner-" + name;
            profile(owner, name).andExpect(status().isCreated()).andExpect(jsonPath("$.handle").value("mango"))
                    .andExpect(header().string("ETag", "\"1\""));
            profile(owner, "MANGO").andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(1));
            profile(owner, "Mango", "Fruit").andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(2));
            profile(owner, "free-" + name.hashCode()).andExpect(status().isOk());
            String editor = "editor-" + name;
            profile(editor, "temp-name").andExpect(status().isCreated());
            profile(editor, name).andExpect(status().isOk()).andExpect(jsonPath("$.handle").value("mango"));
            profile(editor, "released-" + name.hashCode()).andExpect(status().isOk());
        }
    }

    @Test
    @Order(3)
    void configAndIndependentVector(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var empty = new HandleKeys(new MockEnvironment());
        var legacy = new HandleRegistry(db, empty);
        tx.executeWithoutResult(s -> assertEquals("abc", legacy.assign("ABC", null)));
        assertThrows(HandleKeys.Unavailable.class, () -> tx.executeWithoutResult(s -> legacy.reserve("abc")));
        for (String bad : List.of("bad", "1:AA==", OLD + "," + OLD, "0:" + material(0))) {
            var keys = new HandleKeys(new MockEnvironment().withProperty("squares.handles.keys", bad));
            assertThrows(HandleKeys.Unavailable.class, () -> keys.requireCoverage(List.of()));
        }
        String one = HandleTestReferences.file(directory, HandleTestReferences.ONE);
        var keys = new HandleKeys(new MockEnvironment().withProperty("squares.handles.keys", OLD)
                .withProperty("squares.handles.reference-file", one));
        assertThrows(HandleKeys.Unavailable.class, keys::active);
        assertThrows(HandleKeys.Unavailable.class, () -> keys.requireCoverage(List.of(1, 2)));
        // Independent Python hmac.digest vector, bytes 00..1f.
        assertArrayEquals(HexFormat.of().parseHex("36a96b86ae872bc160bde2f726467f430624d3b09e0bb039364bee261caa9d98"),
                keys.tag(1, "mango"));
        var wrong = new HandleKeys(new MockEnvironment().withProperty("squares.handles.keys", "1:" + material(1))
                .withProperty("squares.handles.reference-file", one));
        assertThrows(HandleKeys.Unavailable.class, () -> wrong.requireCoverage(List.of(1)));
        assertThrows(HandleKeys.Unavailable.class, () -> wrong.tag(1, "mango"));
    }

    @Test
    @Order(4)
    void firstReservationBlocksKeylessWriterEvenForAnotherName() throws Exception {
        var keyless = new HandleRegistry(db, new HandleKeys(new MockEnvironment()));
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = tx.execute(s -> {
                int holder = db.queryForObject("SELECT pg_backend_pid()", Integer.class);
                assertEquals(0, count("reserved_handles", "true"));
                assertTrue(registry.reserve("first-reservation"));
                var future = worker.submit(() -> assertThrows(HandleKeys.Unavailable.class,
                        () -> tx.executeWithoutResult(other -> keyless.assign("unrelated", null))));
                awaitBlocked(holder, future);
                return future;
            });
            assertNotNull(pending.get(20, TimeUnit.SECONDS));
        }
        assertEquals(1, count("reserved_handles", "key_version=2"));
        assertEquals(0, count("players", "handle='unrelated'"));
    }

    @Test
    @Order(5)
    void unrelatedUniqueFailureRollsBackInsteadOfClaimingHandleConflict() throws Exception {
        profile("seed", "seed-name", "UniqueTest").andExpect(status().isCreated());
        db.execute("CREATE UNIQUE INDEX fixture_display ON players(display_name) WHERE display_name='UniqueTest'");
        try {
            var failure = assertThrows(jakarta.servlet.ServletException.class,
                    () -> profile("failed", "different-name", "UniqueTest"));
            assertInstanceOf(org.springframework.dao.DuplicateKeyException.class, failure.getCause());
            absent("failed");
            assertEquals(0, count("players", "handle='different-name'"));
        } finally {
            db.execute("DROP INDEX fixture_display");
        }
    }

    @Test
    @Order(5)
    void rotationReservationAndAlias() throws Exception {
        profile("fruit", "former").andExpect(status().isCreated());
        profile("fruit", "Mango").andExpect(status().isOk());
        UUID owner = account("fruit");
        UUID player = db.queryForObject("SELECT player_id FROM player_identities WHERE account_id=?", UUID.class, owner);
        var oldRegistry = new HandleRegistry(db, new HandleKeys(new MockEnvironment()
                .withProperty("squares.handles.reference-file", referenceFile)
                .withProperty("squares.handles.keys", OLD + "," + CURRENT).withProperty("squares.handles.active", "1")));
        tx.executeWithoutResult(s -> {
            assertTrue(oldRegistry.reserveLast(owner, player));
            db.update("UPDATE players SET handle='fixture',normalized_handle='fixture' WHERE player_id=?", player);
        });
        assertEquals(0, count("players", "normalized_handle='mango'"));
        assertEquals(0, count("removal_aliases", "public_handle='mango'"));
        int activeBefore = count("reserved_handles", "key_version=2");
        assertFalse(registry.reserve("MANGO"));
        assertEquals(1, count("reserved_handles", "key_version=1"));
        assertEquals(activeBefore, count("reserved_handles", "key_version=2"));
        assertTrue(registry.reserve("fresh"));
        assertFalse(registry.reserve("Fresh"));
        assertEquals(activeBefore + 1, count("reserved_handles", "key_version=2"));
        profile("edit", "Former").andExpect(status().isCreated());
        String expected = conflict("new", "Mango");
        db.update("UPDATE accounts SET status='DELETED' WHERE account_id=?", owner);
        db.update("INSERT INTO account_removals(request_id,account_id) VALUES(gen_random_uuid(),?)", owner);
        db.update("UPDATE account_removals SET phase='PROCESSING' WHERE account_id=?", owner);
        String alias = db.queryForObject("""
                INSERT INTO removal_aliases(player_id,account_id) VALUES (?,?) RETURNING public_handle
                """, String.class, player, owner);
        for (String name : List.of("mango", "Mango", "MANGO", "Fresh", "fixture", "Former", alias,
                alias.toUpperCase(Locale.ROOT))) {
            assertEquals(expected, conflict("new", name));
            if (!name.equals("Former")) assertEquals(expected, conflict("edit", name));
        }
        absent("new");
        assertEquals(1, count("players", "handle='former' AND revision=1 AND display_name='Mango'"));
        profile("new", "anon-available").andExpect(status().isCreated());
        tx.executeWithoutResult(s -> {
            assertTrue(registry.reserve("temporary"));
            s.setRollbackOnly();
        });
        profile("rollback", "temporary").andExpect(status().isCreated());
    }

    private void awaitBlocked(int pid, java.util.concurrent.Future<?> future) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!db.queryForObject("""
                SELECT EXISTS(SELECT FROM pg_locks WHERE NOT granted AND pid<>? AND ?=ANY(pg_blocking_pids(pid)))
                """, Boolean.class, pid, pid)) {
            assertFalse(future.isDone());
            assertTrue(System.nanoTime() < end, "Expected database lock wait");
        }
    }

    private int putStatus(String subject, String name) {
        try {
            return profile(subject, name).andReturn().getResponse().getStatus();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @ParameterizedTest
    @Order(6)
    @ValueSource(strings = {"create", "rename", "reserve", "assign", "rollback"})
    void races(String mode) throws Exception {
        String name = "race-" + mode;
        String first = name + "-first";
        String second = name + "-second";
        boolean reserve = mode.equals("reserve") || mode.equals("rollback");
        boolean rollback = mode.equals("rollback");
        if (mode.equals("rename")) profile(second, "unchanged").andExpect(status().isCreated());
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = tx.execute(s -> {
                int pid = db.queryForObject("SELECT pg_backend_pid()", Integer.class);
                if (reserve) assertTrue(registry.reserve(name));
                else assertEquals(201, putStatus(first, name));
                var future = worker.submit(() -> {
                    if (!mode.equals("assign")) return putStatus(second, name.toUpperCase(Locale.ROOT));
                    assertThrows(HandleUnavailableException.class, () -> registry.reserve(name));
                    return -1;
                });
                awaitBlocked(pid, future);
                if (rollback) s.setRollbackOnly();
                return future;
            });
            assertEquals(mode.equals("assign") ? -1 : rollback ? 201 : 409, pending.get(20, TimeUnit.SECONDS));
        }
        assertEquals(mode.equals("reserve") ? 0 : 1, count("players", "handle=?", name));
        if (mode.equals("rename")) assertEquals(1, count("players", "handle='unchanged' AND revision=1"));
        if (mode.equals("create") || mode.equals("reserve")) absent(second);
        if (mode.equals("reserve")) assertFalse(registry.reserve(name));
        else assertThrows(HandleUnavailableException.class, () -> registry.reserve(name));
    }

    // Unknown versions are deliberately permanent in V9. Run this case last.
    @Test
    @Order(7)
    void unknownVersionStopsAssignmentsButNotReads() throws Exception {
        profile("last", "remaining").andExpect(status().isCreated());
        db.update("INSERT INTO reserved_handles VALUES (99,?)", new byte[32]);
        for (String name : List.of("unused", "remaining", "Mango")) {
            profile("unknown", name).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("handle-check-unavailable"));
        }
        absent("unknown");
        profile("last", "unused").andExpect(status().isServiceUnavailable());
        mvc.perform(get(PROFILE).with(jwt().jwt(j -> j.issuer(ISSUER).subject("last"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.handle").value("remaining"))
                .andExpect(jsonPath("$.revision").value(1));
        profile("last", "REMAINING", "New").andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(2));
    }
}
