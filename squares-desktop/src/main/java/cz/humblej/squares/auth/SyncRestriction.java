package cz.humblej.squares.auth;

import cz.humblej.identity.client.AuthenticationException;
import cz.humblej.squares.ui.Messages;

/** Local sync decisions. Only from() interprets HTTP 403 problem codes. */
public enum SyncRestriction {
    BLOCKED("account-blocked"),
    DELETED("account-deleted"),
    REVOKED("installation-revoked"),
    UNREGISTERED("installation-not-registered"),
    INVALID_ACCOUNT(null),
    FORBIDDEN(null);

    private final String code;

    SyncRestriction(String code) {
        this.code = code;
    }

    public static SyncRestriction from(AuthenticationException failure) {
        if (failure.httpStatus() != 403) {
            return null;
        }
        for (SyncRestriction restriction : values()) {
            if (restriction.code != null && restriction.code.equals(failure.problemCode())) {
                return restriction;
            }
        }
        return FORBIDDEN;
    }

    public String message() {
        return Messages.text("SYNC_" + name());
    }

    public AuthenticationException failure() {
        return new AuthenticationException(message(), null, false, 403, code);
    }
}
