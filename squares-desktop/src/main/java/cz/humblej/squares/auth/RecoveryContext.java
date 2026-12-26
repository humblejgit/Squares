package cz.humblej.squares.auth;

import java.util.UUID;

/** A single confirmation for one verified player, installation and login. */
public final class RecoveryContext {
    private final UUID playerId;
    private final UUID installationId;
    private final Object session;

    RecoveryContext(UUID playerId, UUID installationId, Object session) {
        this.playerId = playerId;
        this.installationId = installationId;
        this.session = session;
    }

    public UUID playerId() {
        return playerId;
    }

    public UUID installationId() {
        return installationId;
    }

    boolean matches(UUID player, UUID installation, Object login) {
        return playerId.equals(player) && installationId.equals(installation) && session == login;
    }
}
