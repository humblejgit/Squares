package cz.humblej.squares.server.submission;

import java.sql.Connection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

/** One physical service connection. No connection lookup through the application's pool. */
public final class WindowLab {
    // Identity and installation precede the game advisory lock, as in PUT.
    public static final String TABLES = "accounts,account_identities,player_identities,players,installations,"
            + "account_blocks,account_block_history_start,installation_events,account_removals,removal_aliases,"
            + "reserved_handles,games,game_submissions,game_players,unscored_game_submissions,"
            + "game_history_revisions,lab.plan,lab.ready,lab.used";
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final LockedGameHistory reader;
    public final int pid;

    public WindowLab(Connection connection) {
        var ds = new SingleConnectionDataSource(connection, true);
        db = new JdbcTemplate(ds);
        var manager = new DataSourceTransactionManager(ds);
        tx = new TransactionTemplate(manager);
        reader = new LockedGameHistory(db, new GameSubmissionRepository(db), manager);
        pid = db.queryForObject("select pg_backend_pid()", Integer.class);
    }

    private long xid() {
        assertEquals(pid, db.queryForObject("select pg_backend_pid()", Integer.class));
        assertEquals("read committed", db.queryForObject("show transaction_isolation", String.class));
        return db.queryForObject("select txid_current()", Long.class);
    }

    private void exclusive() {
        assertEquals(Boolean.TRUE, db.queryForObject("""
                select not datallowconn
                and not exists(select from pg_stat_activity where datname=current_database()
                    and pid<>pg_backend_pid() and backend_type<>'autovacuum worker')
                and not exists(select from pg_prepared_xacts where database=current_database())
                and not exists(select from pg_locks where database=d.oid and pid is distinct from pg_backend_pid())
                from pg_database d where datname=current_database()
                """, Boolean.class));
    }

    public void locks() {
        for (String name : TABLES.split(",")) {
            assertEquals(Boolean.TRUE, db.queryForObject("""
                    select exists(select from pg_locks where pid=pg_backend_pid() and granted
                    and mode='ExclusiveLock' and relation=?::regclass)
                    """, Boolean.class, name), name);
        }
    }

    // Test baseline for detecting drift only. It cannot certify provenance or supply V6 evidence.
    public String snapshot(UUID id) {
        return db.queryForObject("""
                select jsonb_build_array(
                  (select jsonb_agg(g) from games g where game_id=?),
                  (select jsonb_agg(s order by submission_id) from game_submissions s where game_id=?),
                  (select jsonb_agg(p order by seat) from game_players p where game_id=?),
                  (select jsonb_agg(r order by submitted_by_player_id) from unscored_game_submissions r where game_id=?),
                  (select jsonb_agg(jsonb_build_array(a,i,p,u,d) order by p.player_id,i.subject)
                   from game_submissions s join accounts a on a.account_id=s.submitted_by_account_id
                   join account_identities i using(account_id)
                   join player_identities p on p.account_id=a.account_id and p.player_id=s.submitted_by_player_id
                   join players u on u.player_id=p.player_id
                   join installations d on d.account_id=a.account_id and d.installation_id=s.installation_id
                   where s.game_id=?))::text
                """, String.class, id, id, id, id, id);
    }

    public record Plan(UUID id, String baseline) {}

    // Simulated independent memory of this service. Never reconstruct it from lab.used.
    // Losing the witness makes an existing marker unverifiable, even on a new connection.
    private record Use(Plan plan, long version, int backend, long transaction) {}
    private final Map<UUID, Use> committed = new HashMap<>();

    private boolean matches(Use use) {
        return db.queryForObject("""
                select count(*) from lab.used where game_id=? and version=? and pid=? and xid=?
                """, Integer.class, use.plan.id, use.version, use.backend, use.transaction) == 1;
    }

    public Plan prepare(UUID id) {
        var plan = new Plan(id, snapshot(id));
        db.update("insert into lab.plan values (?,?)", id, plan.baseline);
        db.update("insert into lab.ready values (?,1)", id);
        return plan;
    }

    public String run(Plan plan, boolean gate, boolean protect, boolean rollback,
                      Runnable checked, Runnable beforeEnd) {
        return tx.execute(status -> {
            db.execute("set local lock_timeout='10s'");
            db.execute("set local statement_timeout='15s'");
            long transaction = xid();
            if (gate) exclusive();
            if (protect) {
                db.execute("lock table " + TABLES + " in exclusive mode");
                locks();
            }
            UUID id = plan.id;
            if (!Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select from lab.plan p join lab.ready r using(game_id)
                      join game_history_revisions h using(game_id)
                      where game_id=? and p.body=? and r.version=1 and h.revision=r.version)
                    """, Boolean.class, id, plan.baseline))) return "STALE";
            var result = new java.util.concurrent.atomic.AtomicReference<>("STOP");
            reader.process(id, 1, source -> {
                assertEquals(transaction, xid());
                // Only a single ordinary synthetic submission is eligible in this lab.
                if (!source.receipts().isEmpty() || source.games().size()!=1 || source.seats().size()!=2
                        || source.submissions().size()!=1 || !plan.baseline.equals(snapshot(id))) return;
                var s = source.submissions().getFirst();
                if (db.queryForObject("""
                        select count(*) from player_identities p join installations d using(account_id)
                        join players u using(player_id) join account_identities a using(account_id)
                        where p.player_id=? and p.account_id=? and d.installation_id=?
                        """, Integer.class, s.submittedByPlayerId(), s.submittedByAccountId(), s.installationId()) != 1) return;
                checked.run();
                if (gate) exclusive();
                Use previous = committed.get(id);
                if (previous != null) {
                    if (previous.plan.equals(plan) && previous.version == source.revision() && matches(previous))
                        result.set("REPLAY");
                    return; // A missing or inconsistent marker cannot be repaired by replay.
                }
                Use expected = new Use(plan, source.revision(), pid, transaction);
                int n = db.update("""
                        insert into lab.used values (?,1,pg_backend_pid(),txid_current())
                        on conflict(game_id,version) do nothing
                        """, id);
                if (n == 0) return; // Conflict with no independent proof: retain STOP.
                assertEquals(1, n);
                assertTrue(matches(expected));
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() {
                        committed.put(id, expected);
                    }
                });
                result.set("USED");
            });
            assertEquals(transaction, xid());
            if (protect) locks();
            beforeEnd.run();
            if (gate) exclusive();
            if (rollback) status.setRollbackOnly();
            return result.get();
        });
    }
}
