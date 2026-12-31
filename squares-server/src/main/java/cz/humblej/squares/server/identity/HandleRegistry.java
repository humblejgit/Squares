package cz.humblej.squares.server.identity;

import java.util.Locale;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
class HandleRegistry {
    static final String INPUT = "[A-Za-z0-9][A-Za-z0-9_-]{2,23}";
    private final JdbcTemplate db;
    private final HandleKeys keys;

    HandleRegistry(JdbcTemplate db, HandleKeys keys) {
        this.db = db;
        this.keys = keys;
    }

    static String normalize(String input) {
        if (input == null || !input.matches(INPUT)) throw new IllegalArgumentException("Invalid handle");
        return input.toLowerCase(Locale.ROOT);
    }

    // IdentityService already holds the account lock. A new identity took V9 lock 91.
    // Do not mark the outer transaction rollback-only: IdentityService may use a savepoint.
    String assign(String input, String previous) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Profile transaction required");
        }
        String name = normalize(input);
        if (name.equals(previous)) return name;
        lock(name, previous, false);
        if (reserved(name) || occupied(name)) throw new HandleUnavailableException();
        return name;
    }

    // Internal only. Reserve a vacant name, or retry a reservation without changing its version.
    @Transactional
    boolean reserve(String input) {
        String name = normalize(input);
        lock(name, null, true);
        return insert(name, null);
    }

    // Future caller owns the surrounding transaction and must replace the profile before commit.
    @Transactional(propagation = Propagation.MANDATORY)
    boolean reserveLast(UUID account, UUID player) {
        db.queryForObject("SELECT account_id FROM accounts WHERE account_id=? FOR UPDATE", UUID.class, account);
        db.queryForObject("SELECT player_id FROM player_identities WHERE account_id=? AND player_id=? FOR UPDATE",
                UUID.class, account, player);
        String name = db.queryForObject("SELECT normalized_handle FROM players WHERE player_id=? FOR UPDATE",
                String.class, player);
        lock(name, null, true);
        return insert(name, player);
    }

    private boolean insert(String name, UUID owner) {
        int version = keys.active();
        if (reserved(name)) return false;
        if (owner == null && occupied(name)) throw new HandleUnavailableException();
        db.update("INSERT INTO reserved_handles(key_version,handle_mac) VALUES (?,?)", version, keys.tag(version, name));
        return true;
    }

    private void lock(String name, String previous, boolean writer) {
        if (!"read committed".equals(db.queryForObject("SHOW transaction_isolation", String.class))) {
            throw new HandleKeys.Unavailable();
        }
        // Sort the signed lock numbers, not the strings. A collision requires only one lock.
        var locks = db.queryForList("""
                SELECT DISTINCT hashtext(h) AS k FROM (VALUES (?::text),(?::text)) AS names(h)
                WHERE h IS NOT NULL ORDER BY k
                """, Integer.class, name, previous);
        for (int key : locks) {
            db.queryForObject("SELECT pg_advisory_xact_lock(92, ?)", Object.class, key);
        }
        // Serialize changes to the set of stored versions, including the first reservation.
        db.queryForObject(writer ? "SELECT pg_advisory_xact_lock(93, 0)"
                : "SELECT pg_advisory_xact_lock_shared(93, 0)", Object.class);
    }

    private boolean reserved(String name) {
        var versions = db.queryForList("SELECT DISTINCT key_version FROM reserved_handles", Integer.class);
        keys.requireCoverage(versions);
        boolean found = false;
        for (int version : versions) {
            found |= db.queryForObject("""
                    SELECT EXISTS (SELECT FROM reserved_handles WHERE key_version=? AND handle_mac=?)
                    """, Boolean.class, version, keys.tag(version, name));
        }
        return found;
    }

    private boolean occupied(String name) {
        return db.queryForObject("""
                SELECT EXISTS (SELECT FROM players WHERE normalized_handle=?)
                    OR EXISTS (SELECT FROM removal_aliases WHERE public_handle=?)
                """, Boolean.class, name, name);
    }
}
