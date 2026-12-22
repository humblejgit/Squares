package cz.humblej.squares.server.submission;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Frozen own-request format. Never sort players or use the peer comparison projection. */
final class SubmissionFingerprint {
    private SubmissionFingerprint() {}

    static byte[] semantic(PutGameSubmissionRequest r) {
        MessageDigest digest = sha256();
        // Fixed field order, independent of JSON formatting. Instant.toString preserves nanoseconds.
        append(digest, r.rulesVersion(), r.mode(), r.finishReason(), r.startedAt(), r.finishedAt(),
                r.rows(), r.columns(), r.thinkingTimeLimitSeconds(), r.totalSeconds(),
                r.randomInitialEdges(), r.cpuDifficulty(), r.submittedBySeat(), r.players().size());
        for (var p : r.players()) {
            append(digest, p.seat(), p.playerType(), p.playerId(), p.displayNameSnapshot(),
                    p.score(), p.thinkingSeconds(), p.outcome());
        }
        return digest.digest();
    }

    private static void append(MessageDigest digest, Object... fields) {
        for (Object field : fields) {
            String text = field instanceof Enum<?> value ? value.name() : String.valueOf(field);
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(4).putInt(field == null ? -1 : bytes.length).array());
            if (field != null) {
                digest.update(bytes);
            }
        }
    }

    static byte[] hash(String json) {
        return sha256().digest(json.getBytes(StandardCharsets.UTF_8));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
