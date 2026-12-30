package cz.humblej.squares.server.leaderboard;

import java.time.Instant;
import java.util.UUID;

import cz.humblej.squares.server.identity.PublicPlayerResponse;

record LeaderboardRow(
        long rank,
        long rankFrom,
        long rankTo,
        UUID playerId,
        String handle,
        String displayName,
        long revision,
        Instant createdAt,
        long games,
        long wins,
        long draws,
        long losses,
        long totalScore) {
    LeaderboardRow {
        if (rankFrom < 1 || rankFrom > rank || rank > rankTo) {
            throw new IllegalStateException("Invalid leaderboard range");
        }
    }

    LeaderboardEntryResponse response(boolean ranges) {
        return new LeaderboardEntryResponse(
                rank, ranges ? rankFrom : null, ranges ? rankTo : null,
                new PublicPlayerResponse(
                        playerId, handle, displayName, revision, createdAt),
                StatisticsResponse.of(games, wins, draws, losses, totalScore),
                null);
    }
}
