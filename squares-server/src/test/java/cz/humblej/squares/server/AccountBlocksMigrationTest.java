package cz.humblej.squares.server;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class AccountBlocksMigrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4-alpine");
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static JdbcTemplate admin;
    private static final String START = "2022-01-03 15:00:00+00";
    private static final String END = "2022-01-03 18:00:00+00";

    @BeforeAll
    static void roles() {
        admin = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        admin.execute("CREATE ROLE squares LOGIN PASSWORD '" + PASSWORD + "'");
        admin.execute("CREATE ROLE identity_app");
        admin.execute("CREATE DATABASE identity_db OWNER identity_app");
        admin.execute("REVOKE ALL ON DATABASE identity_db FROM PUBLIC");
    }

    private JdbcTemplate database(String name) {
        admin.execute("CREATE DATABASE " + name + " OWNER squares");
        admin.execute("REVOKE ALL ON DATABASE " + name + " FROM PUBLIC");
        var db = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + name), "squares", PASSWORD));
        assertEquals(true, db.queryForObject("""
                SELECT current_user = 'squares' AND NOT rolsuper AND NOT rolcreatedb AND NOT rolcreaterole
                  AND datdba = r.oid AND NOT has_database_privilege('identity_db','CONNECT')
                  AND NOT has_database_privilege('identity_app',current_database(),'CONNECT')
                FROM pg_roles r, pg_database WHERE rolname=current_user AND datname=current_database()
                """, Boolean.class));
        return db;
    }

    private Flyway flyway(JdbcTemplate db, String target) {
        return Flyway.configure().dataSource(db.getDataSource()).locations("classpath:db/migration")
                .target(target).load();
    }

    private void verifyV4(JdbcTemplate db) {
        Flyway flyway = flyway(db, "4");
        flyway.validate();
        assertEquals(0, flyway.migrate().migrationsExecuted);
        assertEquals(List.of("1:978026197", "2:-475367721", "3:-2099425115", "4:1251638628"),
                db.queryForList("""
                        SELECT version || ':' || checksum FROM flyway_schema_history
                        WHERE success ORDER BY installed_rank
                        """, String.class));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM account_block_history_start", Integer.class));
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM pg_constraint WHERE conrelid='account_blocks'::regclass
                AND contype='x' AND conname='account_blocks_no_overlap' AND convalidated
                """, Integer.class));
    }

    private UUID account(JdbcTemplate db, String status) {
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO accounts VALUES (?, ?, '2020-01-01', '2020-01-02')", id, status);
        return id;
    }

    private void block(JdbcTemplate db, UUID id, String start, String plan, String end) {
        db.update("""
                INSERT INTO account_blocks (block_id,account_id,blocked_at,scheduled_end_at,unblocked_at,
                    reason,blocked_by,unblocked_by,unblock_reason,origin)
                VALUES (gen_random_uuid(),?,?::timestamptz,?::timestamptz,?::timestamptz,
                        'test','operator',?,?,'ADMIN')
                """, id, start, plan, end, end == null ? null : "operator", end == null ? null : "closed");
    }

    private void rejects(String state, Runnable action) {
        var failure = assertThrows(DataAccessException.class, action::run);
        assertEquals(state, assertInstanceOf(SQLException.class, failure.getMostSpecificCause()).getSQLState());
    }

    @Test
    void freshOwnerAndExistingExtension() {
        for (boolean existing : List.of(false, true)) {
            var db = database(existing ? "existing" : "fresh");
            if (existing) {
                db.execute("CREATE EXTENSION btree_gist");
            }
            assertEquals(4, flyway(db, "4").migrate().migrationsExecuted);
            verifyV4(db);
            assertEquals("squares", db.queryForObject("""
                    SELECT pg_get_userbyid(extowner) FROM pg_extension WHERE extname='btree_gist'
                    """, String.class));
            assertEquals(0, db.queryForObject("SELECT count(*) FROM account_blocks", Integer.class));
        }
    }

    @Test
    void failedMigrationRollsBackExtensionAndTables() {
        var db = database("failed_upgrade");
        flyway(db, "3").migrate();
        account(db, "BLOCKED");
        db.execute("CREATE TABLE account_block_history_start (obstruction int)");
        FlywayException error = assertThrows(FlywayException.class, () -> flyway(db, "4").migrate());
        Throwable cause = error;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        assertEquals("42P07", assertInstanceOf(SQLException.class, cause).getSQLState());
        assertTrue(db.queryForObject("""
                SELECT to_regclass('account_blocks') IS NULL
                    AND NOT EXISTS (SELECT FROM pg_extension WHERE extname='btree_gist')
                    AND (SELECT count(*) FROM flyway_schema_history) = 3
                    AND (SELECT status FROM accounts) = 'BLOCKED'
                """, Boolean.class));
    }

    @Test
    void finiteHalfOpenPeriodsAndActualClosure() {
        var db = database("periods");
        flyway(db, "4").migrate();
        UUID id = account(db, "ACTIVE");
        block(db, id, START, END, null);
        rejects("23505", () -> block(db, id, END, null, null));
        db.update("""
                UPDATE account_blocks SET unblocked_at='2022-01-03 18:07+00',
                unblocked_by='system:expiry',unblock_reason='expired' WHERE account_id=?
                """, id);
        for (String zone : List.of("UTC", "Europe/Prague", "America/New_York")) {
            db.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) c -> {
                try (var s = c.createStatement()) {
                    s.execute("SET TIME ZONE '" + zone + "'");
                    try (var rows = s.executeQuery("""
                            SELECT effective_period @> timestamptz '2022-01-03 16:00+01'
                               AND effective_period @> timestamptz '2022-01-03 17:59:59.9999994Z'
                               AND NOT effective_period @> timestamptz '2022-01-03 17:59:59.9999999Z'
                               AND NOT effective_period @> timestamptz '2022-01-03 18:00Z'
                               AND unblocked_at = timestamptz '2022-01-03 18:07Z' FROM account_blocks
                            """)) {
                        assertTrue(rows.next() && rows.getBoolean(1));
                    }
                }
                return null;
            });
        }
        block(db, id, END, null, "2022-01-03 19:00Z");
        block(db, id, "2022-01-04 15:00Z", "2022-01-04 18:00Z", "2022-01-04 17:40Z");
        assertTrue(db.queryForObject("""
                SELECT upper(effective_period) = timestamptz '2022-01-04 17:40Z'
                FROM account_blocks ORDER BY blocked_at DESC LIMIT 1
                """, Boolean.class));
        rejects("23P01", () -> block(db, id, START, null, END));
        block(db, account(db, "ACTIVE"), START, null, END);
        block(db, id, "2022-01-04 17:40Z", null, null);
        assertEquals(1, db.queryForObject("SELECT count(*) FROM account_blocks WHERE upper_inf(effective_period)",
                Integer.class));
    }

    @Test
    void invalidTimesAuditAndReferences() {
        var db = database("invalid");
        flyway(db, "4").migrate();
        UUID id = account(db, "ACTIVE");
        rejects("23503", () -> block(db, UUID.randomUUID(), START, null, null));
        rejects("22000", () -> block(db, id, END, START, null));
        rejects("22000", () -> block(db, id, END, null, START));
        rejects("23514", () -> block(db, id, START, START, null));
        rejects("23514", () -> block(db, id, START, null, START));
        rejects("23514", () -> block(db, id, "-infinity", null, END));
        rejects("23514", () -> block(db, id, START, "infinity", null));
        rejects("23514", () -> block(db, id, START, null, "infinity"));
        block(db, id, START, null, null);
        rejects("23503", () -> db.update("DELETE FROM accounts WHERE account_id=?", id));
        rejects("23502", () -> db.update("UPDATE account_blocks SET reason=NULL"));
        rejects("23502", () -> db.update("UPDATE account_blocks SET blocked_by=NULL"));
        rejects("22001", () -> db.update("UPDATE account_blocks SET reason=repeat('a',501)"));
        for (String invalid : List.of("reason=''", "reason='   '", "blocked_by=chr(9)", "origin='OTHER'",
                "unblocked_by='admin'", "unblock_reason='closed'", "unblocked_at='2022-01-04'")) {
            rejects("23514", () -> db.update("UPDATE account_blocks SET " + invalid));
        }
        db.update("UPDATE account_blocks SET unblocked_at='2022-01-04',unblocked_by='admin',unblock_reason='end'");
        for (String invalid : List.of("unblocked_by=NULL", "unblocked_by=' '", "unblock_reason=NULL", "unblock_reason=''")) {
            rejects("23514", () -> db.update("UPDATE account_blocks SET " + invalid));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void competingIntervalsResolveAfterTransactionEnds(boolean commit) throws Exception {
        var db = database(commit ? "committed" : "rolled_back");
        flyway(db, "4").migrate();
        UUID id = account(db, "ACTIVE");
        var worker = Executors.newSingleThreadExecutor();
        try (Connection first = db.getDataSource().getConnection()) {
            first.setAutoCommit(false);
            try (var insert = first.prepareStatement("""
                    INSERT INTO account_blocks (block_id,account_id,blocked_at,unblocked_at,
                        reason,blocked_by,unblocked_by,unblock_reason,origin)
                    VALUES (gen_random_uuid(),?,?::timestamptz,?::timestamptz,'test','a','b','end','ADMIN')
                    RETURNING pg_backend_pid()
                    """)) {
                insert.setObject(1, id);
                insert.setString(2, START);
                insert.setString(3, END);
                int blocker;
                try (var result = insert.executeQuery()) {
                    assertTrue(result.next());
                    blocker = result.getInt(1);
                }
                var writer = worker.submit(() -> {
                    try (Connection second = db.getDataSource().getConnection();
                         var statement = second.prepareStatement("""
                                 INSERT INTO account_blocks (block_id,account_id,blocked_at,unblocked_at,
                                     reason,blocked_by,unblocked_by,unblock_reason,origin)
                                 VALUES (gen_random_uuid(),?,'2022-01-03 17:00Z','2022-01-03 20:00Z',
                                         'second','a','b','end','ADMIN')
                                 """)) {
                        statement.setQueryTimeout(20);
                        statement.setObject(1, id);
                        statement.executeUpdate();
                        return "inserted";
                    } catch (SQLException failure) {
                        return failure.getSQLState();
                    }
                });
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!admin.queryForObject("""
                        SELECT EXISTS (SELECT FROM pg_stat_activity WHERE usename='squares'
                            AND ? = ANY(pg_blocking_pids(pid)) AND query LIKE 'INSERT INTO account_blocks%')
                        """, Boolean.class, blocker)) {
                    assertFalse(writer.isDone() || System.nanoTime() > limit, "No blocked insert observed");
                }
                if (commit) {
                    first.commit();
                } else {
                    first.rollback();
                }
                assertEquals(commit ? "23P01" : "inserted", writer.get(10, TimeUnit.SECONDS));
                assertEquals(List.of(commit ? "test" : "second"),
                        db.queryForList("SELECT reason FROM account_blocks", String.class));
            } finally {
                first.rollback();
            }
        } finally {
            worker.shutdownNow();
        }
    }

    private List<String> snapshot(JdbcTemplate db) {
        return db.queryForList("""
                SELECT row_to_json(a)::text FROM accounts a
                UNION ALL SELECT row_to_json(i)::text FROM account_identities i
                UNION ALL SELECT row_to_json(p)::text FROM player_identities p
                UNION ALL SELECT row_to_json(p)::text FROM players p
                UNION ALL SELECT row_to_json(i)::text FROM installations i
                UNION ALL SELECT row_to_json(g)::text FROM games g
                UNION ALL SELECT row_to_json(p)::text FROM game_players p
                UNION ALL SELECT row_to_json(s)::text FROM game_submissions s
                UNION ALL SELECT row_to_json(l)::text FROM casual_leaderboard l
                UNION ALL SELECT row_to_json(f)::text FROM flyway_schema_history f WHERE version IN ('1','2','3')
                ORDER BY 1
                """, String.class);
    }

    private UUID seed(JdbcTemplate db) {
        UUID owner = account(db, "BLOCKED");
        UUID player = UUID.randomUUID();
        UUID device = UUID.randomUUID();
        UUID game = UUID.randomUUID();
        for (UUID id : List.of(owner, account(db, "BLOCKED"), account(db, "DELETED"), account(db, "ACTIVE"))) {
            db.update("INSERT INTO account_identities VALUES ('https://issuer.invalid',?,?,now())", id.toString(), id);
        }
        db.update("INSERT INTO player_identities VALUES (?,?,now(),now())", player, owner);
        db.update("INSERT INTO players VALUES (?,'test','test','Player',1,now(),now())", player);
        db.update("INSERT INTO installations VALUES (?,?,'WINDOWS','4.7.0','4.7.0','cs',now(),now(),null)", owner, device);
        db.update("""
                INSERT INTO games VALUES (?,'{}',sha256('game'),'UNVERIFIED',false,
                    '2021-01-01','2021-01-02',now(),now())
                """, game);
        db.update("INSERT INTO game_players VALUES (?,'RED',?,'PROFILE','Player',8,20,'WIN')", game, player);
        db.update("INSERT INTO game_players VALUES (?,'BLUE',null,'PROFILE','Peer',4,20,'LOSS')", game);
        db.update("""
                INSERT INTO game_submissions VALUES (gen_random_uuid(),?,?,?,?,
                    '{"mode":"NETWORK"}',sha256('test'),'PENDING_PEER',now(),now())
                """, game, owner, player, device);
        assertEquals(8, db.queryForObject("SELECT total_score FROM casual_leaderboard", Integer.class));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM game_submissions WHERE status='PENDING_PEER'",
                Integer.class));
        return owner;
    }

    private void run(String... command) throws Exception {
        var result = POSTGRES.execInContainer(command);
        assertEquals(0, result.getExitCode(), result.getStderr());
    }

    private void pair(String version) throws Exception {
        pair(version, "squares", "identity_db");
    }

    private void pair(String version, String squares, String identity) throws Exception {
        run("sh", "-ec", """
                cd /tmp
                for db in squares identity_db; do
                    source="$3"
                    if [ "$db" = identity_db ]; then source="$4"; fi
                    pg_dump -U "$2" -Fc --no-acl "$source" > "$db.dump"
                    pg_restore --list "$db.dump" >/dev/null
                done
                sha256sum squares.dump identity_db.dump > SHA256SUMS
                tar -cf "$1.tar" squares.dump identity_db.dump SHA256SUMS
                mkdir "$1"
                cd "$1"
                tar -xf "../$1.tar"
                sha256sum -c SHA256SUMS
                """, "pair", version, POSTGRES.getUsername(), squares, identity);
    }

    private void restore(String version, String source, String target, String role) throws Exception {
        run("pg_restore", "-U", POSTGRES.getUsername(), "-d", target, "--no-owner", "--role=" + role,
                "--exit-on-error", "--single-transaction", "/tmp/" + version + "/" + source + ".dump");
    }

    private void upgrade(JdbcTemplate db, List<String> before) {
        Instant earliest = db.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class).toInstant();
        assertEquals(1, flyway(db, "4").migrate().migrationsExecuted);
        verifyV4(db);
        assertEquals(before, snapshot(db));
        assertEquals(2, db.queryForObject("SELECT count(*) FROM account_blocks", Integer.class));
        assertEquals(2, db.queryForObject("""
                SELECT count(*) FROM account_blocks b JOIN accounts a USING (account_id)
                CROSS JOIN account_block_history_start h WHERE a.status='BLOCKED' AND b.origin='LEGACY'
                AND b.blocked_at=h.started_at AND b.blocked_at BETWEEN ? AND clock_timestamp()
                AND upper_inf(b.effective_period) AND b.blocked_by='migration:V4'
                AND b.reason LIKE '%unknown%' AND NOT EXISTS
                    (SELECT FROM games g WHERE b.effective_period @> g.finished_at)
                """, Integer.class, java.sql.Timestamp.from(earliest)));
    }

    @Test
    void upgradeAndRestoreBothVersions() throws Exception {
        var db = database("squares");
        assertEquals(3, flyway(db, "3").migrate().migrationsExecuted);
        UUID owner = seed(db);
        var before = snapshot(db);
        run("psql", "-U", POSTGRES.getUsername(), "-d", "identity_db", "-v", "ON_ERROR_STOP=1", "-c",
                "SET ROLE identity_app; CREATE TABLE realm(name text, enabled boolean); INSERT INTO realm VALUES ('squares',true)");
        pair("v3");
        var previous = database("previous");
        restore("v3", "squares", "previous", "squares");
        assertEquals(before, snapshot(previous));
        assertTrue(previous.queryForObject("SELECT to_regclass('account_blocks') IS NULL", Boolean.class));
        upgrade(previous, before);
        upgrade(db, before);
        block(db, owner, START, END, "2022-01-03 18:07Z");
        var boundary = db.queryForObject("SELECT started_at FROM account_block_history_start", java.sql.Timestamp.class);
        var blocks = db.queryForList("SELECT row_to_json(b)::text FROM account_blocks b ORDER BY block_id", String.class);
        pair("v4");
        var restored = database("restored");
        restore("v4", "squares", "restored", "squares");
        admin.execute("CREATE DATABASE other_identity OWNER identity_app");
        admin.execute("REVOKE ALL ON DATABASE other_identity FROM PUBLIC");
        restore("v4", "identity_db", "other_identity", "identity_app");
        run("psql", "-U", POSTGRES.getUsername(), "-d", "other_identity", "-v", "ON_ERROR_STOP=1", "-c",
                "SET ROLE identity_app; SELECT 1 / count(*) FROM realm WHERE name='squares' AND enabled");
        assertEquals(before, snapshot(restored));
        assertEquals(boundary, restored.queryForObject("SELECT started_at FROM account_block_history_start",
                java.sql.Timestamp.class));
        assertEquals(blocks, restored.queryForList(
                "SELECT row_to_json(b)::text FROM account_blocks b ORDER BY block_id", String.class));
        assertTrue(restored.queryForObject("""
                SELECT pg_get_userbyid(extowner)='squares' AND obj_description(oid, 'pg_extension') IS NOT NULL
                  AND (SELECT relowner=extowner FROM pg_class WHERE oid='account_blocks'::regclass)
                  AND (SELECT count(*) FROM account_blocks WHERE origin='LEGACY')=2
                  AND NOT has_database_privilege('other_identity','CONNECT')
                  AND to_regclass('realm') IS NULL
                FROM pg_extension WHERE extname='btree_gist'
                """, Boolean.class));
        verifyV4(restored);
        assertTrue(restored.queryForObject("""
                SELECT effective_period @> ?::timestamptz AND NOT effective_period @> ?::timestamptz
                FROM account_blocks WHERE origin='ADMIN'
                """, Boolean.class, START, END));
        block(restored, owner, END, null, "2022-01-03 19:00Z");
        rejects("23P01", () -> block(restored, owner, START, null, END));

        assertEquals(1, flyway(db, "5").migrate().migrationsExecuted);
        verifyV5(db);
        assertEquals(before, snapshot(db));
        assertEquals(blocks, db.queryForList("SELECT row_to_json(b)::text FROM account_blocks b ORDER BY block_id",
                String.class));
        pair("v5");
        var latest = database("restored_v5");
        latest.execute("ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC");
        restore("v5", "squares", "restored_v5", "squares");
        verifyV5(latest);
        assertEquals(before, snapshot(latest));
        assertEquals(blocks, latest.queryForList(
                "SELECT row_to_json(b)::text FROM account_blocks b ORDER BY block_id", String.class));
        UUID id = account(latest, "ACTIVE");
        UUID blockId = UUID.randomUUID();
        assertEquals("CREATED", latest.queryForObject("SELECT block_account(?,?,'test','probe')",
                String.class, id, blockId));
        assertEquals("BLOCKED", latest.queryForObject("SELECT expire_account(?)", String.class, id));
        assertEquals("UNBLOCKED", latest.queryForObject("SELECT unblock_account(?,?,'test','probe')",
                String.class, id, blockId));
    }

    @Test
    void blockedRevokeUpgrade() {
        var db = database("blocked_upgrade");
        flyway(db, "7").migrate();
        Owner a = owner(db, null);
        UUID block = UUID.randomUUID();
        UUID request = UUID.randomUUID();
        assertEquals("CREATED", db.queryForObject("SELECT block_account(?,?,'test','test')",
                String.class, a.account, block));
        assertEquals("BLOCKED", transition(db, a, "REVOKE", 0, request));
        state(db, a, 0);
        verifyUpgrade(db);
        var before = protectedRows(db);
        assertEquals("APPLIED", transition(db, a, "REVOKE", 0, request));
        assertEquals("UNCHANGED", transition(db, a, "REVOKE", 1, UUID.randomUUID()));
        assertEquals("STALE", transition(db, a, "REVOKE", 0, UUID.randomUUID()));
        assertEquals("BLOCKED", transition(db, a, "ALLOW", 1, UUID.randomUUID()));
        assertEquals("CONFLICT", transition(db, a, "ALLOW", 1, request));
        assertEquals(before, protectedRows(db));
        state(db, a, 1);
        assertEquals("UNBLOCKED", db.queryForObject("SELECT unblock_account(?,?,'test','test')",
                String.class, a.account, block));
        assertEquals("DUPLICATE", transition(db, a, "REVOKE", 0, request));
        UUID allow = UUID.randomUUID();
        assertEquals("APPLIED", transition(db, a, "ALLOW", 1, allow));
        assertEquals("CREATED", db.queryForObject("SELECT block_account(?,?,'test','test')",
                String.class, a.account, UUID.randomUUID()));
        var rows = installationSnapshot(db);
        var replay = db.queryForMap(TRANSITION, a.account, a.device, "REVOKE", 0, request, "operator", "test");
        assertEquals("DUPLICATE", replay.get("outcome"));
        assertEquals(1L, replay.get("applied_revision"));
        assertEquals(2L, replay.get("current_revision"));
        assertNull(replay.get("current_revoked_at"));
        assertEquals("DUPLICATE", transition(db, a, "ALLOW", 1, allow));
        assertEquals("STALE", transition(db, a, "REVOKE", 0, UUID.randomUUID()));
        assertEquals(rows, installationSnapshot(db));
        state(db, a, 2);
    }

    private List<String> protectedRows(JdbcTemplate db) {
        return db.queryForList("""
                SELECT to_jsonb(a)::text FROM accounts a
                UNION ALL SELECT to_jsonb(b)::text FROM account_blocks b
                UNION ALL SELECT (to_jsonb(i)-'revoked_at')::text FROM installations i ORDER BY 1
                """, String.class);
    }

    private List<Object> installationSnapshot(JdbcTemplate db) {
        return List.of(snapshot(db), protectedRows(db), db.queryForList("""
                SELECT to_jsonb(e)::text FROM installation_events e ORDER BY request_id
                """, String.class));
    }

    private void verifyUpgrade(JdbcTemplate db) {
        var before = installationSnapshot(db);
        String permissions = """
                SELECT oid,proowner,proacl::text,proconfig::text,prosecdef,pg_get_function_arguments(oid),
                    pg_get_function_result(oid) FROM pg_proc WHERE proname='installation_transition'
                """;
        var rights = db.queryForMap(permissions);
        assertEquals(1, flyway(db, "8").migrate().migrationsExecuted);
        flyway(db, "8").validate();
        assertEquals(0, flyway(db, "8").migrate().migrationsExecuted);
        assertEquals(304763215, db.queryForObject(
                "SELECT checksum FROM flyway_schema_history WHERE version='8' AND success", Integer.class));
        assertEquals(rights, db.queryForMap(permissions));
        assertEquals(before, installationSnapshot(db));
    }

    private record Owner(UUID account, UUID player, UUID device) {}

    private List<String> v8Rows(JdbcTemplate db) {
        return db.queryForList("""
                SELECT 'accounts', to_jsonb(t)::text AS contents FROM accounts t
                UNION ALL SELECT 'subjects', to_jsonb(t)::text FROM account_identities t
                UNION ALL SELECT 'identities', to_jsonb(t)::text FROM player_identities t
                UNION ALL SELECT 'profiles', to_jsonb(t)::text FROM players t
                UNION ALL SELECT 'installations', to_jsonb(t)::text FROM installations t
                UNION ALL SELECT 'events', to_jsonb(t)::text FROM installation_events t
                UNION ALL SELECT 'blocks', to_jsonb(t)::text FROM account_blocks t
                UNION ALL SELECT 'start', to_jsonb(t)::text FROM account_block_history_start t
                UNION ALL SELECT 'games', to_jsonb(t)::text FROM games t
                UNION ALL SELECT 'seats', to_jsonb(t)::text FROM game_players t
                UNION ALL SELECT 'submissions', to_jsonb(t)::text FROM game_submissions t
                UNION ALL SELECT 'receipts', to_jsonb(t)::text FROM unscored_game_submissions t
                UNION ALL SELECT 'board', to_jsonb(t)::text FROM casual_leaderboard t
                UNION ALL SELECT 'history', to_jsonb(t)::text FROM flyway_schema_history t WHERE version <> '9'
                ORDER BY 1, 2
                """).stream().map(Object::toString).toList();
    }

    private void populateV8(JdbcTemplate db) {
        Owner active = owner(db, "active");
        Owner blocked = owner(db, "blocked");
        Owner deleted = owner(db, "deleted");
        for (String status : List.of("ACTIVE", "BLOCKED", "DELETED")) {
            UUID withoutPlayer = account(db, "ACTIVE");
            for (UUID id : List.of(withoutPlayer, owner(db, null).account)) {
                if (status.equals("BLOCKED")) {
                    assertEquals("CREATED", db.queryForObject("SELECT block_account(?,?,'test','test')",
                            String.class, id, UUID.randomUUID()));
                } else if (status.equals("DELETED")) {
                    db.update("UPDATE accounts SET status='DELETED' WHERE account_id=?", id);
                }
            }
        }
        db.update("INSERT INTO account_identities SELECT 'synthetic',account_id::text,account_id,now() FROM accounts");
        db.update("INSERT INTO installations VALUES (?,?,'WINDOWS','4.7.1','4.7.1','cs',now(),now(),null)",
                blocked.account, active.device);
        ordinary(db, UUID.randomUUID(), active, deleted, "PEER_CONFIRMED");
        ordinary(db, UUID.randomUUID(), deleted, null, "UNVERIFIED");
        ordinary(db, UUID.randomUUID(), blocked, active, "CONFLICTED");
        block(db, active.account, START, END, END);
        receipt(db, UUID.randomUUID(), active);
        assertEquals("APPLIED", transition(db, active, "REVOKE", 0, UUID.randomUUID()));
        assertEquals("CREATED", db.queryForObject("SELECT block_account(?,?,'test','test')",
                String.class, blocked.account, UUID.randomUUID()));
        db.update("UPDATE accounts SET status='DELETED' WHERE account_id=?", deleted.account);
        assertEquals(List.of("active:1:8", "deleted:2:12"), db.queryForList(
                "SELECT handle||':'||games||':'||total_score FROM casual_leaderboard ORDER BY handle", String.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void v9FreshAndPopulatedUpgrade(boolean upgrade) {
        var db = database(upgrade ? "nine_upgrade" : "nine_fresh");
        assertEquals("18.4", db.queryForObject("SELECT current_setting('server_version')", String.class));
        if (upgrade) {
            assertEquals(8, flyway(db, "8").migrate().migrationsExecuted);
            flyway(db, "8").validate();
            populateV8(db);
        }
        var before = upgrade ? v8Rows(db) : List.of();
        var latest = flyway(db, "9");
        assertEquals(upgrade ? 1 : 9, latest.migrate().migrationsExecuted);
        latest.validate();
        if (upgrade) assertEquals(before, v8Rows(db));
        var after = v8Rows(db);
        var history = db.queryForList("""
                SELECT version||':'||checksum FROM flyway_schema_history
                WHERE success AND version=installed_rank::text ORDER BY installed_rank
                """, String.class);
        assertEquals(9, history.size());
        assertEquals(List.of("1:978026197", "2:-475367721", "3:-2099425115", "4:1251638628",
                "5:1430792551", "6:1064014483", "7:-171586797", "8:304763215"), history.subList(0, 8));
        assertEquals("9:" + latest.info().current().getChecksum(), history.getLast());
        assertEquals("V9__prepare_account_removal.sql", latest.info().current().getScript());
        assertEquals(0, latest.migrate().migrationsExecuted);
        latest.validate();
        assertEquals(after, v8Rows(db));
        assertEquals(9, db.queryForObject("SELECT count(*) FROM flyway_schema_history", Integer.class));
        assertEquals(0, db.queryForObject("""
                SELECT (SELECT count(*) FROM account_removals) + (SELECT count(*) FROM removal_aliases)
                     + (SELECT count(*) FROM reserved_handles)
                """, Integer.class));
        assertEquals(upgrade ? List.of("active") : List.of(),
                db.queryForList("SELECT handle FROM casual_public_standings", String.class));
        assertEquals(upgrade ? 3 : 0, db.queryForObject("""
                SELECT count(*) FROM accounts LEFT JOIN account_removals USING(account_id)
                WHERE status='DELETED' AND phase IS DISTINCT FROM 'COMPLETED'
                """, Integer.class));
        System.out.println("V9 upgrade=" + upgrade + " rows including history=" + after.size() + " " + history);
    }

    private static final String REQUEST = "INSERT INTO account_removals(request_id,account_id) VALUES (?,?)";
    private static final String ALIAS = "INSERT INTO removal_aliases(player_id,account_id,public_id,public_handle) VALUES (?,?,?,?)";
    private static final String RESERVED = "INSERT INTO reserved_handles VALUES (1,?)";
    private static final String HANDLE = "anon-0123456789abcdef012";

    private record Write(String sql, Object... args) {
        String execute(Connection connection) throws SQLException {
            try (var statement = connection.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
                statement.setQueryTimeout(20);
                return "rows=" + statement.executeUpdate();
            } catch (SQLException e) {
                return e.getSQLState();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"request", "target", "reservation", "aliasFirst", "profileFirst", "idFirst", "rollback"})
    void v9ConcurrentWrites(String scenario) throws Exception {
        var db = database("race_" + scenario.toLowerCase(java.util.Locale.ROOT));
        flyway(db, "9").migrate();
        Owner a = owner(db, "alpha");
        Owner b = owner(db, "bravo");
        UUID id = UUID.randomUUID();
        Write first;
        Write second;
        boolean rollback = scenario.equals("rollback");
        String check;
        switch (scenario) {
            case "request", "target" -> {
                first = new Write(REQUEST, id, a.account);
                second = scenario.equals("request") ? new Write(REQUEST, id, b.account)
                        : new Write(REQUEST, UUID.randomUUID(), a.account);
                check = "SELECT count(*) FROM account_removals";
            }
            case "reservation" -> {
                first = second = new Write(RESERVED, new byte[32]);
                check = "SELECT count(*) FROM reserved_handles";
            }
            default -> {
                processing(db, a.account);
                var alias = new Write(ALIAS, a.player, a.account, id, HANDLE);
                var rename = new Write("UPDATE players SET handle=?,normalized_handle=? WHERE player_id=?",
                        HANDLE, HANDLE, b.player);
                if (scenario.equals("idFirst")) {
                    first = new Write("INSERT INTO player_identities VALUES (?,?,now(),now())", id, account(db, "ACTIVE"));
                    second = alias;
                } else {
                    first = scenario.equals("profileFirst") ? rename : alias;
                    second = scenario.equals("profileFirst") ? alias : rename;
                }
                check = "SELECT count(*) FROM removal_aliases";
            }
        }
        try (var executor = Executors.newSingleThreadExecutor();
             var c1 = db.getDataSource().getConnection(); var c2 = db.getDataSource().getConnection()) {
            int one = pid(c1);
            int two = pid(c2);
            assertNotEquals(one, two);
            c1.setAutoCommit(false);
            try {
                assertEquals("rows=1", first.execute(c1));
                var pending = executor.submit(() -> second.execute(c2));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                while (!db.queryForObject("SELECT ?=ANY(pg_blocking_pids(?))", Boolean.class, one, two)) {
                    if (pending.isDone()) fail("No lock wait: " + pending.get());
                    assertTrue(System.nanoTime() < deadline);
                }
                if (rollback) c1.rollback();
                else c1.commit();
                assertEquals(rollback ? "rows=1" : "23505", pending.get(25, TimeUnit.SECONDS));
            } finally {
                c1.rollback();
            }
        }
        assertEquals(List.of("profileFirst", "idFirst", "rollback").contains(scenario) ? 0 : 1,
                db.queryForObject(check, Integer.class));
        assertEquals(rollback || scenario.equals("profileFirst") ? HANDLE : "bravo",
                db.queryForObject("SELECT handle FROM players WHERE player_id=?", String.class, b.player));
        if (scenario.equals("idFirst")) {
            assertEquals(1, db.queryForObject("SELECT count(*) FROM player_identities WHERE player_id=?", Integer.class, id));
        }
        if (scenario.equals("request") || scenario.equals("target")) {
            assertEquals(a.account, db.queryForObject("SELECT account_id FROM account_removals WHERE request_id=?",
                    UUID.class, id));
        }
    }

    private void processing(JdbcTemplate db, UUID account) {
        db.update(REQUEST, UUID.randomUUID(), account);
        db.update("UPDATE account_removals SET phase='PROCESSING' WHERE account_id=?", account);
        db.update("UPDATE accounts SET status='DELETED' WHERE account_id=?", account);
    }

    @Test
    void v9RequestIdentityRetryAndEvidence() {
        var db = database("nine_request");
        flyway(db, "9").migrate();
        Owner a = owner(db, "alpha");
        UUID other = account(db, "DELETED");
        UUID request = UUID.randomUUID();
        rejects("23503", () -> db.update(REQUEST, request, UUID.randomUUID()));
        rejects("23514", () -> db.update("INSERT INTO account_removals(request_id,account_id,phase) VALUES (?,?,'BAD')",
                request, a.account));
        assertEquals(1, db.update(REQUEST, request, a.account));
        assertEquals(0, db.update(REQUEST + " ON CONFLICT DO NOTHING", request, a.account));
        assertEquals(a.account, db.queryForObject("SELECT account_id FROM account_removals WHERE request_id=?",
                UUID.class, request));
        rejects("23505", () -> db.update(REQUEST, request, other));
        rejects("23505", () -> db.update(REQUEST, UUID.randomUUID(), a.account));
        rejects("23514", () -> db.update("UPDATE account_removals SET account_id=?,phase='PROCESSING'", other));
        rejects("23514", () -> db.update("UPDATE account_removals SET request_id=gen_random_uuid(),phase='PROCESSING'"));
        String complete = "UPDATE account_removals SET phase='COMPLETED',completion_receipt=? WHERE account_id=?";
        UUID proof = UUID.randomUUID();
        rejects("23514", () -> db.update(complete, proof, a.account));
        for (String phase : List.of("PROCESSING", "RETRYABLE", "PROCESSING")) {
            assertEquals(1, db.update("UPDATE account_removals SET phase=?", phase));
        }
        rejects("23514", () -> db.update(complete, proof, a.account));
        rejects("23514", () -> db.update(ALIAS, a.player, a.account, UUID.randomUUID(), HANDLE));
        db.update("UPDATE accounts SET status='DELETED' WHERE account_id=?", a.account);
        rejects("23514", () -> db.update(complete, proof, a.account));
        db.update("INSERT INTO removal_aliases(player_id,account_id) VALUES (?,?)", a.player, a.account);
        rejects("23514", () -> db.update("UPDATE account_removals SET phase='COMPLETED'"));
        assertEquals(1, db.update(complete, proof, a.account));
        rejects("23514", () -> db.update("UPDATE account_removals SET phase='PROCESSING',completion_receipt=null"));
        rejects("23514", () -> db.update("DELETE FROM account_removals"));
        processing(db, other);
        rejects("23505", () -> db.update(complete, proof, other));
        assertEquals(1, db.update(complete, UUID.randomUUID(), other));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM player_identities", Integer.class));
    }

    @Test
    void v9AliasOwnershipAndReservationConstraints() {
        var db = database("nine_constraints");
        flyway(db, "9").migrate();
        Owner a = owner(db, "alpha");
        Owner b = owner(db, "bravo");
        Owner empty = owner(db, null);
        Owner live = owner(db, HANDLE);
        for (Owner o : List.of(a, b, empty)) processing(db, o.account);
        UUID id = UUID.randomUUID();
        String name = "anon-1111111111111111111";
        rejects("23503", () -> db.update(ALIAS, a.player, b.account, id, name));
        rejects("23503", () -> db.update(ALIAS, empty.player, empty.account, id, name));
        rejects("23514", () -> db.update(ALIAS, a.player, a.account, id, "bad"));
        rejects("23502", () -> db.update(ALIAS, a.player, a.account, id, null));
        rejects("23505", () -> db.update(ALIAS, a.player, a.account, live.player, name));
        rejects("23505", () -> db.update(ALIAS, a.player, a.account, id, HANDLE));
        db.update(ALIAS, a.player, a.account, id, name);
        String next = "anon-2222222222222222222";
        rejects("23505", () -> db.update(ALIAS, a.player, a.account, UUID.randomUUID(), next));
        rejects("23505", () -> db.update(ALIAS, b.player, b.account, id, next));
        rejects("23505", () -> db.update(ALIAS, b.player, b.account, UUID.randomUUID(), name));
        UUID free = account(db, "ACTIVE");
        rejects("23505", () -> db.update("INSERT INTO player_identities VALUES (?,?,now(),now())", id, free));
        rejects("23505", () -> db.update("UPDATE players SET handle=?,normalized_handle=? WHERE player_id=?",
                name, name, live.player));
        rejects("23514", () -> db.update("DELETE FROM removal_aliases"));
        rejects("23514", () -> db.update("UPDATE removal_aliases SET public_id=gen_random_uuid()"));
        rejects("23514", () -> db.update(RESERVED, new byte[31]));
        rejects("23514", () -> db.update("INSERT INTO reserved_handles VALUES (0,?)", new byte[32]));
        db.update(RESERVED, new byte[32]);
        rejects("23505", () -> db.update(RESERVED, new byte[32]));
        rejects("23514", () -> db.update("DELETE FROM reserved_handles"));
        rejects("23514", () -> db.update("UPDATE reserved_handles SET key_version=2"));
        rejects("23514", () -> db.execute("TRUNCATE reserved_handles"));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM reserved_handles", Integer.class));
    }

    private static final String TRANSITION = "SELECT * FROM installation_transition(?,?,?,?,?,?,?)";

    private String transition(JdbcTemplate db, Owner o, String action, long expected, UUID request) {
        return db.queryForObject("SELECT outcome FROM installation_transition(?,?,?,?,?,'operator','test')",
                String.class, o.account, o.device, action, expected, request);
    }

    private void state(JdbcTemplate db, Owner o, int revision) {
        assertEquals(revision, db.queryForObject("""
                SELECT count(*) FROM installation_events WHERE account_id=? AND installation_id=?
                """, Integer.class, o.account, o.device));
        assertEquals(true, db.queryForObject("""
                SELECT i.revoked_at IS NOT DISTINCT FROM
                    (SELECT occurred_at FROM installation_events e WHERE e.account_id=i.account_id
                     AND e.installation_id=i.installation_id AND revision=? AND action='REVOKE')
                FROM installations i WHERE account_id=? AND installation_id=?
                """, Boolean.class, revision, o.account, o.device));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 3, 6})
    void v7Upgrade(int from) {
        var db = database("upgrade7_" + from);
        if (from == 0) {
            assertEquals(7, flyway(db, "7").migrate().migrationsExecuted);
            assertEquals(0, db.queryForObject("SELECT count(*) FROM installation_events", Integer.class));
        } else {
            flyway(db, Integer.toString(from)).migrate();
            Owner a = owner(db, "first");
            Owner b = owner(db, "second");
            ordinary(db, UUID.randomUUID(), a, b, "PEER_CONFIRMED");
            UUID game = UUID.randomUUID();
            if (from == 6) receipt(db, game, a);
            db.update("""
                    INSERT INTO installations SELECT ?,installation_id,platform,app_version,core_version,
                    locale,created_at,last_seen_at,NULL FROM installations WHERE account_id=?
                    """, b.account, a.account);
            db.update("UPDATE installations SET revoked_at='2025-01-02 03:04:05.123456Z' WHERE account_id=?", a.account);
            var before = snapshot(db);
            assertEquals(7 - from, flyway(db, "7").migrate().migrationsExecuted);
            assertEquals(before, snapshot(db));
            if (from == 6) checkReceipt(db, game, a);
            flyway(db, "7").validate();
            assertEquals(0, flyway(db, "7").migrate().migrationsExecuted);
            state(db, a, 1);
            state(db, new Owner(b.account, b.player, a.device), 0);
            assertEquals(1, db.queryForObject("""
                    SELECT count(*) FROM installation_events WHERE origin='LEGACY' AND actor IS NULL
                    AND reason IS NULL AND occurred_at='2025-01-02 03:04:05.123456Z' AND action='REVOKE'
                    """, Integer.class));
            assertEquals("APPLIED", transition(db, a, "ALLOW", 1, UUID.randomUUID()));
            state(db, a, 2);
            assertEquals("APPLIED", transition(db, b, "REVOKE", 0, UUID.randomUUID()));
        }
        flyway(db, "7").validate();
        assertEquals(0, flyway(db, "7").migrate().migrationsExecuted);
        assertEquals("V7__installation_events.sql:-171586797", db.queryForObject(
                "SELECT script||':'||checksum FROM flyway_schema_history WHERE version='7' AND success", String.class));
        assertEquals(3, db.queryForObject("""
                SELECT count(*) FROM pg_proc WHERE pronamespace='public'::regnamespace
                AND proname IN ('installation_transition','installation_audit_text','protect_installation_events')
                AND proowner='squares'::regrole AND NOT prosecdef
                AND has_function_privilege('squares',oid,'EXECUTE')
                AND NOT has_function_privilege('identity_app',oid,'EXECUTE')
                AND NOT EXISTS (SELECT FROM aclexplode(coalesce(proacl,acldefault('f',proowner))) acl
                                WHERE acl.grantee<>proowner)
                """, Integer.class));
        verifyUpgrade(db);
    }

    @ParameterizedTest
    @ValueSource(strings = {"7", "8"})
    void v7AuditAndReplay(String version) {
        var db = database("audit" + version);
        flyway(db, version).migrate();
        Owner a = owner(db, null);
        Owner b = owner(db, null);
        Owner y = new Owner(a.account, a.player, UUID.randomUUID());
        assertEquals("MISSING", transition(db, y, "REVOKE", 0, UUID.randomUUID()));
        db.update("INSERT INTO installations VALUES (?,?,'WINDOWS','1','1','cs',now(),now(),NULL)", a.account, y.device);
        db.update("INSERT INTO installations VALUES (?,?,'WINDOWS','1','1','cs',now(),now(),NULL)", b.account, a.device);
        var bx = new Owner(b.account, b.player, a.device);
        UUID first = UUID.randomUUID();
        for (int rev = 0; rev < 4; rev++) {
            boolean active = rev % 2 == 0;
            assertEquals("UNCHANGED", transition(db, a, active ? "ALLOW" : "REVOKE", rev, UUID.randomUUID()));
            if (rev >= 2) {
                assertEquals("STALE", transition(db, a, active ? "REVOKE" : "ALLOW", rev - 2, UUID.randomUUID()));
            }
            assertEquals("APPLIED", transition(db, a, active ? "REVOKE" : "ALLOW", rev,
                    rev == 0 ? first : UUID.randomUUID()));
            state(db, a, rev + 1);
        }
        var replay = db.queryForMap(TRANSITION, a.account, a.device, "REVOKE", 0, first, "operator", "test");
        assertEquals("DUPLICATE", replay.get("outcome"));
        assertEquals(1L, replay.get("applied_revision"));
        assertEquals(4L, replay.get("current_revision"));
        assertNull(replay.get("current_revoked_at"));
        for (Owner other : List.of(y, bx)) {
            assertEquals("CONFLICT", transition(db, other, "REVOKE", 0, first));
            state(db, other, 0);
        }
        Object[] original = {a.account, a.device, "REVOKE", 0L, first, "operator", "test"};
        Object[] alternatives = {b.account, y.device, "ALLOW", 4L, first, "other", "different"};
        for (int i = 0; i < original.length; i++) {
            Object[] args = original.clone();
            args[i] = null;
            assertEquals("INVALID", db.queryForMap(TRANSITION, args).get("outcome"));
            if (i != 4) {
                args[i] = alternatives[i];
                assertEquals("CONFLICT", db.queryForMap(TRANSITION, args).get("outcome"));
            }
        }
        for (String invalid : List.of("", " ", "\u00a0\u2003", "a\tb", "a\u202eb", "x".repeat(501))) {
            for (int index : List.of(5, 6)) {
                Object[] args = original.clone();
                args[index] = invalid;
                assertEquals("INVALID", db.queryForMap(TRANSITION, args).get("outcome"));
            }
        }
        for (String actor : List.of(" System:fake", "MIGRATION:7", "x".repeat(101))) {
            assertEquals("INVALID", db.queryForMap(TRANSITION, a.account, a.device, "REVOKE", 4,
                    UUID.randomUUID(), actor, "test").get("outcome"));
        }
        assertEquals("INVALID", transition(db, a, "BAD", 4, UUID.randomUUID()));
        assertEquals("INVALID", transition(db, a, "REVOKE", -1, UUID.randomUUID()));
        state(db, a, 4);
        assertEquals(4, db.queryForObject("""
                SELECT count(*) FROM installation_events WHERE origin='ADMIN' AND actor='operator'
                AND reason='test' AND db_role='squares' AND occurred_at<=clock_timestamp()
                """, Integer.class));
        for (String sql : List.of("DELETE FROM installation_events", "UPDATE installation_events SET actor='x'",
                "TRUNCATE installation_events")) {
            assertThrows(DataAccessException.class, () -> db.execute(sql));
        }
        db.update("UPDATE installations SET revoked_at=now() WHERE installation_id=?", a.device);
        assertEquals("INCONSISTENT", transition(db, a, "REVOKE", 4, UUID.randomUUID()));
        assertEquals(4, db.queryForObject("SELECT count(*) FROM installation_events", Integer.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"7", "8"})
    void v7RollbackAndAuditFailure(String version) throws Exception {
        var db = database("rollback" + version);
        flyway(db, version).migrate();
        Owner a = owner(db, null);
        UUID request = UUID.randomUUID();
        try (Connection first = db.getDataSource().getConnection()) {
            first.setAutoCommit(false);
            try {
                assertEquals("APPLIED", command(first, a, request));
                state(db, a, 0);
            } finally {
                first.rollback();
            }
        }
        state(db, a, 0);
        db.execute("ALTER TABLE installation_events ADD CONSTRAINT force_failure CHECK(false)");
        var failure = assertThrows(DataAccessException.class, () -> transition(db, a, "REVOKE", 0, request));
        assertEquals("23514", assertInstanceOf(SQLException.class, failure.getRootCause()).getSQLState());
        state(db, a, 0);
        db.execute("ALTER TABLE installation_events DROP CONSTRAINT force_failure");
        assertEquals("APPLIED", transition(db, a, "REVOKE", 0, request));
        state(db, a, 1);
    }

    private String command(Connection c, Owner a, UUID request) throws SQLException {
        try (var stmt = c.prepareStatement("""
                SELECT outcome FROM installation_transition(?,?,'REVOKE',0,?,'operator','test')
                """)) {
            stmt.setQueryTimeout(25);
            stmt.setObject(1, a.account);
            stmt.setObject(2, a.device);
            stmt.setObject(3, request);
            try (var rows = stmt.executeQuery()) {
                assertTrue(rows.next());
                return rows.getString(1);
            }
        }
    }

    private int pid(Connection connection) throws SQLException {
        try (var stmt = connection.createStatement(); var rs = stmt.executeQuery("SELECT pg_backend_pid()")) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "same,true,DUPLICATE", "stale,true,STALE", "other,true,CONFLICT",
            "same,false,APPLIED", "stale,false,APPLIED", "other,false,APPLIED"})
    void v7ConcurrentCommands(String mode, boolean commit, String expected) throws Exception {
        for (String version : List.of("7", "8")) concurrentCommands(mode, commit, expected, version);
    }

    private void concurrentCommands(String mode, boolean commit, String expected, String version) throws Exception {
        var db = database("race" + version + "_" + mode + commit);
        flyway(db, version).migrate();
        Owner a = owner(db, null);
        Owner next = mode.equals("other") ? owner(db, null) : a;
        UUID request = UUID.randomUUID();
        UUID secondId = mode.equals("stale") ? UUID.randomUUID() : request;
        var worker = Executors.newSingleThreadExecutor();
        try (Connection first = db.getDataSource().getConnection();
             Connection second = db.getDataSource().getConnection()) {
            first.setAutoCommit(false);
            int one = pid(first);
            int two = pid(second);
            assertNotEquals(one, two);
            try {
                assertEquals("APPLIED", command(first, a, request));
                var pending = worker.submit(() -> command(second, next, secondId));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!db.queryForObject("SELECT ?=ANY(pg_blocking_pids(?))", Boolean.class, one, two)) {
                    if (pending.isDone()) fail("Command did not wait: " + pending.get());
                    assertTrue(System.nanoTime() < deadline, "Expected lock wait");
                }
                if (commit) first.commit();
                else first.rollback();
                assertEquals(expected, pending.get(10, TimeUnit.SECONDS));
                state(db, a, commit || a == next ? 1 : 0);
                if (a != next) state(db, next, commit ? 0 : 1);
                assertEquals(1, db.queryForObject("SELECT count(*) FROM installation_events", Integer.class));
                assertEquals(commit ? request : secondId,
                        db.queryForObject("SELECT request_id FROM installation_events", UUID.class));
            } finally {
                first.rollback();
            }
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    @Test
    void legacyBlockSurvivesRevoke() {
        var db = database("legacy_block_revoke");
        flyway(db, "3").migrate();
        Owner a = owner(db, null);
        db.update("UPDATE accounts SET status='BLOCKED' WHERE account_id=?", a.account);
        assertEquals(5, flyway(db, "8").migrate().migrationsExecuted);
        flyway(db, "8").validate();
        assertEquals(0, flyway(db, "8").migrate().migrationsExecuted);
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM account_blocks CROSS JOIN account_block_history_start
                WHERE origin='LEGACY' AND blocked_at=started_at AND unblocked_at IS NULL
                """, Integer.class));
        var before = protectedRows(db);
        assertEquals("APPLIED", transition(db, a, "REVOKE", 0, UUID.randomUUID()));
        assertEquals("BLOCKED", transition(db, a, "ALLOW", 1, UUID.randomUUID()));
        assertEquals(before, protectedRows(db));
        state(db, a, 1);
    }

    @Test
    void blockedMatrix() {
        var db = database("block_matrix");
        assertEquals(8, flyway(db, "8").migrate().migrationsExecuted);
        flyway(db, "8").validate();
        assertEquals(0, flyway(db, "8").migrate().migrationsExecuted);
        for (String status : List.of("ACTIVE", "BLOCKED", "DELETED")) {
            for (int rev : List.of(0, 1)) {
                for (String action : List.of("REVOKE", "ALLOW")) {
                    Owner a = owner(db, null);
                    if (rev == 1) assertEquals("APPLIED", transition(db, a, "REVOKE", 0, UUID.randomUUID()));
                    if (status.equals("BLOCKED")) {
                        assertEquals("CREATED", db.queryForObject("SELECT block_account(?,?,'test','test')",
                                String.class, a.account, UUID.randomUUID()));
                    } else if (status.equals("DELETED")) {
                        db.update("UPDATE accounts SET status='DELETED' WHERE account_id=?", a.account);
                    }
                    var rows = installationSnapshot(db);
                    var protectedData = protectedRows(db);
                    var missing = new Owner(a.account, a.player, UUID.randomUUID());
                    assertEquals("MISSING", transition(db, missing, action, rev, UUID.randomUUID()));
                    assertEquals(rows, installationSnapshot(db));
                    String expected = status.equals("DELETED") ? "DELETED"
                            : status.equals("BLOCKED") && action.equals("ALLOW") ? "BLOCKED"
                            : action.equals("REVOKE") == (rev == 1) ? "UNCHANGED" : "APPLIED";
                    UUID request = UUID.randomUUID();
                    assertEquals(expected, transition(db, a, action, rev, request));
                    assertEquals(protectedData, protectedRows(db));
                    if (expected.equals("APPLIED")) {
                        assertEquals(1, db.queryForObject("""
                                SELECT count(*) FROM installation_events WHERE request_id=? AND action=?
                                AND origin='ADMIN' AND actor='operator' AND reason='test' AND db_role='squares'
                                """, Integer.class, request, action));
                    } else assertEquals(rows, installationSnapshot(db));
                    state(db, a, rev + (expected.equals("APPLIED") ? 1 : 0));
                }
            }
        }
        for (String fault : List.of("missing", "extra", "future", "closed", "installation")) {
            Owner a = owner(db, null);
            if (!fault.equals("extra") && !fault.equals("closed"))
                db.update("UPDATE accounts SET status='BLOCKED' WHERE account_id=?", a.account);
            if (!fault.equals("missing"))
                block(db, a.account, fault.equals("future") ? "2099-01-01" : START, null,
                        fault.equals("closed") ? "2099-01-02" : null);
            if (fault.equals("installation"))
                db.update("UPDATE installations SET revoked_at=now() WHERE account_id=?", a.account);
            var before = installationSnapshot(db);
            assertEquals("INCONSISTENT", transition(db, a, "REVOKE", 0, UUID.randomUUID()), fault);
            assertEquals(before, installationSnapshot(db));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void timedRevoke(boolean alreadyDue) throws Exception {
        var db = database("timed_" + alreadyDue);
        flyway(db, "8").migrate();
        Owner a = owner(db, null);
        if (alreadyDue) {
            db.update("UPDATE accounts SET status='BLOCKED' WHERE account_id=?", a.account);
            block(db, a.account, START, END, null);
        } else {
            assertEquals("CREATED", db.queryForObject("SELECT block_account(?,?,'test','test',2)",
                    String.class, a.account, UUID.randomUUID()));
        }
        var before = protectedRows(db);
        assertEquals("APPLIED", transition(db, a, "REVOKE", 0, UUID.randomUUID()));
        assertEquals("BLOCKED", transition(db, a, "ALLOW", 1, UUID.randomUUID()));
        assertEquals(before, protectedRows(db));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!db.queryForObject("SELECT scheduled_end_at <= clock_timestamp() FROM account_blocks", Boolean.class)) {
            assertTrue(System.nanoTime() < deadline);
            Thread.sleep(100);
        }
        assertEquals("EXPIRED", db.queryForObject("SELECT expire_account(?)", String.class, a.account));
        assertEquals("system:expiry", db.queryForObject("""
                SELECT unblocked_by FROM account_blocks JOIN accounts USING(account_id) WHERE status='ACTIVE'
                """, String.class));
        state(db, a, 1);
    }

    private String raceStep(JdbcTemplate db, Owner a, UUID block, String step) {
        return switch (step) {
            case "block" -> db.queryForObject("SELECT block_account(?,?,'test','test')", String.class, a.account, block);
            case "unblock" -> db.queryForObject("SELECT unblock_account(?,?,'test','test')", String.class, a.account, block);
            case "expire" -> db.queryForObject("SELECT expire_account(?)", String.class, a.account);
            case "allow" -> transition(db, a, "ALLOW", 1, UUID.randomUUID());
            case "revoke" -> transition(db, a, "REVOKE", 0, UUID.randomUUID());
            default -> throw new IllegalArgumentException(step);
        };
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "revoke,unblock,true,APPLIED,UNBLOCKED,ACTIVE,1", "unblock,revoke,true,UNBLOCKED,APPLIED,ACTIVE,1",
            "revoke,expire,true,APPLIED,EXPIRED,ACTIVE,1", "expire,revoke,true,EXPIRED,APPLIED,ACTIVE,1",
            "block,allow,true,CREATED,BLOCKED,BLOCKED,1", "block,allow,false,CREATED,APPLIED,ACTIVE,2",
            "unblock,allow,true,UNBLOCKED,APPLIED,ACTIVE,2", "unblock,allow,false,UNBLOCKED,BLOCKED,BLOCKED,1",
            "revoke,unblock,false,APPLIED,UNBLOCKED,ACTIVE,0"})
    void blockRace(String first, String second, boolean commit, String result1, String result2,
                   String status, int revision) throws Exception {
        var db = database("blockrace_" + first + second + commit);
        flyway(db, "8").migrate();
        Owner a = owner(db, null);
        UUID block = UUID.randomUUID();
        if (second.equals("allow")) assertEquals("APPLIED", raceStep(db, a, block, "revoke"));
        boolean expiry = first.equals("expire") || second.equals("expire");
        if (expiry) {
            db.update("UPDATE accounts SET status='BLOCKED' WHERE account_id=?", a.account);
            block(db, a.account, START, END, null);
        } else if (!first.equals("block")) assertEquals("CREATED", raceStep(db, a, block, "block"));
        var worker = Executors.newSingleThreadExecutor();
        try (var one = db.getDataSource().getConnection(); var two = db.getDataSource().getConnection()) {
            var left = new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(one, true));
            var right = new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(two, true));
            left.setQueryTimeout(25);
            right.setQueryTimeout(25);
            one.setAutoCommit(false);
            int holder = pid(one);
            int waiter = pid(two);
            assertNotEquals(holder, waiter);
            try {
                assertEquals(result1, raceStep(left, a, block, first));
                var pending = worker.submit(() -> raceStep(right, a, block, second));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!db.queryForObject("SELECT ?=ANY(pg_blocking_pids(?))", Boolean.class, holder, waiter)) {
                    if (pending.isDone()) fail("Did not wait: " + pending.get());
                    assertTrue(System.nanoTime() < deadline);
                }
                if (commit) one.commit();
                else one.rollback();
                assertEquals(result2, pending.get(10, TimeUnit.SECONDS));
                assertEquals(status, db.queryForObject("SELECT status FROM accounts", String.class));
                assertEquals(status.equals("BLOCKED") ? 1 : 0, db.queryForObject(
                        "SELECT count(*) FROM account_blocks WHERE unblocked_at IS NULL", Integer.class));
                if (expiry) assertEquals("system:expiry", db.queryForObject(
                        "SELECT unblocked_by FROM account_blocks", String.class));
                state(db, a, revision);
            } finally {
                one.rollback();
            }
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void v10HistoryBaseline(boolean upgrade) {
        var db = database(upgrade ? "ten_upgrade" : "ten_fresh");
        var ids = new java.util.ArrayList<UUID>();
        if (upgrade) {
            assertEquals(9, flyway(db, "9").migrate().migrationsExecuted);
            flyway(db, "9").validate();
            Owner a = owner(db, "first");
            Owner b = owner(db, "second");
            for (int i = 0; i < 5; i++) ids.add(UUID.randomUUID());
            ordinary(db, ids.get(0), b, null, "UNVERIFIED");
            ordinary(db, ids.get(1), b, a, "PEER_CONFIRMED");
            ordinary(db, ids.get(2), b, a, "CONFLICTED");
            receipt(db, ids.get(3), a);
            ordinary(db, ids.get(4), b, null, "UNVERIFIED");
            receipt(db, ids.get(4), a);
        }
        var tables = List.of("games", "game_submissions", "game_players", "unscored_game_submissions",
                "casual_leaderboard", "casual_public_standings");
        java.util.function.Supplier<List<String>> rows = () -> tables.stream().flatMap(table ->
                db.queryForList("SELECT to_jsonb(t)::text FROM " + table + " t ORDER BY 1", String.class).stream()).toList();
        var before = upgrade ? rows.get() : List.of();
        var latest = Flyway.configure().dataSource(db.getDataSource()).locations("classpath:db/migration").load();
        assertEquals(upgrade ? 1 : 10, latest.migrate().migrationsExecuted);
        latest.validate();
        assertEquals("V10__track_game_history_revisions.sql", latest.info().current().getScript());
        assertEquals(before, rows.get());
        assertEquals(0, latest.migrate().migrationsExecuted);
        latest.validate();
        assertEquals(before, rows.get());
        assertEquals(ids.size(), db.queryForObject("SELECT count(*) FROM game_history_revisions", Integer.class));
        for (UUID id : ids) {
            assertEquals(1L, db.queryForObject("SELECT revision FROM game_history_revisions WHERE game_id=?", Long.class, id));
        }
        rejects("23514", () -> db.update("INSERT INTO game_history_revisions VALUES (?,0)", UUID.randomUUID()));
    }

    @Test
    void restoreArchives() throws Exception {
        String directory = System.getProperty("squares.test.archiveDir");
        var db = database("restore_source");
        if (directory != null) {
            admin.execute("CREATE DATABASE restore_identity OWNER identity_app");
            run("psql", "-U", POSTGRES.getUsername(), "-d", "restore_identity", "-v", "ON_ERROR_STOP=1", "-c",
                    "SET ROLE identity_app; CREATE TABLE realm(name text, enabled boolean); INSERT INTO realm VALUES ('squares',true)");
        }
        for (String stage : List.of("8", "9", "9full", "10full", "10")) {
            if (stage.equals("10")) db = database("restore_empty");
            var migrations = flyway(db, stage.replace("full", ""));
            migrations.migrate();
            migrations.validate();
            if (stage.equals("9full")) {
                Owner a = owner(db, "fixturea");
                Owner b = owner(db, "fixtureb");
                UUID mixed = UUID.randomUUID();
                ordinary(db, UUID.randomUUID(), a, null, "UNVERIFIED");
                receipt(db, UUID.randomUUID(), b);
                ordinary(db, mixed, a, null, "UNVERIFIED");
                receipt(db, mixed, b);
            }
            if (stage.equals("10full")) {
                assertEquals(3, db.update("UPDATE game_history_revisions SET revision=17 WHERE revision=1"));
            }
            if (directory != null) {
                System.out.println("Export " + stage + db.queryForList("""
                        SELECT installed_rank, version, script, checksum FROM flyway_schema_history
                        WHERE success ORDER BY installed_rank
                        """));
                String name = "restore" + stage;
                pair(name, db.queryForObject("SELECT current_database()", String.class), "restore_identity");
                try (var output = java.nio.file.Files.newOutputStream(java.nio.file.Path.of(directory, name + ".tar"),
                        java.nio.file.StandardOpenOption.CREATE_NEW)) {
                    POSTGRES.copyFileFromContainer("/tmp/" + name + ".tar", input -> input.transferTo(output));
                }
            }
        }
    }

    private Owner owner(JdbcTemplate db, String handle) {
        Owner o = new Owner(account(db, "ACTIVE"), UUID.randomUUID(), UUID.randomUUID());
        db.update("INSERT INTO player_identities VALUES (?,?,now(),now())", o.player, o.account);
        db.update("INSERT INTO installations VALUES (?,?,'WINDOWS','4.7.1','4.7.1','cs',now(),now(),null)",
                o.account, o.device);
        if (handle != null) {
            db.update("INSERT INTO players VALUES (?,?,?,?,1,now(),now())", o.player, handle, handle, handle);
        }
        return o;
    }

    private void ordinary(JdbcTemplate db, UUID game, Owner blue, Owner red, String verification) {
        db.update("""
                INSERT INTO games VALUES (?,'{"mode":"NETWORK"}',sha256('ordinary'),?,false,
                    '2021-01-01','2021-01-02',now(),now())
                """, game, verification);
        db.update("INSERT INTO game_players VALUES (?,'BLUE',?,'PROFILE','Blue',8,20,'WIN')", game, blue.player);
        db.update("INSERT INTO game_players VALUES (?,'RED',?,'PROFILE','Red',4,20,'LOSS')",
                game, red == null ? null : red.player);
        String state = switch (verification) {
            case "PEER_CONFIRMED" -> "MATCHED";
            case "CONFLICTED" -> "CONFLICTED";
            default -> "PENDING_PEER";
        };
        for (Owner o : red == null ? List.of(blue) : List.of(blue, red)) {
            db.update("""
                    INSERT INTO game_submissions VALUES (gen_random_uuid(),?,?,?,?,
                        jsonb_build_object('mode','NETWORK','submittedBySeat',?::text),sha256('ordinary'),?,now(),now())
                    """, game, o.account, o.player, o.device, o == blue ? "BLUE" : "RED", state);
        }
    }

    private JdbcTemplate freshV6(String name) {
        var db = database(name);
        assertEquals(6, flyway(db, "6").migrate().migrationsExecuted);
        return db;
    }

    private void verifyV6(JdbcTemplate db) {
        var migrations = flyway(db, "6");
        migrations.validate();
        assertEquals(0, migrations.migrate().migrationsExecuted);
        assertEquals(List.of(
                "1:1:V1__create_identities.sql:978026197:true",
                "2:2:V2__create_games.sql:-475367721:true",
                "3:3:V3__create_casual_leaderboard.sql:-2099425115:true",
                "4:4:V4__create_account_blocks.sql:1251638628:true",
                "5:5:V5__account_block_transitions.sql:1430792551:true",
                "6:6:V6__create_unscored_game_submissions.sql:1064014483:true"),
                db.queryForList("""
                        SELECT installed_rank || ':' || version || ':' || script || ':' || checksum || ':' || success::text
                        FROM flyway_schema_history ORDER BY installed_rank
                        """, String.class));
    }

    @Test
    void freshV6HistoryIsExactAndRepeatable() {
        var db = freshV6("fresh_v6");
        verifyV6(db);
        assertEquals(0, db.queryForObject("SELECT count(*) FROM unscored_game_submissions", Integer.class));
    }

    private List<String> historyRows(JdbcTemplate db) {
        return db.queryForList("""
                SELECT row_to_json(b)::text FROM account_blocks b
                UNION ALL SELECT row_to_json(h)::text FROM account_block_history_start h ORDER BY 1
                """, String.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5})
    void upgradePreservesGamesRanksAndHistory(int version) {
        var db = database("upgrade_from_" + version);
        flyway(db, "3").migrate();
        UUID legacy = account(db, "BLOCKED");
        Owner a = owner(db, "alpha");
        Owner b = owner(db, "bravo");
        ordinary(db, UUID.randomUUID(), b, null, "UNVERIFIED");
        ordinary(db, UUID.randomUUID(), b, a, "PEER_CONFIRMED");
        ordinary(db, UUID.randomUUID(), a, b, "CONFLICTED");
        if (version > 3) {
            flyway(db, Integer.toString(version)).migrate();
            block(db, a.account, START, null, END);
        }
        assertEquals(List.of(16, 4), db.queryForList("SELECT total_score FROM casual_leaderboard ORDER BY rank",
                Integer.class));
        var before = snapshot(db);
        var history = version > 3 ? historyRows(db) : List.of();
        assertEquals(6 - version, flyway(db, "6").migrate().migrationsExecuted);
        verifyV6(db);
        assertEquals(before, snapshot(db));
        if (version > 3) {
            assertEquals(history, historyRows(db));
        }
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM account_blocks CROSS JOIN account_block_history_start
                WHERE origin='LEGACY' AND account_id=? AND blocked_at=started_at AND upper_inf(effective_period)
                """, Integer.class, legacy));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM unscored_game_submissions", Integer.class));
    }

    private static final String RECEIPT = """
            INSERT INTO unscored_game_submissions VALUES (?,?,?,?,'RED',true,
                '2026-01-02 12:00:00.123456+01','2026-01-02 11:01:00.654321Z',
                sha256('original'),sha256('semantic'))
            """;

    private void receipt(JdbcTemplate db, UUID game, Owner o) {
        db.update(RECEIPT, game, o.account, o.player, o.device);
    }

    private void checkReceipt(JdbcTemplate db, UUID game, Owner o) {
        assertTrue(db.queryForObject("""
                SELECT submitted_by_account_id=? AND installation_id=? AND submitted_by_seat='RED' AND network
                    AND finished_at='2026-01-02 11:00:00.123456Z' AND received_at='2026-01-02 11:01:00.654321Z'
                    AND payload_hash=sha256('original') AND semantic_payload_hash=sha256('semantic')
                FROM unscored_game_submissions WHERE game_id=? AND submitted_by_player_id=?
                """, Boolean.class, o.account, o.device, game, o.player));
    }

    @Test
    void receiptsNeedNeitherGameNorProfileAndSurviveRevocation() {
        var db = freshV6("receipts");
        Owner a = owner(db, null);
        Owner b = owner(db, null);
        UUID game = UUID.randomUUID();
        var before = snapshot(db);
        receipt(db, game, a);
        checkReceipt(db, game, a);
        assertEquals(before, snapshot(db));
        receipt(db, game, b);
        assertEquals(before, snapshot(db));
        UUID another = UUID.randomUUID();
        db.update("INSERT INTO installations VALUES (?,?,'ANDROID','4.7.1','4.7.1','cs',now(),now(),null)",
                a.account, another);
        rejects("23505", () -> receipt(db, game, new Owner(a.account, a.player, another)));
        db.update("UPDATE installations SET revoked_at=now() WHERE installation_id=?", a.device);
        checkReceipt(db, game, a);
        checkReceipt(db, game, b);
        assertEquals(2, db.queryForObject("SELECT count(*) FROM unscored_game_submissions", Integer.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyOrdinaryPeerScoresInEitherOrder(boolean receiptFirst) {
        var db = freshV6("peer_" + receiptFirst);
        Owner a = owner(db, "alpha");
        Owner b = owner(db, "bravo");
        UUID game = UUID.randomUUID();
        if (receiptFirst) {
            receipt(db, game, a);
        }
        ordinary(db, game, b, null, "UNVERIFIED");
        var before = snapshot(db);
        if (!receiptFirst) {
            receipt(db, game, a);
        }
        assertEquals(before, snapshot(db));
        checkReceipt(db, game, a);
        checkPeer(db, game, b);
    }

    private void checkPeer(JdbcTemplate db, UUID game, Owner b) {
        assertEquals(List.of(b.player), db.queryForList("SELECT player_id FROM casual_leaderboard", UUID.class));
        assertTrue(db.queryForObject("""
                SELECT games=1 AND wins=1 AND total_score=8 AND status='PENDING_PEER'
                    AND verification_status='UNVERIFIED' AND NOT ranked AND payload_hash=sha256('ordinary')
                FROM casual_leaderboard l JOIN game_submissions s ON l.player_id=s.submitted_by_player_id
                JOIN games USING (game_id) WHERE game_id=? AND l.player_id=?
                """, Boolean.class, game, b.player));
    }

    @Test
    void invalidReceiptsFailWithExpectedSqlStateAndRollBack() {
        var db = freshV6("invalid_receipts");
        Owner a = owner(db, null);
        Owner b = owner(db, null);
        UUID game = UUID.randomUUID();
        receipt(db, game, a);
        for (String column : List.of("game_id", "submitted_by_account_id", "submitted_by_player_id",
                "installation_id", "submitted_by_seat", "network", "finished_at", "received_at",
                "payload_hash", "semantic_payload_hash")) {
            rejects("23502", () -> db.update("UPDATE unscored_game_submissions SET " + column + "=NULL"));
        }
        rejects("23503", () -> receipt(db, game, new Owner(UUID.randomUUID(), b.player, b.device)));
        rejects("23503", () -> receipt(db, game, new Owner(b.account, UUID.randomUUID(), b.device)));
        rejects("23503", () -> receipt(db, game, new Owner(b.account, b.player, a.device)));
        rejects("23514", () -> db.update("UPDATE unscored_game_submissions SET submitted_by_seat='OTHER'"));
        for (String hash : List.of("payload_hash", "semantic_payload_hash")) {
            for (int length : List.of(31, 33)) {
                rejects("23514", () -> db.update("UPDATE unscored_game_submissions SET " + hash
                        + "=repeat('a',?)::bytea", length));
            }
        }
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource()));
        rejects("23505", () -> tx.executeWithoutResult(status -> {
            receipt(db, game, b);
            checkReceipt(db, game, b);
            receipt(db, game, a);
        }));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM unscored_game_submissions", Integer.class));
        checkReceipt(db, game, a);
    }

    @Test
    void restoreRealV6Pair() throws Exception {
        var db = freshV6("source_v6");
        verifyV6(db);
        Owner a = owner(db, null);
        Owner b = owner(db, "bravo");
        UUID game = UUID.randomUUID();
        receipt(db, game, a);
        ordinary(db, game, b, null, "UNVERIFIED");
        checkReceipt(db, game, a);
        checkPeer(db, game, b);
        var before = snapshot(db);
        admin.execute("CREATE DATABASE identity_v6 OWNER identity_app");
        admin.execute("REVOKE ALL ON DATABASE identity_v6 FROM PUBLIC");
        run("psql", "-U", POSTGRES.getUsername(), "-d", "identity_v6", "-v", "ON_ERROR_STOP=1", "-c",
                "SET ROLE identity_app; CREATE TABLE realm(name text, enabled boolean); INSERT INTO realm VALUES ('squares',true)");
        pair("v6", "source_v6", "identity_v6");
        var restored = database("restored_v6");
        restored.execute("ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC");
        restore("v6", "squares", "restored_v6", "squares");
        admin.execute("CREATE DATABASE restored_identity_v6 OWNER identity_app");
        admin.execute("REVOKE ALL ON DATABASE restored_identity_v6 FROM PUBLIC");
        restore("v6", "identity_db", "restored_identity_v6", "identity_app");
        run("psql", "-U", POSTGRES.getUsername(), "-d", "restored_identity_v6", "-v", "ON_ERROR_STOP=1", "-c",
                "SET ROLE identity_app; SELECT 1 / count(*) FROM realm WHERE name='squares' AND enabled");
        flyway(restored, "6").validate();
        assertEquals(before, snapshot(restored));
        checkReceipt(restored, game, a);
        checkPeer(restored, game, b);
        rejects("23505", () -> receipt(restored, game, a));
        checkReceipt(restored, game, a);
        String archive = System.getProperty("squares.test.v6Archive");
        if (archive != null) {
            try (var output = java.nio.file.Files.newOutputStream(java.nio.file.Path.of(archive),
                    java.nio.file.StandardOpenOption.CREATE_NEW)) {
                POSTGRES.copyFileFromContainer("/tmp/v6.tar", input -> input.transferTo(output));
            }
        }
    }

    private void verifyV5(JdbcTemplate db) {
        Flyway flyway = flyway(db, "5");
        flyway.validate();
        assertEquals(0, flyway.migrate().migrationsExecuted);
        assertEquals(List.of("1", "2", "3", "4", "5"), db.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class));
        assertEquals(1430792551, db.queryForObject(
                "SELECT checksum FROM flyway_schema_history WHERE version='5'", Integer.class));
        assertEquals(4, db.queryForObject("""
                SELECT count(*) FROM pg_proc p WHERE pronamespace='public'::regnamespace
                AND proname IN ('account_block_transition','block_account','unblock_account','expire_account')
                AND NOT prosecdef AND proowner='squares'::regrole
                AND has_function_privilege('squares',p.oid,'EXECUTE')
                AND NOT has_function_privilege('identity_app',p.oid,'EXECUTE')
                AND NOT EXISTS (SELECT FROM aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) acl
                                WHERE acl.grantee <> p.proowner AND acl.privilege_type = 'EXECUTE')
                """, Integer.class));
        assertTrue(db.queryForObject("SELECT to_regclass('account_blocks_due') IS NOT NULL", Boolean.class));
    }

    @Test
    void upgradeV3DirectlyToV5() {
        var db = database("direct_upgrade");
        flyway(db, "3").migrate();
        UUID owner = seed(db);
        var before = snapshot(db);
        assertEquals(2, flyway(db, "5").migrate().migrationsExecuted);
        verifyV5(db);
        assertEquals(before, snapshot(db));
        assertEquals("BLOCKED", db.queryForObject("SELECT expire_account(?)", String.class, owner));
        UUID legacy = db.queryForObject("SELECT block_id FROM account_blocks WHERE account_id=? AND origin='LEGACY'",
                UUID.class, owner);
        assertEquals("UNBLOCKED", db.queryForObject(
                "SELECT unblock_account(?,?,'test','end')", String.class, owner, legacy));
    }

    @Test
    void freshV5RejectsInvalidTransitionsAndNeverExtendsOrReplaysBlocks() {
        var db = database("fresh_v5");
        assertEquals(5, flyway(db, "5").migrate().migrationsExecuted);
        verifyV5(db);
        UUID id = account(db, "ACTIVE");
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        String create = "SELECT block_account(?,?,'operator','test',?)";
        String close = "SELECT unblock_account(?,?,'operator','closed')";
        for (long invalid : new long[]{0, -1, 2147483648L}) {
            rejects("22023", () -> db.queryForObject(create, String.class, id, first, invalid));
        }
        rejects("22023", () -> db.queryForObject("SELECT block_account(?,?,' ','reason')", String.class, id, first));
        rejects("22023", () -> db.queryForObject("SELECT block_account(?,?,'op','')", String.class, id, first));
        rejects("22023", () -> db.queryForObject(close, String.class, id, null));
        assertEquals("MISSING", db.queryForObject(create, String.class, UUID.randomUUID(), first, 60));
        assertEquals("DELETED", db.queryForObject(create, String.class, account(db, "DELETED"), first, 60));
        assertEquals("INCONSISTENT", db.queryForObject(create, String.class, account(db, "BLOCKED"), first, 60));
        assertEquals("CREATED", db.queryForObject(create, String.class, id, first, 86400));
        assertEquals("UNCHANGED", db.queryForObject(create, String.class, id, first, 86400));
        assertEquals("STALE", db.queryForObject(create, String.class, id, first, 90000));
        assertEquals("BLOCKED", db.queryForObject(create, String.class, id, second, 90000));
        assertTrue(db.queryForObject("""
                SELECT scheduled_end_at-blocked_at=interval '24 hours' AND blocked_at=updated_at
                FROM account_blocks JOIN accounts USING(account_id) WHERE block_id=?
                """, Boolean.class, first));
        assertEquals("UNBLOCKED", db.queryForObject(close, String.class, id, first));
        assertEquals("STALE", db.queryForObject(close, String.class, id, first));
        assertEquals("STALE", db.queryForObject(create, String.class, id, first, 86400));
        assertEquals("CREATED", db.queryForObject(create, String.class, id, second, null));
        assertEquals("STALE", db.queryForObject(close, String.class, id, first));
        assertEquals("BLOCKED", db.queryForObject("SELECT expire_account(?)", String.class, id));
        assertEquals(2, db.queryForObject("SELECT count(*) FROM account_blocks WHERE account_id=?", Integer.class, id));
        assertTrue(db.queryForObject("SELECT upper_inf(effective_period) FROM account_blocks WHERE block_id=?",
                Boolean.class, second));
    }
}
