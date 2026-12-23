package cz.humblej.squares.persistence;

import cz.humblej.squares.auth.GameSubmissionStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Only verified, owned SENT/PENDING_PEER rows enter this schedule. */
final class PeerChecks {
    private static final String STOP = "STOP";
    private static final long WEEK = 7 * 86400L;
    private static final String SELECT = "SELECT DISTINCT o.event_id, o.synced_at, "
            + setting("received") + ", " + setting("check") + ", " + setting("turn")
            + " FROM outbox o " + SqliteGameStore.OWNERS
            + "AND o.state='SENT' AND o.submission_status='PENDING_PEER' "
            + "AND COALESCE(" + setting("eligibility") + ",'') <> 'INELIGIBLE' ";

    private static String setting(String name) {
        return "(SELECT value FROM app_settings WHERE key='outbox." + name
                + ".' || o.event_id || '.' || l.server_player_id)";
    }

    private static Instant after(Instant received, Instant checked) {
        long age = Duration.between(received, checked).getSeconds();
        return checked.plusSeconds(age < 3600 ? 300 : age < 86400 ? 1800 : 21600);
    }

    private static String value(Connection c, String key) throws SQLException {
        try (PreparedStatement read = c.prepareStatement("SELECT value FROM app_settings WHERE key=?")) {
            read.setString(1, key);
            try (ResultSet rs = read.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    static void acknowledged(Connection c, String suffix, GameSubmissionStatus status, Instant now,
                             boolean refresh) throws SQLException {
        String key = "outbox.check." + suffix;
        String turn = "outbox.turn." + suffix;
        if (!"PENDING_PEER".equals(status.submissionStatus())) {
            if (!refresh) {
                return;
            }
            try (PreparedStatement clear = c.prepareStatement("DELETE FROM app_settings WHERE key IN (?,?)")) {
                clear.setString(1, key);
                clear.setString(2, turn);
                clear.executeUpdate();
            }
            return;
        }
        Instant received = parse(value(c, "outbox.received." + suffix));
        // A replayed PUT is itself a fresh observation, even if the receipt is old.
        Instant next = status.created() && !received.isAfter(now)
                ? received.plusSeconds(300) : after(received, now);
        boolean stopped = STOP.equals(value(c, key)) || !now.isBefore(received.plusSeconds(WEEK));
        SqliteGameStore.putSetting(c, key, stopped ? STOP : next.toString());
        if (refresh) {
            String position = value(c, turn);
            if (position != null && position.endsWith("!")) {
                SqliteGameStore.putSetting(c, turn, position.substring(0, position.length() - 1));
            }
        }
    }

    private static Instant parse(String text) throws SQLException {
        try {
            Instant time = Instant.parse(text);
            time.toEpochMilli();
            return time;
        } catch (java.time.DateTimeException | ArithmeticException e) {
            throw new SQLException("Invalid peer schedule", e);
        }
    }

    private static final class Peer {
        final UUID id;
        final Instant due;
        final long order;
        final boolean interrupted;
        final boolean manualOnly;
        final boolean expiresBeforeNext;

        Peer(ResultSet rs, Instant now) throws SQLException {
            id = UUID.fromString(rs.getString(1));
            long synced = rs.getLong(2);
            String first = rs.getString(3);
            String check = rs.getString(4);
            String turn = rs.getString(5);
            interrupted = turn != null && turn.endsWith("!");
            order = turn == null ? synced : Long.parseLong(interrupted ? turn.substring(0, turn.length() - 1) : turn);
            Instant received = first == null ? null : parse(first);
            Instant end = received == null ? null : received.plusSeconds(WEEK);
            manualOnly = STOP.equals(check) || (end != null && !now.isBefore(end));
            if (manualOnly || received == null) {
                due = Instant.EPOCH;
            } else {
                due = check == null ? after(received, Instant.ofEpochMilli(synced)) : parse(check);
            }
            expiresBeforeNext = end != null && !due.isBefore(end);
        }
    }

    private final List<Peer> peers = new ArrayList<>();
    long active;
    long expired;
    Instant next;

    PeerChecks(Connection c, UUID player, Instant now, UUID only) throws SQLException {
        List<UUID> stop = new ArrayList<>();
        try (PreparedStatement query = c.prepareStatement(SELECT + (only == null ? "" : "AND o.event_id=?"))) {
            query.setString(1, player.toString());
            if (only != null) {
                query.setString(2, only.toString());
            }
            try (ResultSet rs = query.executeQuery()) {
                while (rs.next()) {
                    Peer peer = new Peer(rs, now);
                    peers.add(peer);
                    if (peer.manualOnly) {
                        expired++;
                        if (!STOP.equals(rs.getString(4))) {
                            stop.add(peer.id);
                        }
                    } else {
                        active++;
                        // Failed checks may join a later pass but never wake themselves in a loop.
                        if ((!peer.interrupted || peer.due.isAfter(now)) && !peer.expiresBeforeNext
                                && (next == null || peer.due.isBefore(next))) {
                            next = peer.due;
                        }
                    }
                }
            }
        }
        for (UUID id : stop) {
            SqliteGameStore.putSetting(c, "outbox.check." + id + "." + player, STOP);
        }
    }

    List<UUID> batch(Instant now, boolean manual, Set<UUID> submitted, int limit) {
        Comparator<Peer> byOrder = Comparator.comparingLong(p -> p.order);
        // A failed GET leaves due unchanged. Rotate interrupted peers by attempt instead.
        Comparator<Peer> automatic = Comparator.comparing((Peer p) -> p.interrupted)
                .thenComparing(p -> p.interrupted ? Instant.EPOCH : p.due).thenComparing(byOrder);
        peers.sort((manual ? byOrder : automatic).thenComparing(p -> p.id.toString()));
        List<UUID> ids = new ArrayList<>();
        for (Peer peer : peers) {
            if (ids.size() >= limit) {
                break;
            }
            if (!submitted.contains(peer.id) && (manual || (!peer.manualOnly && !peer.due.isAfter(now)))) {
                ids.add(peer.id);
            }
        }
        return ids;
    }

    // Reserve a position before HTTP so a failing or interrupted item also rotates.
    // The logical millisecond breaks ties across restarts and repeated clicks with a fixed clock.
    boolean begin(Connection c, UUID player, Instant now, boolean manual) throws SQLException {
        if (peers.isEmpty()) {
            return false;
        }
        Peer peer = peers.get(0);
        if (!manual && (peer.manualOnly || peer.due.isAfter(now))) {
            return false;
        }
        try (PreparedStatement reserve = c.prepareStatement(
                "INSERT OR REPLACE INTO app_settings(key,value) SELECT ?, "
                + "max(?,COALESCE(max(CAST(value AS INTEGER)),0)+1, "
                + "COALESCE((SELECT max(o.synced_at) FROM outbox o " + SqliteGameStore.OWNERS
                + "AND o.state='SENT' AND o.submission_status='PENDING_PEER'),0)+1) || '!' "
                + "FROM app_settings WHERE key LIKE 'outbox.turn.%.' || ?")) {
            reserve.setString(1, "outbox.turn." + peer.id + "." + player);
            reserve.setLong(2, now.toEpochMilli() + 1);
            reserve.setString(3, player.toString());
            reserve.setString(4, player.toString());
            if (reserve.executeUpdate() != 1) {
                throw new SQLException("Cannot reserve peer check");
            }
        }
        return true;
    }
}
