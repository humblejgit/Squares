package cz.humblej.squares.server.submission;

import java.time.Duration;

final class FutureSubmissionException extends RuntimeException {
    private final Duration ahead;

    FutureSubmissionException(Duration ahead) {
        this.ahead = ahead;
    }

    boolean deferred() {
        return ahead.compareTo(Duration.ofMinutes(5)) <= 0;
    }

    long retrySeconds() {
        return ahead.getSeconds() + (ahead.getNano() == 0 ? 0 : 1);
    }
}
