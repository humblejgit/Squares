package cz.humblej.squares.auth;

/** Outcome of an explicit access check, independent of any later game submission. */
public enum RecoveryResult {
    RESTORED, REVOKED, BLOCKED, DELETED, LOGIN_REQUIRED, NOT_REGISTERED,
    UNVERIFIED, STORAGE_ERROR, STALE
}
