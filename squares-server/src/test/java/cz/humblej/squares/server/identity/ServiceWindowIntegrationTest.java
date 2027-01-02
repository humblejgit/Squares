package cz.humblej.squares.server.identity;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import com.zaxxer.hikari.HikariDataSource;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.ExposedPort;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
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
import cz.humblej.squares.server.submission.WindowLab;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@ExtendWith(ContextShutdownCheck.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(properties = {"humblej.identity.block-expiry-delay=PT1H","spring.datasource.hikari.minimum-idle=0"})
@Testcontainers
@Import(IdentityApiIntegrationTest.TestJwtConfiguration.class)
class ServiceWindowIntegrationTest {
    private static final String ISSUER = "https://identity.squares.test";
    private static final String PASSWORD = "synthetic-window-only";
    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:18.4-alpine")
            .withDatabaseName("windowlab").withUsername("labowner").withPassword(PASSWORD)
            .withCommand("postgres", "-c", "max_prepared_transactions=4")
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPortBindings(
                    new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(5432))));

    static Connection connect(String role) throws SQLException {
        return DriverManager.getConnection(PG.getJdbcUrl(), role, PASSWORD);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) throws SQLException {
        try (var owner = connect("labowner"); var st = owner.createStatement()) {
            st.execute("create role appgroup nologin");
            st.execute("create role labapp login inherit password '" + PASSWORD + "' in role appgroup");
        }
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", () -> "labapp");
        r.add("spring.datasource.password", () -> PASSWORD);
        r.add("spring.flyway.user", PG::getUsername);
        r.add("spring.flyway.password", () -> PASSWORD);
        r.add("spring.flyway.url", PG::getJdbcUrl);
        r.add("humblej.identity.oidc.issuer", () -> ISSUER);
        r.add("humblej.identity.oidc.audience", () -> "squares-api");
        r.add("humblej.identity.oidc.jwk-set-uri", () -> ISSUER + "/jwks");
    }

    @Autowired WebApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired HikariDataSource pool;
    MockMvc mockMvc;
    Connection owner;
    WindowLab lab;
    Player first;
    UUID game;
    WindowLab.Plan plan;
    static final Runnable NONE = () -> {};

    @BeforeEach
    void start() throws Exception {
        var bindings = PG.getContainerInfo().getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(5432));
        assertEquals(1, bindings.length);
        assertEquals("127.0.0.1", bindings[0].getHostIp());
        owner = connect("labowner");
        lab = new WindowLab(owner);
        try (var st = owner.createStatement()) {
            st.execute("create schema if not exists lab");
            st.execute("create table if not exists lab.plan(game_id uuid primary key, body text)");
            st.execute("create table if not exists lab.ready(game_id uuid primary key, version bigint)");
            st.execute("create table if not exists lab.used(game_id uuid, version bigint, pid int, xid bigint, primary key(game_id,version))");
            st.execute("grant usage on schema lab to appgroup");
            st.execute("grant select,insert,update,delete on " + WindowLab.TABLES + " to appgroup");
            st.execute("grant execute on all functions in schema public to appgroup");
        }
        mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        first = player(true);
        game = UUID.randomUUID();
        submit(first, game, "RED");
        plan = lab.prepare(game);
    }

    @AfterEach
    void close() throws SQLException {
        if (owner != null) owner.close();
    }

    void submit(Player p, UUID id, String seat) throws Exception {
        mockMvc.perform(put("/api/v1/me/game-submissions/{id}", id).with(identity(p.subject))
                .header("X-Squares-Installation-Id", p.installation).contentType(MediaType.APPLICATION_JSON)
                .content(networkSubmission(seat, p.id))).andExpect(status().isCreated());
    }

    int used() {
        return jdbc.queryForObject("select count(*) from lab.used where game_id=?", Integer.class, game);
    }

    static int scalar(Connection c, String sql) throws SQLException {
        try (var st = c.createStatement(); var rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    static void await(BooleanSupplier done) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "missing database barrier");
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000);
        }
    }

    void blocked(int holder, int waiter) {
        await(() -> jdbc.queryForObject("""
                select exists(select from pg_locks where not granted and locktype='relation'
                  and (?=0 or pid=?) and ?=any(pg_blocking_pids(pid)))
                """, Boolean.class, waiter, waiter, holder));
        var locks = jdbc.queryForList("""
                select pid,mode,relation::regclass::text as tab from pg_locks where not granted
                and locktype='relation' and (?=0 or pid=?) and ?=any(pg_blocking_pids(pid))
                """, waiter, waiter, holder);
        assertFalse(locks.isEmpty());
        System.out.println("WINDOW holder=" + holder + " waiting=" + locks);
    }

    String update() {
        return "update games set updated_at=updated_at+interval '1 second' where game_id='" + game + "'";
    }

    @Test
    void advisoryAlone() {
        assertEquals("USED", lab.run(plan, false, false, false, () -> {
            assertEquals(1, jdbc.update(update()));
            assertNotEquals(plan.baseline(), lab.snapshot(game));
            assertEquals(1, jdbc.queryForObject("select revision from game_history_revisions where game_id=?", Integer.class, game));
            assertEquals(0, used());
        }, NONE));
        assertEquals(1, used());
    }

    @RepeatedTest(2)
    void protectedWriters() throws Exception {
        String id = "'" + game + "'";
        List<String> operations = List.of(update(),
                "insert into lab.ready values (gen_random_uuid(),1)",
                "insert into unscored_game_submissions select game_id,submitted_by_account_id,"
                        + "submitted_by_player_id,installation_id,'RED',true,now(),now(),payload_hash,payload_hash "
                        + "from game_submissions where game_id=" + id,
                "update account_identities set subject=gen_random_uuid()::text where account_id="
                        + "(select submitted_by_account_id from game_submissions where game_id=" + id + ")",
                "delete from games where game_id=" + id,
                "update game_history_revisions set revision=2 where game_id=" + id,
                "insert into lab.used values (" + id + ",1,0,0)",
                "truncate lab.ready", "alter table lab.ready add column probe int",
                "lock table " + WindowLab.TABLES + " in exclusive mode");
        try (var app = connect("labapp"); var other = connect("labowner");
             var workers = Executors.newSingleThreadExecutor()) {
            for (String op : operations) {
                var writer = op.startsWith("alter") || op.startsWith("truncate") || op.startsWith("lock") ? other : app;
                int pid = scalar(writer, "select pg_backend_pid()");
                writer.setAutoCommit(false);
                try (var st = writer.createStatement()) {
                    st.execute("set local lock_timeout='12s'");
                    var pending = new CompletableFuture<Integer>();
                    assertEquals("USED", lab.run(plan, false, true, true, () -> {
                        workers.submit(() -> {
                            try {
                                pending.complete(st.executeUpdate(op));
                            } catch (SQLException ex) {
                                pending.completeExceptionally(ex);
                            }
                        });
                        blocked(lab.pid, pid);
                        assertFalse(pending.isDone());
                    }, () -> {
                        blocked(lab.pid, pid);
                        assertFalse(pending.isDone());
                    }));
                    int count = pending.get(15, TimeUnit.SECONDS);
                    if (writer == app) assertEquals(1, count, op);
                    if (op.startsWith("delete")) assertEquals(0, scalar(writer,
                            "select count(*) from game_players where game_id=" + id));
                } finally {
                    writer.rollback();
                }
                assertEquals(0, used());
                assertEquals(plan.baseline(), lab.snapshot(game));
            }
            SQLException denied = assertThrows(SQLException.class,
                    () -> app.createStatement().execute("truncate lab.ready"));
            assertEquals("42501", denied.getSQLState());
            app.rollback();
            app.createStatement().execute("set local lock_timeout='400ms'");
            assertEquals("USED", lab.run(plan, false, true, true, () -> {
                var timeout = assertThrows(SQLException.class, () -> app.createStatement().execute(update()));
                assertEquals("55P03", timeout.getSQLState());
            }, NONE));
            app.rollback();
        }
    }

    @RepeatedTest(2)
    void writerFirstAndPutAfterCommit() throws Exception {
        try (var writer = connect("labapp"); var workers = Executors.newSingleThreadExecutor()) {
            int pid = scalar(writer, "select pg_backend_pid()");
            writer.setAutoCommit(false);
            assertEquals(1, writer.createStatement().executeUpdate(update()));
            var read = workers.submit(() -> lab.run(plan, false, true, false, NONE, NONE));
            try {
                blocked(pid, lab.pid);
            } finally {
                writer.commit();
            }
            assertEquals("STOP", read.get(15, TimeUnit.SECONDS));
            assertEquals(0, used());
            var fresh = new WindowLab.Plan(game, lab.snapshot(game));
            jdbc.update("update lab.plan set body=? where game_id=?", fresh.baseline(), game);
            Player peer = player(true);
            var done = new CompletableFuture<Boolean>();
            assertEquals("USED", lab.run(fresh, false, true, false, () -> {
                workers.submit(() -> {
                    try {
                        submit(peer, game, "BLUE");
                        done.complete(true);
                    } catch (Exception | AssertionError failure) {
                        done.completeExceptionally(failure);
                    }
                });
                blocked(lab.pid, 0);
            }, () -> assertFalse(done.isDone())));
            assertTrue(done.get(20, TimeUnit.SECONDS));
            assertEquals(1, used());
            assertEquals(2, jdbc.queryForObject("select revision from game_history_revisions where game_id=?", Integer.class, game));
            assertEquals("STALE", lab.run(fresh, false, true, false, NONE, NONE));
        }
    }

    @Test
    void readinessChangedDuringWait() throws Exception {
        try (var writer = connect("labapp"); var workers = Executors.newSingleThreadExecutor()) {
            int pid = scalar(writer, "select pg_backend_pid()");
            writer.setAutoCommit(false);
            assertEquals(1, writer.createStatement().executeUpdate(
                    "update lab.ready set version=2 where game_id='" + game + "'"));
            var read = workers.submit(() -> lab.run(plan, false, true, false, NONE, NONE));
            try {
                blocked(pid, lab.pid);
            } finally {
                writer.commit();
            }
            assertEquals("STALE", read.get(15, TimeUnit.SECONDS));
            assertEquals(0, used());
        }
    }

    @Test
    void ordinaryWithoutGamePreservesOriginals() {
        assertEquals(1, jdbc.update("delete from games where game_id=?", game));
        var before = lab.snapshot(game);
        assertEquals("STOP", lab.run(plan, false, true, false, NONE, NONE));
        assertEquals(before, lab.snapshot(game));
        assertEquals(0, used());
    }

    private void stop() {
        assertThrows(AssertionError.class, () -> lab.run(plan, true, true, false, NONE, NONE));
    }

    @Test
    @Order(Integer.MAX_VALUE)
    void admissionAndRecovery() throws Exception {
        try (var admin = DriverManager.getConnection(PG.getJdbcUrl().replace("/windowlab", "/postgres"),
                     "labowner", PASSWORD); var control = admin.createStatement();
             var existing = connect("labapp"); var st = existing.createStatement();
             var waiting = connect("labapp"); var workers = Executors.newSingleThreadExecutor()) {
            assertEquals(1, scalar(existing, "select pg_has_role(current_user,'appgroup','USAGE')::int"));
            assertEquals(0, scalar(existing, "select rolsuper::int from pg_roles where rolname=current_user"));
            assertEquals(1, scalar(existing, "select has_database_privilege(current_database(),'connect')::int"));
            assertEquals(1, scalar(existing, "select has_table_privilege('games','update')::int"));
            assertEquals(0, scalar(existing, "select has_table_privilege('games','truncate')::int"));
            assertEquals(10, scalar(owner, "select max(version::int) from flyway_schema_history where success"));
            for (String name : WindowLab.TABLES.split(",")) {
                assertEquals(1, scalar(existing, """
                        select (pg_get_userbyid(relowner)='labowner'
                          and has_table_privilege(oid,'SELECT') and has_table_privilege(oid,'INSERT')
                          and has_table_privilege(oid,'UPDATE') and has_table_privilege(oid,'DELETE')
                          and not has_table_privilege(oid,'TRUNCATE')
                          and not exists(select from aclexplode(coalesce(relacl,acldefault('r',relowner)))
                                         where grantee=0))::int from pg_class where oid='%s'::regclass
                        """.formatted(name)), name);
            }
            assertEquals(0, scalar(existing, """
                    select count(*) from pg_proc where pronamespace='public'::regnamespace and
                      (not has_function_privilege(oid,'EXECUTE') or pg_get_userbyid(proowner)<>'labowner')
                    """));
            assertEquals(1, scalar(existing, """
                    select count(*) from pg_database d, lateral aclexplode(coalesce(datacl,acldefault('d',datdba))) a
                    where datname=current_database() and a.grantee=0 and privilege_type='CONNECT'
                    """));
            stop();
            existing.setAutoCommit(false);
            st.executeUpdate(update());
            int pid = scalar(existing, "select pg_backend_pid()");
            int waiter = scalar(waiting, "select pg_backend_pid()");
            waiting.setAutoCommit(false);
            waiting.createStatement().execute("set local lock_timeout='30s'");
            var pending = workers.submit(() -> waiting.createStatement().executeUpdate(update()));
            await(() -> jdbc.queryForObject("select ?=any(pg_blocking_pids(?))", Boolean.class, pid, waiter));
            assertEquals(1, scalar(owner, "select count(*) from pg_stat_activity where state='idle in transaction' and pid=" + pid));
            assertTrue(pool.getHikariPoolMXBean().getIdleConnections() > 0);
            control.execute("alter database windowlab allow_connections false");
            try {
                for (String role : List.of("labapp","labowner")) {
                    assertEquals("55000", assertThrows(SQLException.class, () -> connect(role)).getSQLState());
                }
                stop();
                existing.rollback();
                assertEquals(1, pending.get(10, TimeUnit.SECONDS));
                waiting.rollback();
                waiting.close();
                st.executeUpdate(update());
                st.execute("prepare transaction 'window_probe'");
                existing.close();
                pool.getHikariPoolMXBean().softEvictConnections();
                await(() -> {
                    try {
                        return scalar(admin, "select count(*) from pg_stat_activity where datname='windowlab' and backend_type='client backend'") == 1;
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                });
                assertEquals(1, scalar(owner, "select count(*) from pg_prepared_xacts where database=current_database()"));
                stop();
                assertEquals(1, scalar(owner, "select count(*) from pg_database where datname=current_database() and not datallowconn"));
                owner.createStatement().execute("rollback prepared 'window_probe'");
                assertEquals(0, scalar(owner, "select count(*) from lab.used where game_id='" + game + "'"));
                assertEquals("USED", lab.run(plan, true, true, true, NONE, NONE));
                assertEquals(0, scalar(owner, "select count(*) from lab.used where game_id='" + game + "'"));
                assertThrows(AssertionError.class, () -> lab.run(plan, true, true, false, NONE, () -> {
                    try {
                        control.execute("alter database windowlab allow_connections true");
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                }));
                control.execute("alter database windowlab allow_connections false");
                assertEquals(0, scalar(owner, "select count(*) from lab.used where game_id='" + game + "'"));
                // Force loss after the marker INSERT, before the outer commit.
                assertThrows(org.springframework.transaction.TransactionException.class, () ->
                        lab.run(plan, true, true, false, NONE, () -> {
                            try {
                                assertEquals(1, scalar(admin, "select pg_terminate_backend(" + lab.pid + ",5000)::int"));
                            } catch (SQLException e) {
                                throw new IllegalStateException(e);
                            }
                        }));
                // Only the trusted owner may reconnect during recovery.
                control.execute("alter role labapp nologin");
                control.execute("alter database windowlab allow_connections true");
                owner.close();
                owner = connect("labowner");
                lab = new WindowLab(owner);
                assertThrows(SQLException.class, () -> connect("labapp"));
                control.execute("alter database windowlab allow_connections false");
                assertEquals(0, scalar(owner, "select count(*) from lab.used where game_id='" + game + "'"));
                // Model a lost response: discard the committed result, retry under the closed gate.
                lab.run(plan, true, true, false, NONE, NONE);
                assertEquals("REPLAY", lab.run(plan, true, true, false, NONE, NONE));
                assertEquals(1, scalar(owner, "select count(*) from lab.used where game_id='" + game + "' and pid=" + lab.pid));
                control.execute("alter role labapp login");
                control.execute("alter database windowlab allow_connections true");
            } finally {
                // In an unresolved state the disposable container stays closed until destruction.
                if (!existing.isClosed()) existing.rollback();
            }
            assertEquals(1, used());
            submit(player(true), game, "BLUE");
        }
    }

    @Test
    void missingEvidenceStopsOnlyOneGame() throws Exception {
        var privatePlayer = player(true);
        jdbc.update("""
                insert into account_blocks(block_id,account_id,blocked_at,unblocked_at,blocked_by,reason,
                    unblocked_by,unblock_reason,origin)
                select gen_random_uuid(),account_id,'2026-08-03 12:01Z','2026-08-03 12:03Z',
                    'test','test','test','test','ADMIN' from player_identities where player_id=?
                """, privatePlayer.id);
        UUID id = UUID.randomUUID();
        submit(privatePlayer, id, "RED");
        var incomplete = lab.prepare(id);
        assertEquals(1, jdbc.queryForObject("select count(*) from unscored_game_submissions where game_id=?", Integer.class, id));
        assertEquals("STOP", lab.run(incomplete, false, true, false, NONE, NONE));
        assertEquals(incomplete.baseline(), lab.snapshot(id));
        assertEquals(0, jdbc.queryForObject("select count(*) from lab.used where game_id=?", Integer.class, id));
        assertEquals("USED", lab.run(plan, false, true, false, NONE, NONE));
    }

    private String marker() {
        return jdbc.queryForObject("select to_jsonb(m)::text from lab.used m where game_id=? and version=1",
                String.class, game);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"ZERO", "PLAUSIBLE", "MISMATCH", "DRIFT", "LOST", "ROLLBACK",
            "OTHER_PID", "NO_WITNESS", "NEW_BASELINE"})
    void replayEvidence(String scenario) {
        if (scenario.equals("ROLLBACK")) {
            assertEquals("USED", lab.run(plan, false, true, true, NONE, NONE));
            assertEquals(0, used());
            assertEquals("USED", lab.run(plan, false, true, false, NONE, NONE));
        } else if (scenario.equals("ZERO") || scenario.equals("PLAUSIBLE")) {
            String values = scenario.equals("ZERO") ? "0,0" : "pg_backend_pid(),txid_current()";
            assertEquals(1, jdbc.update("insert into lab.used values (?,1," + values + ")", game));
        } else {
            lab.run(plan, false, true, false, NONE, NONE); // discard the response
            if (scenario.equals("MISMATCH"))
                assertEquals(1, jdbc.update("update lab.used set xid=xid+1 where game_id=?", game));
            if (scenario.equals("OTHER_PID"))
                assertEquals(1, jdbc.update("update lab.used set pid=pg_backend_pid() where game_id=?", game));
            if (scenario.equals("NO_WITNESS")) lab = new WindowLab(owner);
            if (scenario.equals("DRIFT") || scenario.equals("NEW_BASELINE")) {
                assertEquals(1, jdbc.update(update()));
                if (scenario.equals("NEW_BASELINE")) {
                    plan = new WindowLab.Plan(game, lab.snapshot(game));
                    assertEquals(1, jdbc.update("update lab.plan set body=? where game_id=?", plan.baseline(), game));
                }
            }
        }
        String original = marker();
        String history = lab.snapshot(game);
        String expected = scenario.equals("LOST") || scenario.equals("ROLLBACK") ? "REPLAY" : "STOP";
        String actual = lab.run(plan, false, true, false, NONE, NONE);
        System.out.println("REPLAY case=" + scenario + " result=" + actual);
        assertEquals(original, marker());
        assertEquals(history, lab.snapshot(game));
        assertEquals(1, jdbc.queryForObject("select revision from game_history_revisions where game_id=?", Integer.class, game));
        assertEquals(expected, actual);
    }

    @Test
    void missingPreviouslyCommittedMarker() {
        assertEquals("USED", lab.run(plan, false, true, false, NONE, NONE));
        assertEquals(1, jdbc.update("delete from lab.used where game_id=?", game));
        assertEquals("STOP", lab.run(plan, false, true, false, NONE, NONE));
        assertEquals(0, used());
        assertEquals(plan.baseline(), lab.snapshot(game));
    }

    @RepeatedTest(2)
    void serviceLockTimeout() throws Exception {
        try (var blocker = connect("labapp"); var probe = connect("labapp");
             var workers = Executors.newSingleThreadExecutor(); var st = blocker.createStatement()) {
            int holder = scalar(blocker, "select pg_backend_pid()");
            blocker.setAutoCommit(false);
            st.execute("lock table lab.ready in row exclusive mode");
            var service = workers.submit(() -> lab.run(plan, false, true, false, NONE, NONE));
            try {
                await(() -> jdbc.queryForObject("""
                        select exists(select from pg_locks where pid=? and not granted and locktype='relation'
                          and relation='lab.ready'::regclass and mode='ExclusiveLock' and ?=any(pg_blocking_pids(pid)))
                        and (select count(*) from pg_locks where pid=? and granted and mode='ExclusiveLock'
                          and relation in ('accounts'::regclass,'games'::regclass,'lab.plan'::regclass))=3
                        """, Boolean.class, lab.pid, holder, lab.pid));
                String xid = jdbc.queryForObject("""
                        select transactionid::text from pg_locks where pid=? and granted
                          and locktype='transactionid' and mode='ExclusiveLock'
                        """, String.class, lab.pid);
                var failure = assertThrows(ExecutionException.class, () -> service.get(20, TimeUnit.SECONDS));
                Throwable cause = failure.getCause();
                while (cause.getCause() != null) cause = cause.getCause();
                var sql = assertInstanceOf(SQLException.class, cause);
                assertEquals("55P03", sql.getSQLState());
                assertTrue(sql.getMessage().contains("lock timeout"));
                assertEquals("aborted", jdbc.queryForObject("select pg_xact_status(?::xid8)", String.class, xid));
                assertEquals(0, jdbc.queryForObject("select count(*) from pg_locks where pid=? and granted", Integer.class, lab.pid));
                assertEquals(0, used());
                assertEquals(plan.baseline(), lab.snapshot(game));
                assertEquals(1, jdbc.queryForObject("select revision from game_history_revisions where game_id=?", Integer.class, game));
                probe.setAutoCommit(false);
                probe.createStatement().execute("lock table accounts,games,lab.plan in row exclusive mode nowait");
                probe.rollback();
                System.out.printf("SERVICE pid=%d blocker=%d lab.ready xid=%s aborted 55P03 released%n", lab.pid, holder, xid);
            } finally {
                blocker.rollback();
            }
            assertEquals("USED", lab.run(plan, false, true, false, NONE, NONE));
            assertEquals(1, used());
        }
    }

    private record Player(String subject, UUID id, UUID installation) {}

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
