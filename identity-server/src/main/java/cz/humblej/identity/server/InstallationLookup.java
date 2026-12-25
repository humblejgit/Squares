package cz.humblej.identity.server;

import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class InstallationLookup {
    private static final Pattern UUID_PATH = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private final JdbcTemplate jdbc;

    InstallationLookup(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static final class InvalidId extends RuntimeException {}
    static final class NotRegistered extends RuntimeException {}

    // One snapshot, including the V5 consistency checks for ACTIVE. Never provision or expire here.
    @Transactional(readOnly = true)
    public InstallationVerification verify(Jwt jwt, String pathId) {
        if (!UUID_PATH.matcher(pathId).matches()) {
            throw new InvalidId();
        }
        var rows = jdbc.query("""
                SELECT a.status, p.player_id, i.installation_id, i.revoked_at IS NOT NULL AS revoked,
                       EXISTS (SELECT FROM account_blocks b WHERE b.account_id = a.account_id
                               AND (b.unblocked_at IS NULL OR b.unblocked_at > statement_timestamp())) AS inconsistent
                FROM account_identities id
                JOIN accounts a USING (account_id)
                LEFT JOIN installations i ON i.account_id = a.account_id AND i.installation_id = ?
                LEFT JOIN player_identities p ON p.account_id = a.account_id
                WHERE id.issuer = ? AND id.subject = ?
                """, (rs, row) -> new Snapshot(rs.getString("status"), rs.getObject("player_id", UUID.class),
                rs.getObject("installation_id", UUID.class), rs.getBoolean("revoked"), rs.getBoolean("inconsistent")),
                UUID.fromString(pathId), jwt.getIssuer().toString(), jwt.getSubject());
        if (rows.isEmpty()) {
            throw new NotRegistered();
        }
        Snapshot state = rows.getFirst();
        if (!"ACTIVE".equals(state.status())) {
            throw AccountAccessException.forStatus(state.status());
        }
        if (state.inconsistent()) {
            throw AccountAccessException.forStatus(null);
        }
        if (state.installation() == null) {
            throw new NotRegistered();
        }
        if (state.revoked()) {
            throw AccountAccessException.installationRevoked();
        }
        if (rows.size() != 1 || state.player() == null) {
            throw AccountAccessException.forStatus(null);
        }
        return new InstallationVerification(state.player(), state.installation(), "ALLOWED");
    }

    private record Snapshot(String status, UUID player, UUID installation, boolean revoked, boolean inconsistent) {}
}
