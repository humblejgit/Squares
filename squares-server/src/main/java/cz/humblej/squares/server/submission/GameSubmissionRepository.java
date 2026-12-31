package cz.humblej.squares.server.submission;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import cz.humblej.identity.server.ResolvedIdentity;

@Repository
class GameSubmissionRepository {
    private final JdbcTemplate jdbc;

    GameSubmissionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // Called under lockGame, before the first write. A receipt can predate the games row.
    boolean hasHistory(UUID gameId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM games WHERE game_id = ?)
                    OR EXISTS (SELECT FROM unscored_game_submissions WHERE game_id = ?)
                    OR EXISTS (SELECT FROM game_submissions WHERE game_id = ?)
                    OR EXISTS (SELECT FROM game_players WHERE game_id = ?)
                """, Boolean.class, gameId, gameId, gameId, gameId));
    }

    void advanceHistory(UUID gameId, boolean existingHistory) {
        int changed = existingHistory
                ? jdbc.update("""
                        UPDATE game_history_revisions SET revision = revision + 1
                        WHERE game_id = ? AND revision < 9223372036854775807
                        """, gameId)
                : jdbc.update("""
                        INSERT INTO game_history_revisions (game_id, revision) VALUES (?, 1)
                        ON CONFLICT (game_id) DO NOTHING
                        """, gameId);
        if (changed != 1) {
            throw new InconsistentSubmissionException();
        }
    }

    void lockGame(UUID gameId) {
        long lockKey = gameId.getMostSignificantBits() ^ gameId.getLeastSignificantBits();
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)", Object.class, lockKey);
    }

    // One snapshot for GET. Include mismatched rows on either side of the owner pair
    // so a corrupt receipt cannot be mistaken for an unused game/player key.
    Optional<SubmissionRecord> find(UUID gameId, ResolvedIdentity owner) {
        List<SubmissionRecord> rows = jdbc.query("""
                SELECT s.submitted_by_account_id, s.submitted_by_player_id, s.payload_hash,
                       NULL::bytea AS semantic_hash, s.status, s.received_at, s.updated_at,
                       g.verification_status, g.ranked
                FROM game_submissions s LEFT JOIN games g USING (game_id)
                WHERE s.game_id=? AND (s.submitted_by_player_id=? OR s.submitted_by_account_id=?)
                UNION ALL
                SELECT submitted_by_account_id, submitted_by_player_id, payload_hash, semantic_payload_hash,
                       'ACCEPTED', received_at, received_at, 'UNVERIFIED', false
                FROM unscored_game_submissions
                WHERE game_id=? AND (submitted_by_player_id=? OR submitted_by_account_id=?)
                """, (result, row) -> {
                    if (row != 0 || !owner.accountId().equals(result.getObject("submitted_by_account_id"))
                            || !owner.playerId().equals(result.getObject("submitted_by_player_id"))
                            || result.getString("verification_status") == null) {
                        throw new InconsistentSubmissionException();
                    }
                    return new SubmissionRecord(gameId, owner.playerId(), result.getBytes("payload_hash"),
                            result.getBytes("semantic_hash"), result.getString("status"),
                            result.getTimestamp("received_at").toInstant(),
                            result.getTimestamp("updated_at").toInstant(),
                            result.getString("verification_status"), result.getBoolean("ranked"));
                }, gameId, owner.playerId(), owner.accountId(), gameId, owner.playerId(), owner.accountId());
        return rows.stream().findFirst();
    }

    boolean blockedAt(UUID account, Instant finish) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM account_blocks
                    WHERE account_id=? AND effective_period @> ?::timestamptz)
                """, Boolean.class, account, Timestamp.from(finish)));
    }

    void insertUnscored(UUID game, ResolvedIdentity owner, UUID installation, String seat, boolean network,
                        Instant finish, Instant received, byte[] payloadHash, byte[] semanticHash) {
        jdbc.update("""
                INSERT INTO unscored_game_submissions
                    (game_id, submitted_by_account_id, submitted_by_player_id, installation_id,
                     submitted_by_seat, network, finished_at, received_at, payload_hash, semantic_payload_hash)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, game, owner.accountId(), owner.playerId(), installation, seat, network,
                Timestamp.from(finish), Timestamp.from(received), payloadHash, semanticHash);
    }

    Optional<byte[]> findCanonicalHash(UUID gameId) {
        List<byte[]> rows = jdbc.query(
                "SELECT canonical_payload_hash FROM games WHERE game_id = ?",
                (result, row) -> result.getBytes(1), gameId);
        return rows.stream().findFirst().map(value -> Arrays.copyOf(value, value.length));
    }

    // Older clients rebuild requests on retry. Keep the original JSON and its
    // audit hash, but ignore build metadata when the hashes differ.
    boolean sameSubmissionData(UUID gameId, UUID playerId, String payload) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT (payload - 'coreVersion') = (CAST(? AS jsonb) - 'coreVersion')
                FROM game_submissions
                WHERE game_id = ? AND submitted_by_player_id = ?
                """, Boolean.class, payload, gameId, playerId));
    }

    boolean sameCanonicalData(UUID gameId, String canonicalPayload) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT (canonical_payload - 'coreVersion') = (CAST(? AS jsonb) - 'coreVersion')
                FROM games WHERE game_id = ?
                """, Boolean.class, canonicalPayload, gameId));
    }

    void insertGame(UUID gameId, String canonicalPayload, byte[] canonicalHash,
                    String verificationStatus, Instant startedAt, Instant finishedAt,
                    Instant now) {
        jdbc.update("""
                INSERT INTO games (
                    game_id, canonical_payload, canonical_payload_hash,
                    verification_status, ranked, started_at, finished_at,
                    created_at, updated_at
                ) VALUES (?, CAST(? AS jsonb), ?, ?, false, ?, ?, ?, ?)
                """, gameId, canonicalPayload, canonicalHash, verificationStatus,
                Timestamp.from(startedAt), Timestamp.from(finishedAt),
                Timestamp.from(now), Timestamp.from(now));
    }

    void insertGamePlayer(UUID gameId, SubmittedPlayerRequest player, Instant now) {
        jdbc.update("""
                INSERT INTO game_players (
                    game_id, seat, player_id, player_type, display_name_snapshot,
                    score, thinking_seconds, outcome
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (game_id, seat) DO UPDATE
                SET player_id = EXCLUDED.player_id
                WHERE game_players.player_type = 'PROFILE'
                  AND game_players.player_id IS NULL AND EXCLUDED.player_id IS NOT NULL
                """, gameId, player.seat().name(), player.playerId(), player.playerType().name(),
                player.displayNameSnapshot().trim(), player.score(),
                player.thinkingSeconds(), player.outcome().name());
    }

    void insertSubmission(UUID gameId, UUID accountId, UUID playerId,
                          UUID installationId, String payload, byte[] payloadHash,
                          String status, Instant now) {
        jdbc.update("""
                INSERT INTO game_submissions (
                    submission_id, game_id, submitted_by_account_id,
                    submitted_by_player_id, installation_id, payload,
                    payload_hash, status, received_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?)
                """, UUID.randomUUID(), gameId, accountId, playerId, installationId,
                payload, payloadHash, status, Timestamp.from(now), Timestamp.from(now));
    }

    int countOtherSubmissions(UUID gameId, UUID playerId) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM game_submissions
                WHERE game_id = ? AND submitted_by_player_id <> ?
                """, Integer.class, gameId, playerId);
        return count == null ? 0 : count;
    }

    Optional<String> findOtherSubmittedSeat(UUID gameId, UUID playerId) {
        List<String> seats = jdbc.query("""
                SELECT payload ->> 'submittedBySeat'
                FROM game_submissions
                WHERE game_id = ? AND submitted_by_player_id <> ?
                ORDER BY received_at
                """, (result, row) -> result.getString(1), gameId, playerId);
        return seats.stream().findFirst();
    }

    void updateGameAndSubmissions(UUID gameId, String submissionStatus,
                                  String verificationStatus, Instant now) {
        jdbc.update("""
                UPDATE games SET verification_status = ?, updated_at = ?
                WHERE game_id = ?
                """, verificationStatus, Timestamp.from(now), gameId);
        jdbc.update("""
                UPDATE game_submissions SET status = ?, updated_at = ?
                WHERE game_id = ?
                """, submissionStatus, Timestamp.from(now), gameId);
    }
}
