package cz.humblej.squares.auth;

import java.util.UUID;

public final class OnlineAccount {
    private final Object session;
    private final String accountStatus;
    private final UUID playerId;
    private final boolean onboardingRequired;
    private final OnlinePlayer player;

    OnlineAccount(String accountStatus, UUID playerId,
                  boolean onboardingRequired, OnlinePlayer player, Object session) {
        this.session = session;
        this.accountStatus = accountStatus;
        this.playerId = playerId;
        this.onboardingRequired = onboardingRequired;
        this.player = player;
    }

    public boolean belongsTo(Object identity) {
        return session == identity;
    }

    public String accountStatus() {
        return accountStatus;
    }

    public boolean onboardingRequired() {
        return onboardingRequired;
    }

    public UUID playerId() {
        return playerId;
    }

    public OnlinePlayer player() {
        return player;
    }
}
