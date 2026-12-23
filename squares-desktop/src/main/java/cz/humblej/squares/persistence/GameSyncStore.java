package cz.humblej.squares.persistence;

import java.time.Instant;
import java.util.UUID;
import java.util.List;
import java.util.Set;
import java.util.Collections;

import cz.humblej.squares.auth.GameSubmissionStatus;

public interface GameSyncStore {
    void recoverInterruptedSync() throws StorageException;

    default void recoverInterruptedSync(UUID playerId) throws StorageException {
        recoverInterruptedSync();
    }

    enum TimeIssue { DEFERRED, CLOCK_SKEW }

    default OutboxEvent claimNext(UUID playerId, Instant now, boolean includeDeferred)
            throws StorageException {
        return claimNext(playerId, now, includeDeferred, Collections.emptySet());
    }

    OutboxEvent claimNext(UUID playerId, Instant now, boolean includeDeferred, Set<UUID> attempted)
            throws StorageException;

    void markSent(UUID playerId, UUID eventId, GameSubmissionStatus status, Instant syncedAt, boolean refresh)
            throws StorageException;

    void markRetry(UUID playerId, UUID eventId, String error, Instant nextAttemptAt, TimeIssue issue)
            throws StorageException;

    void markDead(UUID playerId, UUID eventId, String error) throws StorageException;

    List<UUID> peerBatch(UUID playerId, Instant now, boolean manual, Set<UUID> submitted, int limit)
            throws StorageException;

    boolean beginPeerCheck(UUID playerId, UUID id, Instant now, boolean manual) throws StorageException;

    SyncSummary summary(UUID playerId) throws StorageException;

    default SyncSummary summary(UUID playerId, Instant now) throws StorageException {
        return summary(playerId);
    }
}
