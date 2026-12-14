package cz.humblej.squares.persistence;

import java.util.UUID;

import cz.humblej.squares.model.PlayerResult;

public final class OutboxEvent {
    private final UUID eventId;
    private final String payload;
    private final PlayerResult.Seat submittedBySeat;
    private final int attempts;
    private final String coreVersion;

    public OutboxEvent(UUID eventId, String payload,
                       PlayerResult.Seat submittedBySeat, int attempts, String coreVersion) {
        this.eventId = eventId;
        this.payload = payload;
        this.submittedBySeat = submittedBySeat;
        this.attempts = attempts;
        this.coreVersion = coreVersion;
    }

    public UUID eventId() { return eventId; }
    public String payload() { return payload; }
    public PlayerResult.Seat submittedBySeat() { return submittedBySeat; }
    public String coreVersion() { return coreVersion; }
    public int attempts() { return attempts; }
}
