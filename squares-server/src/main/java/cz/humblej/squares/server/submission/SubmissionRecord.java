package cz.humblej.squares.server.submission;

import java.time.Instant;
import java.util.UUID;

record SubmissionRecord(
        UUID gameId,
        UUID playerId,
        byte[] payloadHash,
        byte[] semanticHash,
        String status,
        Instant receivedAt,
        Instant updatedAt,
        String verificationStatus,
        boolean ranked) {

    SubmissionMutation result(boolean created) {
        return new SubmissionMutation(new GameSubmissionStatusResponse(
                gameId, status, verificationStatus, ranked, receivedAt, updatedAt), created, semanticHash == null);
    }
}
