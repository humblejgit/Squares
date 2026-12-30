package cz.humblej.squares.server.leaderboard;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class LeaderboardRepository {
    // A single statement gives the completeness check and the result one snapshot.
    // The left join preserves the check even for an empty page or a missing owner.
    private static final String QUERY = """
            WITH guard AS (
                SELECT EXISTS (
                    SELECT 1 FROM public.accounts u
                    JOIN public.player_identities i USING (account_id)
                    JOIN public.casual_leaderboard l USING (player_id)
                    WHERE u.status = 'DELETED' AND NOT EXISTS (
                        SELECT 1 FROM public.removal_aliases a
                        WHERE a.account_id = u.account_id AND a.player_id = i.player_id
                    )
                ) AS incomplete
            )
            SELECT guard.incomplete, page.*
            FROM guard LEFT JOIN (
                SELECT row_no, rank_from, rank_to, player_id, handle, display_name, revision,
                       created_at, games, wins, draws, losses, total_score
                FROM public.casual_public_standings
                %s
            ) page ON NOT guard.incomplete
            ORDER BY page.row_no
            """;

    private final JdbcTemplate jdbc;

    LeaderboardRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<LeaderboardRow> findCasualPage(long afterRank, int limit) {
        return read("WHERE row_no > ? ORDER BY row_no LIMIT ?", afterRank, limit);
    }

    Optional<LeaderboardRow> findCasualPlayer(UUID playerId) {
        return read("WHERE player_id = ?", playerId).stream().findFirst();
    }

    private List<LeaderboardRow> read(String clause, Object... parameters) {
        return jdbc.query(QUERY.formatted(clause), result -> {
            var rows = new java.util.ArrayList<LeaderboardRow>();
            while (result.next()) {
                if (result.getBoolean("incomplete")) throw new IncompleteLeaderboardException();
                if (result.getObject("row_no") != null) rows.add(row(result));
            }
            return rows;
        }, parameters);
    }

    private LeaderboardRow row(java.sql.ResultSet result) throws java.sql.SQLException {
        return new LeaderboardRow(
                result.getLong("row_no"),
                result.getLong("rank_from"),
                result.getLong("rank_to"),
                result.getObject("player_id", UUID.class),
                result.getString("handle"),
                result.getString("display_name"),
                result.getLong("revision"),
                result.getTimestamp("created_at").toInstant(),
                result.getLong("games"),
                result.getLong("wins"),
                result.getLong("draws"),
                result.getLong("losses"),
                result.getLong("total_score"));
    }
}
