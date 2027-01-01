package cz.humblej.squares.server.submission;

import java.util.*;
import java.util.function.Consumer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import static cz.humblej.squares.server.submission.HistoryComparison.Path.*;

/** Test-only lab. No mutations of game tables. */
public final class ConversionLab {
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final Set<Integer> keys;
    private final Set<Integer> readers;
    private final VersionedHistory codec;

    public ConversionLab(JdbcTemplate db, ObjectMapper mapper) {
        this(db, mapper, Set.of(1, 2), Set.of(1));
    }

    public ConversionLab(JdbcTemplate db, ObjectMapper mapper, Set<Integer> keys, Set<Integer> readers) {
        this.db = db;
        this.mapper = mapper;
        this.keys = Set.copyOf(keys);
        this.readers = Set.copyOf(readers);
        var material = new HashMap<Integer, String>();
        for (int k : keys) material.put(k, "synthetic-history-3e-key-" + k);
        codec = new VersionedHistory(mapper, material);
    }

    public void install() {
        db.execute("""
                CREATE SCHEMA IF NOT EXISTS lab;
                CREATE TABLE IF NOT EXISTS lab.used(game uuid, generation bigint, backend int, tx bigint);
                CREATE TABLE IF NOT EXISTS lab.ops(op uuid PRIMARY KEY, game uuid, key_id int, revision text, result text);
                CREATE TABLE IF NOT EXISTS lab.parts(game uuid, slot text, packet text NOT NULL, PRIMARY KEY(game,slot));
                CREATE TABLE IF NOT EXISTS lab.ready(game uuid PRIMARY KEY, revision text, key_id int, reader int,
                    source_revision bigint NOT NULL);
                CREATE TABLE IF NOT EXISTS lab.witness(game uuid, owner uuid, raw bytea, semantic bytea,
                    seat text, network boolean, finish timestamptz, PRIMARY KEY(game,owner));
                CREATE TABLE IF NOT EXISTS lab.audit(op uuid PRIMARY KEY, actor text, at_time timestamptz,
                    generation uuid, result text);
                CREATE TABLE IF NOT EXISTS lab.approval_root(op uuid PRIMARY KEY REFERENCES lab.audit(op), root text NOT NULL);
                """);
    }

