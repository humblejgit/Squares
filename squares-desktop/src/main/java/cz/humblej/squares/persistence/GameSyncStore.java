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

    List<UUID> findPendingPeerSubmissions(UUID playerId, int limit)
            throws StorageException;

    SyncSummary summary(UUID playerId) throws StorageException;
}
