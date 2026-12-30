package cz.humblej.squares.server.leaderboard;

import java.util.Locale;

import org.springframework.context.MessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import cz.humblej.squares.server.ServerMessageKeys;

@RestControllerAdvice(assignableTypes = LeaderboardController.class)
class LeaderboardExceptionHandler {
    private final MessageSource messages;

    LeaderboardExceptionHandler(MessageSource messages) {
        this.messages = messages;
    }

    @ExceptionHandler({jakarta.validation.ConstraintViolationException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<ProblemDetail> invalidLimit(Locale locale) {
        var problem = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        problem.setTitle(messages.getMessage("identity.api.invalid-request.title", null, locale));
        problem.setProperty("code", "validation-failed");
        return ResponseEntity.badRequest().contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(IncompleteLeaderboardException.class)
    ResponseEntity<ProblemDetail> incomplete(Locale locale) {
        var problem = ProblemDetail.forStatus(HttpStatus.SERVICE_UNAVAILABLE);
        problem.setTitle(messages.getMessage("squares.api.leaderboard.unavailable.title", null, locale));
        problem.setProperty("code", "leaderboard-unavailable");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }

    @ExceptionHandler(InvalidLeaderboardCursorException.class)
    ResponseEntity<ProblemDetail> invalidCursor(
            InvalidLeaderboardCursorException exception, Locale locale) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.BAD_REQUEST,
                messages.getMessage(
                        ServerMessageKeys.LEADERBOARD_INVALID_CURSOR_DETAIL, null, locale));
        problem.setTitle(messages.getMessage(
                ServerMessageKeys.LEADERBOARD_INVALID_CURSOR_TITLE, null, locale));
        problem.setProperty("code", "invalid-leaderboard-cursor");
        return ResponseEntity.badRequest().contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }
}