    public void witness(UUID game, UUID owner, PutGameSubmissionRequest original) {
        require(original.players().stream().anyMatch(p -> p.seat() == original.submittedBySeat()
                && owner.equals(p.playerId())), "WITNESS");
        db.update("INSERT INTO lab.witness VALUES (?,?,?,?,?,?,?)", game, owner,
                SubmissionFingerprint.hash(mapper.writeValueAsString(original)), SubmissionFingerprint.semantic(original),
                original.submittedBySeat().name(), original.mode().name().equals("NETWORK"),
                java.sql.Timestamp.from(original.finishedAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS)));
    }

    public <T> T transaction(java.util.function.Supplier<T> action) {
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        tx.setTimeout(30);
        return tx.execute(status -> {
            db.execute("SET LOCAL lock_timeout='15s'");
            return action.get();
        });
    }

    private void lock(UUID game) {
        new GameSubmissionRepository(db).lockGame(game);
    }

    private String digest(UUID game, boolean checkpoint) {
        var rows = new ArrayList<String>();
        for (String table : List.of("games", "game_submissions", "game_players", "unscored_game_submissions",
                "lab.witness", "lab.ready", "lab.parts", "lab.ops")) {
            if (!checkpoint && table.startsWith("lab.") && !table.equals("lab.witness")) continue;
            String id = table.startsWith("lab.") ? "game" : "game_id";
            rows.add(table);
            rows.addAll(db.queryForList("SELECT to_jsonb(t)::text FROM " + table + " t WHERE " + id + "=? ORDER BY 1",
                    String.class, game));
        }
        return HexFormat.of().formatHex(SubmissionFingerprint.hash(mapper.writeValueAsString(rows)));
    }

    private static class Stop extends RuntimeException {
        Stop(String reason) { super(reason); }
    }

    private static void require(boolean valid, String reason) {
        if (!valid) throw new Stop(reason);
    }

    private boolean matches(String json, String known, byte[] hash) {
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT ?::jsonb=?::jsonb", Boolean.class, json, known))) return false;
        // Two documented lab encodings only. JSONB text is not the original byte stream.
        return Arrays.equals(hash, SubmissionFingerprint.hash(known))
                || Arrays.equals(hash, SubmissionFingerprint.hash(mapper.readTree(known).toPrettyString()));
    }

    private void add(Map<String, String> parts, UUID game, UUID owner, HistoryComparison.Path kind,
                     int key, byte[] hash, String json) {
        String packet = codec.prepare(new VersionedHistory.Binding(game, owner, kind), key, hash, json);
        require(packet != null && parts.put(kind + ":" + owner, packet) == null, "INVALID_" + kind);
    }

    private Map<String, String> source(UUID game, int key) {
        return source(game, key, db.queryForList("SELECT * FROM games WHERE game_id=?", game),
                db.queryForList("SELECT * FROM game_submissions WHERE game_id=?", game),
                db.queryForList("SELECT * FROM unscored_game_submissions WHERE game_id=?", game),
                db.queryForList("SELECT * FROM game_players WHERE game_id=?", game));
    }

    private Map<String, String> source(UUID game, int key, List<Map<String, Object>> games,
                                       List<Map<String, Object>> own, List<Map<String, Object>> receipts,
                                       List<Map<String, Object>> players) {
        require(keys.contains(key), "KEY");
        require(readers.contains(1), "READER");
        var parts = new TreeMap<String, String>();
        var owners = new HashSet<UUID>();
        var seats = new HashSet<String>();
        require(players.size() == (games.isEmpty() ? 0 : 2), "SEATS");
        for (var row : java.util.stream.Stream.concat(own.stream(), receipts.stream()).toList()) {
            UUID owner = (UUID) row.get("submitted_by_player_id");
            require(owners.add(owner) && db.queryForObject("""
                    SELECT count(*) FROM player_identities p JOIN installations i USING(account_id)
                    WHERE p.player_id=? AND p.account_id=? AND i.installation_id=?
                    """, Integer.class, owner, row.get("submitted_by_account_id"), row.get("installation_id")) == 1, "OWNER");
        }
        for (var row : receipts) {
            UUID owner = (UUID) row.get("submitted_by_player_id");
            byte[] semantic = (byte[]) row.get("semantic_payload_hash");
            require(db.queryForObject("""
                    SELECT count(*) FROM lab.witness WHERE game=? AND owner=? AND raw=? AND semantic=?
                    AND seat=? AND network=? AND finish=?
                    """, Integer.class, game, owner, row.get("payload_hash"), semantic,
                    row.get("submitted_by_seat"), row.get("network"), row.get("finished_at")) == 1, "RECEIPT");
            add(parts, game, owner, RECEIPT, key, semantic, null);
        }
        require(!owners.isEmpty() && games.isEmpty() == own.isEmpty(), "MISSING");
        if (games.isEmpty()) return parts;
        var g = games.getFirst();
        require(own.size() <= 2 && !Boolean.TRUE.equals(g.get("ranked")), "COUNT");
        var first = own.stream().filter(r -> r.get("received_at").equals(g.get("created_at"))).toList();
        require(first.size() == 1 && own.stream().noneMatch(r -> ((java.sql.Timestamp) r.get("received_at"))
                .before((java.sql.Timestamp) g.get("created_at"))), "FIRST");
        String canonical = g.get("canonical_payload").toString();
        UUID author = (UUID) first.getFirst().get("submitted_by_player_id");
        boolean agrees = true;
        for (var row : own) {
            UUID owner = (UUID) row.get("submitted_by_player_id");
            String raw = row.get("payload").toString();
            byte[] hash = (byte[]) row.get("payload_hash");
            PutGameSubmissionRequest dto;
            try {
                dto = mapper.readValue(raw, PutGameSubmissionRequest.class);
            } catch (RuntimeException bad) {
                throw new Stop("BODY");
            }
            require(matches(raw, mapper.writeValueAsString(dto), hash), "HASH");
            require(dto.mode().name().equals("NETWORK") && seats.add(dto.submittedBySeat().name()), "SEAT");
            require(players.stream().filter(p -> dto.submittedBySeat().name().equals(p.get("seat"))
                    && owner.equals(p.get("player_id"))).count() == 1, "SEAT");
            add(parts, game, owner, OWN, key, hash, raw);
            String projection = HistoricalFormats.canonical(mapper, dto);
            if (owner.equals(author)) {
                byte[] ch = (byte[]) g.get("canonical_payload_hash");
                require(matches(canonical, projection, ch), "PEER");
                add(parts, game, owner, PEER, key, ch, canonical);
                for (var p : dto.players()) {
                    require(players.stream().filter(s -> p.seat().name().equals(s.get("seat"))
                            && p.playerType().name().equals(s.get("player_type"))
                            && p.displayNameSnapshot().trim().equals(s.get("display_name_snapshot"))
                            && Objects.equals(p.score(), s.get("score"))
                            && Objects.equals(p.thinkingSeconds(), s.get("thinking_seconds"))
                            && p.outcome().name().equals(s.get("outcome"))).count() == 1, "SNAPSHOT");
                }
            } else {
                agrees = Boolean.TRUE.equals(db.queryForObject("""
                        SELECT (?::jsonb - 'coreVersion') = (?::jsonb - 'coreVersion')
                        """, Boolean.class, canonical, projection));
            }
        }
        require(players.stream().filter(p -> p.get("player_id") != null).count() == own.size(), "OCCUPANCY");
        String state = own.size() == 1 ? "PENDING_PEER" : agrees ? "MATCHED" : "CONFLICTED";
        String check = own.size() == 1 ? "UNVERIFIED" : agrees ? "PEER_CONFIRMED" : "CONFLICTED";
        require(check.equals(g.get("verification_status")) && own.stream().allMatch(r -> state.equals(r.get("status"))),
                "STATE");
        return parts;
    }
    // Only the test adapter translates the typed production snapshot into the 3f verifier's input.
    private Map<String, Object> fields(Record row) {
        var result = new LinkedHashMap<String, Object>();
        for (var field : row.getClass().getRecordComponents()) {
            String name = field.getName().replaceAll("([A-Z])", "_$1").toLowerCase(Locale.ROOT);
            try {
                Object value = field.getAccessor().invoke(row);
                result.put(name, value instanceof java.time.Instant time ? java.sql.Timestamp.from(time) : value);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("Unreadable test projection");
            }
        }
        return result;
    }

    private List<Map<String, Object>> checkRows(UUID game, List<? extends Record> loaded, String table, String order) {
        var expected = db.queryForList("SELECT * FROM " + table + " WHERE game_id=? ORDER BY " + order, game);
        var actual = loaded.stream().map(this::fields).toList();
        if (actual.size() != expected.size()) throw new AssertionError(table + " count");
        for (int i = 0; i < actual.size(); i++) {
            var row = actual.get(i);
            var reference = expected.get(i);
            if (!row.keySet().equals(reference.keySet())) throw new AssertionError(table + " columns");
            if (!loaded.get(i).toString().endsWith("[redacted]")) throw new AssertionError("Unsafe rendering");
            for (String column : row.keySet()) {
                Object value = reference.get(column);
                if (column.equals("payload") || column.equals("canonical_payload")) value = value.toString();
                if (!Objects.deepEquals(value, row.get(column))) throw new AssertionError(table + "." + column);
            }
            require(game.equals(row.get("game_id")), "UUID");
        }
        return actual;
    }

    public enum Step { READ, VERIFY, OMIT_SEAT, FAIL_AFTER_WRITE }

    public String inspect(org.springframework.context.ApplicationContext context, UUID id, long revision,
                          UUID prepared, Step step, Consumer<String> hook) {
        var outcome = new java.util.concurrent.atomic.AtomicReference<String>();
        try {
            context.getBean(LockedGameHistory.class).process(id, revision, loaded -> {
                try {
                    require(id.equals(loaded.gameId()) && revision == loaded.revision(), "IDENTITY");
                    if (!loaded.toString().equals("Source[redacted]")) throw new AssertionError("Unsafe source");
                    var games = checkRows(id, loaded.games(), "games", "game_id");
                    var own = checkRows(id, loaded.submissions(), "game_submissions", "submission_id");
                    var seats = checkRows(id, loaded.seats(), "game_players", "seat COLLATE \"C\"");
                    var receipts = checkRows(id, loaded.receipts(), "unscored_game_submissions", "submitted_by_player_id");
                    if (step == Step.READ) {
                        outcome.set("READ:" + games.size() + ":" + own.size() + ":" + seats.size() + ":" + receipts.size());
                        return;
                    }
                    require(id.equals(prepared), "FOREIGN");
                    var headers = db.queryForList("SELECT * FROM lab.ready WHERE game=?", prepared);
                    require(headers.size() == 1, "HEADER");
                    var header = headers.getFirst();
                    require(Long.valueOf(revision).equals(header.get("source_revision")), "BOUND_REVISION");
                    require(Integer.valueOf(1).equals(header.get("reader")), "READER");
                    // Negative control: the underlying rows and the old digest remain intact.
                    if (step == Step.OMIT_SEAT) seats = seats.subList(1, seats.size());
                    var expected = source(id, (int) header.get("key_id"), games, own, receipts, seats);
                    var packets = stored(prepared);
                    require(expected.keySet().equals(packets.keySet()), "PARTS");
                    require(expected.equals(packets), "PACKET");
                    require(digest(id, false).equals(header.get("revision")), "DIGEST");
                } catch (Stop invalid) {
                    outcome.set(invalid.getMessage());
                    return;
                }
                Long tx = db.queryForObject("SELECT txid_current()", Long.class);
                hook.accept("CHECKED");
                int inserted = db.update("""
                        INSERT INTO lab.used SELECT ?,?,pg_backend_pid(),txid_current()
                        WHERE txid_current()=?
                        """, id, revision, tx);
                if (inserted != 1) throw new AssertionError("Transaction changed");
                hook.accept("WRITTEN");
                if (step == Step.FAIL_AFTER_WRITE) throw new IllegalStateException("synthetic private detail");
                outcome.set("USED");
            });
            return Objects.requireNonNull(outcome.get());
        } catch (LockedGameHistory.Rejected rejected) {
            if (rejected.getCause() != null || !rejected.getMessage().equals(rejected.reason.name())) {
                throw new AssertionError("Unsafe rejection");
            }
            return rejected.reason.name();
        }
    }

    private Map<String, String> stored(UUID game) {
        var result = new TreeMap<String, String>();
        db.query("SELECT slot,packet FROM lab.parts WHERE game=?", rs -> {
            result.put(rs.getString(1), rs.getString(2));
        }, game);
        return result;
    }

    // Independent of the 3f digest. Call under the game lock or within the inventory snapshot.
    private boolean sameRevision(UUID game) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT FROM lab.ready r JOIN game_history_revisions h
                    ON h.game_id=r.game AND h.revision=r.source_revision WHERE r.game=?)
                """, Boolean.class, game));
    }

    public boolean revisionMatches(UUID game) {
        return transaction(() -> {
            lock(game);
            return sameRevision(game);
        });
    }

    private boolean valid(UUID game, String revision) {
        if (!sameRevision(game)) return false;
        var rows = db.queryForList("SELECT * FROM lab.ready WHERE game=?", game);
        if (rows.size() != 1) return false;
        var r = rows.getFirst();
        if (!revision.equals(r.get("revision")) || !Integer.valueOf(1).equals(r.get("reader"))) return false;
        try {
            return source(game, (int) r.get("key_id")).equals(stored(game));
        } catch (Stop invalid) {
            return false;
        }
    }

    public boolean ready(UUID game) {
        return transaction(() -> {
            lock(game);
            return valid(game, digest(game, false));
        });
    }

    public String run(UUID op, UUID game, int key) {
        return run(op, game, key, phase -> {});
    }

    public String run(UUID op, UUID game, int key, Consumer<String> hook) {
        return transaction(() -> {
            lock(game);
            hook.accept("LOCKED");
            var generations = db.queryForList("SELECT revision FROM game_history_revisions WHERE game_id=?",
                    Long.class, game);
            String rev = digest(game, false);
            db.update("INSERT INTO lab.ops VALUES (?,?,?,?,'START') ON CONFLICT DO NOTHING", op, game, key, rev);
            var prior = db.queryForMap("SELECT * FROM lab.ops WHERE op=? FOR UPDATE", op);
            if (!game.equals(prior.get("game")) || !Integer.valueOf(key).equals(prior.get("key_id"))) return "WRONG_TARGET";
            if (generations.isEmpty()) {
                if ("START".equals(prior.get("result"))) {
                    db.update("UPDATE lab.ops SET result='NO_REVISION' WHERE op=?", op);
                }
                return "NO_REVISION";
            }
            if ("READY".equals(prior.get("result"))) {
                if (!rev.equals(prior.get("revision"))) return "STALE";
                return valid(game, rev) ? "REPLAY" : "UNAVAILABLE";
            }
            Map<String, String> expected;
            try {
                expected = source(game, key);
            } catch (Stop invalid) {
                db.update("UPDATE lab.ops SET result=?,revision=? WHERE op=?", invalid.getMessage(), rev, op);
                return invalid.getMessage();
            }
            var existing = stored(game);
            var headers = db.queryForList("SELECT * FROM lab.ready WHERE game=?", game);
            boolean sameRevision = !headers.isEmpty() && rev.equals(headers.getFirst().get("revision"));
            if (sameRevision && !valid(game, rev)) {
                db.update("UPDATE lab.ops SET result='INTEGRITY' WHERE op=?", op);
                return "INTEGRITY";
            }
            if (!sameRevision || !existing.equals(expected)) {
                db.update("DELETE FROM lab.parts WHERE game=?", game);
                for (var entry : expected.entrySet()) {
                    db.update("INSERT INTO lab.parts VALUES (?,?,?)", game, entry.getKey(), entry.getValue());
                    hook.accept("PART");
                }
                db.update("""
                        INSERT INTO lab.ready VALUES (?,?,?,1,?) ON CONFLICT(game) DO UPDATE
                        SET revision=excluded.revision,key_id=excluded.key_id,reader=1,
                            source_revision=excluded.source_revision
                        """, game, rev, key, generations.getFirst());
            }
            if (!valid(game, rev) || !stored(game).equals(expected)) throw new IllegalStateException("readback");
            db.update("UPDATE lab.ops SET result='READY',revision=? WHERE op=?", rev, op);
            hook.accept("VERIFIED");
            return "READY";
        });
    }

    // Only digests leave the lab database. The independent register belongs to the test harness.
    public Map<UUID, String> checkpoint(List<UUID> games) {
        var snapshot = new TreeMap<UUID, String>();
        for (UUID game : games) {
            String value = transaction(() -> {
                lock(game);
                return valid(game, digest(game, false)) ? digest(game, true) : null;
            });
            if (value == null) return Map.of();
            snapshot.put(game, value);
        }
        return Map.copyOf(snapshot);
    }

    /** Supplied by the independent recovery plan, before reading any restored rows or delivery. */
    public record Scope(UUID generation, Set<UUID> games) {
        public Scope {
            games = games == null ? Set.of() : Set.copyOf(games);
        }
    }

    public boolean approve(Scope plan, UUID op, UUID generation, String actor,
                           Map<UUID, String> external, boolean failAudit) {
        return transaction(() -> {
            var supplied = external == null ? Map.<UUID, String>of() : new TreeMap<>(external);
            boolean complete = plan != null && generation != null && generation.equals(plan.generation())
                    && !plan.games().isEmpty() && plan.games().equals(supplied.keySet())
                    && supplied.equals(checkpoint(plan.games().stream().sorted().toList()));
            String outcome = !"admin-1".equals(actor) ? "DENIED" : complete ? "APPROVED" : "INCOMPLETE";
            int inserted = db.update("INSERT INTO lab.audit VALUES (?,?,clock_timestamp(),?,?) ON CONFLICT DO NOTHING",
                    op, actor, generation, outcome);
            String root = complete ? HexFormat.of().formatHex(SubmissionFingerprint.hash(
                    mapper.writeValueAsString(supplied))) : null;
            if (inserted == 1 && outcome.equals("APPROVED")) {
                db.update("INSERT INTO lab.approval_root VALUES (?,?)", op, root);
            }
            if (failAudit) throw new IllegalStateException("audit rollback");
            return outcome.equals("APPROVED") && db.queryForObject("""
                    SELECT count(*) FROM lab.audit JOIN lab.approval_root USING(op)
                    WHERE op=? AND generation=? AND actor=? AND result='APPROVED' AND root=?
                    """, Integer.class, op, generation, actor, root) == 1;
        });
    }

    public record Inventory(boolean complete, Set<Integer> keys, Set<Integer> readers) {}

    public Inventory inventory() {
        // A single snapshot includes orphan packets and previously successful operations.
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
        tx.setTimeout(30);
        try {
            return tx.execute(status -> {
                var ids = db.queryForList("""
                        SELECT game FROM lab.ready UNION SELECT game FROM lab.parts
                        UNION SELECT game FROM lab.ops WHERE result='READY'
                        """, UUID.class);
                var keyIds = new HashSet<Integer>();
                var algorithms = new HashSet<Integer>();
                for (UUID id : ids) {
                    if (id == null || !valid(id, digest(id, false))) return unknown();
                    var header = db.queryForMap("SELECT key_id,reader FROM lab.ready WHERE game=?", id);
                    keyIds.add((Integer) header.get("key_id"));
                    algorithms.add((Integer) header.get("reader"));
                }
                return new Inventory(true, Set.copyOf(keyIds), Set.copyOf(algorithms));
            });
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException
                 | IllegalArgumentException | NullPointerException unavailable) {
            return unknown();
        }
    }

    private static Inventory unknown() {
        return new Inventory(false, Set.of(), Set.of());
    }

    public static boolean canRetire(int version, boolean key, List<Inventory> catalogs) {
        return version > 0 && catalogs != null && !catalogs.isEmpty()
                && catalogs.stream().allMatch(c -> c != null && c.complete && c.keys != null && c.readers != null
                && !(key ? c.keys : c.readers).contains(version));
    }
}
