package cz.humblej.squares.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

import cz.humblej.squares.ui.Messages;

/** Durable local safeguards, independent of profile links and outbox state. */
public final class SyncAccessStore {
    private final LocalDatabase database;

    SyncAccessStore(LocalDatabase database) {
        this.database = database;
    }

    // A null player identifies the legacy marker for inspection and cleanup only.
    private String revocationKey(UUID player, UUID installation) {
        return "revoked." + (player == null ? "current-session" : player) + "." + installation;
    }

    public boolean revoked(UUID player, UUID installation) throws StorageException {
        return contains(revocationKey(player, installation));
    }

    public void revoke(UUID player, UUID installation) throws StorageException {
        if (player == null || installation == null) {
            throw new IllegalArgumentException("Revocation requires a player and installation");
        }
        set(revocationKey(player, installation), true);
    }

    /** Unlike legacy cleanup, this requires a present, valid marker in the deleting transaction. */
    public void removeRevocation(UUID player, UUID installation) throws StorageException {
        if (player == null || installation == null) {
            throw new IllegalArgumentException("Revocation requires a player and installation");
        }
        set(revocationKey(player, installation), false, true);
    }

    public void clearUnresolvedRevocation(UUID installation) throws StorageException {
        set(revocationKey(null, installation), false);
    }

    public boolean discardSession() throws StorageException {
        return contains("discard-session");
    }

    public void setDiscardSession(boolean discard) throws StorageException {
        set("discard-session", discard);
    }

    private boolean contains(String key) throws StorageException {
        try (Connection connection = database.open()) {
            return contains(connection, key);
        } catch (SQLException e) {
            throw new StorageException(Messages.SYNC_STATE_LOAD_FAILED, e);
        }
    }

    private boolean contains(Connection connection, String key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT value FROM app_settings WHERE key=?")) {
            statement.setString(1, "sync." + key);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
                if (!"1".equals(rs.getString(1))) {
                    throw new SQLException("Unexpected synchronization setting");
                }
                return true;
            }
        }
    }

    private void set(String key, boolean value) throws StorageException {
        set(key, value, false);
    }

    private void set(String key, boolean value, boolean requirePresent) throws StorageException {
        try (Connection connection = database.open()) {
            connection.setAutoCommit(false);
            try {
                boolean present = contains(connection, key);
                if (requirePresent && !present) {
                    throw new SQLException("Missing revocation");
                }
                if (present != value) {
                    try (PreparedStatement statement = connection.prepareStatement(value
                            ? "INSERT INTO app_settings(key,value) VALUES (?, '1')"
                            : "DELETE FROM app_settings WHERE key=? AND value='1'")) {
                        statement.setString(1, "sync." + key);
                        if (statement.executeUpdate() != 1 || contains(connection, key) != value) {
                            throw new SQLException("Synchronization setting was not saved");
                        }
                    }
                }
                connection.commit();
            } catch (SQLException failure) {
                connection.rollback();
                throw failure;
            }
        } catch (SQLException e) {
            throw new StorageException(Messages.SYNC_STATE_SAVE_FAILED, e);
        }
    }
}
