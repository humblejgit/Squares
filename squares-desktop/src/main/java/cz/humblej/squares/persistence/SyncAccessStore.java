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

    // A denial from /me may precede the first known player ID of this session.
    private String revocationKey(UUID player, UUID installation) {
        return "revoked." + (player == null ? "current-session" : player) + "." + installation;
    }

    public boolean revoked(UUID player, UUID installation) throws StorageException {
        return contains(revocationKey(player, installation));
    }

    public void revoke(UUID player, UUID installation) throws StorageException {
        set(revocationKey(player, installation), true);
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
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT 1 FROM app_settings WHERE key=?")) {
            statement.setString(1, "sync." + key);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new StorageException(Messages.SYNC_STATE_LOAD_FAILED, e);
        }
    }

    private void set(String key, boolean value) throws StorageException {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(value
                     ? "INSERT OR IGNORE INTO app_settings(key,value) VALUES (?, '1')"
                     : "DELETE FROM app_settings WHERE key=?")) {
            statement.setString(1, "sync." + key);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new StorageException(Messages.SYNC_STATE_SAVE_FAILED, e);
        }
    }
}
