package cz.humblej.squares.server.submission;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

import org.springframework.jdbc.core.PreparedStatementCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal only. Process synchronously on the calling thread, never as a deferred authorization. */
@Service
final class LockedGameHistory {
    enum Failure { INVALID_REVISION, MISSING_REVISION, STALE, EMPTY, UNSUPPORTED_TRANSACTION, PROCESSING }

    static final class Rejected extends RuntimeException {
        final Failure reason;

        Rejected(Failure reason) {
            super(reason.name());
            this.reason = reason;
        }
    }

    record Game(UUID gameId, String canonicalPayload, byte[] canonicalPayloadHash, String verificationStatus,
                boolean ranked, Instant startedAt, Instant finishedAt, Instant createdAt, Instant updatedAt) {
        Game { canonicalPayloadHash = canonicalPayloadHash.clone(); }
        @Override public byte[] canonicalPayloadHash() { return canonicalPayloadHash.clone(); }
        @Override public String toString() { return "Game[redacted]"; }
    }

    record Submission(UUID submissionId, UUID gameId, UUID submittedByAccountId, UUID submittedByPlayerId,
                      UUID installationId, String payload, byte[] payloadHash, String status,
                      Instant receivedAt, Instant updatedAt) {
        Submission { payloadHash = payloadHash.clone(); }
        @Override public byte[] payloadHash() { return payloadHash.clone(); }
        @Override public String toString() { return "Submission[redacted]"; }
    }

    record Seat(UUID gameId, String seat, UUID playerId, String playerType, String displayNameSnapshot,
                int score, int thinkingSeconds, String outcome) {
        @Override public String toString() { return "Seat[redacted]"; }
    }

    record Receipt(UUID gameId, UUID submittedByAccountId, UUID submittedByPlayerId, UUID installationId,
                   String submittedBySeat, boolean network, Instant finishedAt, Instant receivedAt,
                   byte[] payloadHash, byte[] semanticPayloadHash) {
        Receipt {
            payloadHash = payloadHash.clone();
            semanticPayloadHash = semanticPayloadHash.clone();
        }
        @Override public byte[] payloadHash() { return payloadHash.clone(); }
        @Override public byte[] semanticPayloadHash() { return semanticPayloadHash.clone(); }
        @Override public String toString() { return "Receipt[redacted]"; }
    }

    record Source(UUID gameId, long revision, List<Game> games, List<Submission> submissions,
                  List<Seat> seats, List<Receipt> receipts) {
        Source {
            games = List.copyOf(games);
            submissions = List.copyOf(submissions);
            seats = List.copyOf(seats);
            receipts = List.copyOf(receipts);
        }
        @Override public String toString() { return "Source[redacted]"; }
    }

    private final JdbcTemplate db;
    private final GameSubmissionRepository repository;
    private final TransactionTemplate transaction;

    LockedGameHistory(JdbcTemplate db, GameSubmissionRepository repository, PlatformTransactionManager manager) {
        this.db = db;
        this.repository = repository;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    void process(UUID id, long expected, Consumer<Source> action) {
        Objects.requireNonNull(id);
        Objects.requireNonNull(action);
        if (expected <= 0) throw new Rejected(Failure.INVALID_REVISION);
        transaction.executeWithoutResult(status -> {
            // REQUIRED can join an outer transaction. Its actual isolation wins over the template.
            Boolean bound = db.execute(connection -> {
                if (!TransactionSynchronizationManager.isActualTransactionActive()
                        || !DataSourceUtils.isConnectionTransactional(connection, db.getDataSource())
                        || connection.getAutoCommit()) {
                    throw new Rejected(Failure.UNSUPPORTED_TRANSACTION);
                }
                return connection.prepareStatement("SHOW transaction_isolation");
            }, (PreparedStatementCallback<Boolean>) statement -> {
                try (var rows = statement.executeQuery()) {
                    return rows.next() && "read committed".equals(rows.getString(1));
                }
            });
            if (!Boolean.TRUE.equals(bound)) {
                throw new Rejected(Failure.UNSUPPORTED_TRANSACTION);
            }
            repository.lockGame(id);
            // Separate statement: the lock query may have waited behind a committing PUT.
            var versions = db.queryForList("SELECT revision FROM game_history_revisions WHERE game_id=?", Long.class, id);
            if (versions.isEmpty()) throw new Rejected(Failure.MISSING_REVISION);
            Long revision = versions.getFirst();
            if (revision == null || revision <= 0) throw new Rejected(Failure.INVALID_REVISION);
            if (revision != expected) throw new Rejected(Failure.STALE);
            Source source = load(id, revision);
            if (source.games.isEmpty() && source.submissions.isEmpty()
                    && source.seats.isEmpty() && source.receipts.isEmpty()) throw new Rejected(Failure.EMPTY);
            try {
                action.accept(source);
            } catch (RuntimeException failure) {
                status.setRollbackOnly();
                // Do not propagate arbitrary payload-bearing processor messages or causes.
                throw new Rejected(Failure.PROCESSING);
            }
        });
    }

    private Source load(UUID id, long revision) {
        var games = db.query("""
                SELECT game_id, canonical_payload::text, canonical_payload_hash, verification_status,
                       ranked, started_at, finished_at, created_at, updated_at FROM games WHERE game_id=?
                """, (r, i) -> new Game(r.getObject(1, UUID.class), r.getString(2), r.getBytes(3), r.getString(4),
                r.getBoolean(5), r.getTimestamp(6).toInstant(), r.getTimestamp(7).toInstant(),
                r.getTimestamp(8).toInstant(), r.getTimestamp(9).toInstant()), id);
        var submissions = db.query("""
                SELECT submission_id, game_id, submitted_by_account_id, submitted_by_player_id, installation_id,
                       payload::text, payload_hash, status, received_at, updated_at
                FROM game_submissions WHERE game_id=? ORDER BY submission_id
                """, (r, i) -> new Submission(r.getObject(1, UUID.class), r.getObject(2, UUID.class),
                r.getObject(3, UUID.class), r.getObject(4, UUID.class), r.getObject(5, UUID.class),
                r.getString(6), r.getBytes(7), r.getString(8), r.getTimestamp(9).toInstant(),
                r.getTimestamp(10).toInstant()), id);
        var seats = db.query("""
                SELECT game_id, seat, player_id, player_type, display_name_snapshot, score, thinking_seconds, outcome
                FROM game_players WHERE game_id=? ORDER BY seat COLLATE "C"
                """, (r, i) -> new Seat(r.getObject(1, UUID.class), r.getString(2), r.getObject(3, UUID.class),
                r.getString(4), r.getString(5), r.getInt(6), r.getInt(7), r.getString(8)), id);
        var receipts = db.query("""
                SELECT game_id, submitted_by_account_id, submitted_by_player_id, installation_id, submitted_by_seat,
                       network, finished_at, received_at, payload_hash, semantic_payload_hash
                FROM unscored_game_submissions WHERE game_id=? ORDER BY submitted_by_player_id
                """, (r, i) -> new Receipt(r.getObject(1, UUID.class), r.getObject(2, UUID.class),
                r.getObject(3, UUID.class), r.getObject(4, UUID.class), r.getString(5), r.getBoolean(6),
                r.getTimestamp(7).toInstant(), r.getTimestamp(8).toInstant(), r.getBytes(9), r.getBytes(10)), id);
        return new Source(id, revision, games, submissions, seats, receipts);
    }
}
