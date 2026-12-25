package cz.humblej.identity.server;

import java.util.UUID;

public record InstallationVerification(UUID playerId, UUID installationId, String status) {}
