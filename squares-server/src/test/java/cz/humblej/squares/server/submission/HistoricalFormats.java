package cz.humblej.squares.server.submission;

import java.util.UUID;
import cz.humblej.squares.server.submission.VersionedHistory.Binding;
import cz.humblej.squares.server.submission.VersionedHistory.Decision;
import cz.humblej.squares.server.submission.VersionedHistory.Result;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static cz.humblej.squares.server.submission.HistoryComparison.Path.*;

public final class HistoricalFormats {
    private final JdbcTemplate db;
    private final ObjectMapper mapper;

    public HistoricalFormats(JdbcTemplate db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    public void measure(UUID game, UUID owner, PutGameSubmissionRequest dto, boolean peer) {
        String table = peer ? "games" : "game_submissions";
        String field = peer ? "canonical_payload" : "payload";
        var repo = new GameSubmissionRepository(db);
        var path = peer ? PEER : OWN;
        String json = db.queryForObject("SELECT " + field + "::text FROM " + table + " WHERE game_id=?",
                String.class, game);
        var old = new HistoryComparison(mapper);
        String incoming = peer ? canonical(mapper, dto) : mapper.writeValueAsString(dto);
        byte[] exact = SubmissionFingerprint.hash(incoming);
        assertArrayEquals(exact, db.queryForObject("SELECT " + field + "_hash FROM " + table
                + " WHERE game_id=?", byte[].class, game));
        assertTrue(json.contains("\"rulesVersion\": 1"));
        assertTrue(json.contains("ŽábaRudá"));
        String missing = json.replace("\"rulesVersion\": 1, ", "");
        assertNotEquals(json, missing);
        String extra = json.substring(0, json.length()-1);
        String time = "2026-08-03T12:00:00Z";
        assertTrue(json.contains(time));
        record Sample(String label, String raw, boolean sql) {}
        var samples = java.util.List.of(
                new Sample("exact", incoming, true),
                new Sample("keys", json, true),
                new Sample("missing", missing, false),
                new Sample("null", missing.substring(0, missing.length()-1) + ",\"rulesVersion\":null}", false),
                new Sample("unknown", extra + ",\"other\":1}", false),
                new Sample("core", json.replace("4.5.0", "4.7.1"), true),
                new Sample("nested", json.replaceFirst("\"seat\":", "\"coreVersion\":1,\"seat\":"), false),
                new Sample("decimal", number(json, "1.0"), true),
                new Sample("exponent", number(json, "1e0"), true),
                new Sample("different", number(json, "2"), false),
                new Sample("precise", number(json, "1.00000000000000000000001"), false),
                new Sample("offset", json.replace(time, "2026-08-03T14:00:00+02:00"), false),
                new Sample("fraction", json.replace(time, "2026-08-03T12:00:00.001Z"), false),
                new Sample("escape", json.replace("Ž", "\\u017d"), true),
                new Sample("accent", json.replace("Žába", "Zaba"), false),
                new Sample("case", json.replace("Žába", "ŽÁBA"), false),
                new Sample("unicode", json.replace("Žába", "Z\u030Cába"), false));
        for (var sample : samples) {
            byte[] hash = SubmissionFingerprint.hash(sample.raw);
            db.update("UPDATE " + table + " SET " + field + "=?::jsonb," + field + "_hash=? WHERE game_id=?",
                    sample.raw, hash, game);
            String stored = db.queryForObject("SELECT " + field + "::text FROM " + table + " WHERE game_id=?",
                    String.class, game);
            boolean fallback = peer ? repo.sameCanonicalData(game, incoming)
                    : repo.sameSubmissionData(game, owner, incoming);
            boolean fast = java.util.Arrays.equals(hash, exact);
            boolean previous = old.same(old.prepare(game, path, hash, stored), dto);
            System.out.println("FORMAT " + path + " " + sample.label + " " + fast + " " + fallback + " " + previous);
            assertEquals(sample.sql, fallback, sample.label);
            assertEquals(sample.label.equals("exact"), fast);
            assertEquals(sample.sql && !sample.label.equals("decimal"), previous);
            if (sample.label.equals("precise")) {
                assertEquals(1.0, mapper.readTree(stored).get("rulesVersion").asDouble());
            }
            var b = new Binding(game, owner, path);
            String wire = reader().prepare(b, 1, hash, stored);
            Result measured = reader().compare(b, wire, dto);
            if (sample.label.equals("missing") || sample.label.equals("null")) {
                assertEquals(Decision.UNAVAILABLE, measured.decision());
            } else {
                assertEquals(new Result(fast, fallback, fast || fallback ? Decision.SAME : Decision.DIFFERENT),
                        measured, sample.label);
            }
        }
    }

    private static String number(String json, String value) {
        return json.replace("\"rulesVersion\": 1", "\"rulesVersion\": " + value);
    }

    private static final java.util.Map<Integer, String> BOTH = java.util.Map.of(
            1, "synthetic-history-3e-key-1", 2, "synthetic-history-3e-key-2");

    private VersionedHistory reader() {
        return new VersionedHistory(mapper, BOTH);
    }

    public void verify(UUID game, UUID owner, HistoryComparison.Path path, PutGameSubmissionRequest dto,
                       boolean fast, boolean fallback) {
        String sql = switch (path) {
            case OWN -> "SELECT payload_hash,payload::text FROM game_submissions WHERE game_id=? AND submitted_by_player_id=?";
            case PEER -> "SELECT canonical_payload_hash,canonical_payload::text FROM games WHERE game_id=? AND ?::uuid IS NOT NULL";
            case RECEIPT -> "SELECT semantic_payload_hash,NULL::text FROM unscored_game_submissions WHERE game_id=? AND submitted_by_player_id=?";
        };
        var binding = new Binding(game, owner, path);
        db.queryForObject(sql, (rs, row) -> {
            byte[] hash = rs.getBytes(1);
            String stored = rs.getString(2);
            var baseline = new HistoryComparison(mapper);
            boolean prior = baseline.same(baseline.prepare(game, path, hash, stored), dto);
            assertEquals(fast || fallback, prior);
            String wire = new VersionedHistory(mapper, java.util.Map.of(1, BOTH.get(1)))
                    .prepare(binding, 1, hash, stored);
            if ("{}".equals(stored)) {
                assertNull(wire);
                assertEquals(Decision.UNAVAILABLE, reader().compare(binding, wire, dto).decision());
                return 1;
            }
            assertNotNull(wire);
            assertFalse(wire.contains("displayNameSnapshot"));
            assertFalse(wire.contains("ŽábaRudá"));
            var expected = new Result(fast, fallback, prior ? Decision.SAME : Decision.DIFFERENT);
            assertEquals(expected, reader().compare(binding, wire, dto));
            assertEquals(expected, reader().compare(binding, reader().prepare(binding, 2, hash, stored), dto));
            return 1;
        }, game, owner);
    }

    public void unavailable(UUID game, UUID owner, PutGameSubmissionRequest dto) {
        var b = new Binding(game, owner, OWN);
        String json = mapper.writeValueAsString(dto);
        byte[] hash = SubmissionFingerprint.hash(json);
        String wire = reader().prepare(b, 1, hash, json);
        assertEquals(Decision.SAME, reader().compare(b, wire, dto).decision());
        for (String field : java.util.List.of("format", "serializer", "key", "exact", "fallback", "seal")) {
            var broken = (tools.jackson.databind.node.ObjectNode) mapper.readTree(wire);
            broken.put(field, 99);
            assertEquals(Decision.UNAVAILABLE, reader().compare(b, broken.toString(), dto).decision());
        }
        for (var wrong : java.util.List.of(new Binding(UUID.randomUUID(), owner, OWN),
                new Binding(game, UUID.randomUUID(), OWN), new Binding(game, owner, PEER))) {
            assertEquals(Decision.UNAVAILABLE, reader().compare(wrong, wire, dto).decision());
        }
        assertEquals(Decision.UNAVAILABLE, new VersionedHistory(mapper, java.util.Map.of(2, BOTH.get(2)))
                .compare(b, wire, dto).decision());
        assertEquals(Decision.UNAVAILABLE, reader().compare(b, null, dto).decision());
        assertEquals(Decision.UNAVAILABLE, reader().compare(b, "{", dto).decision());
        assertNull(reader().prepare(b, 1, null, json));
        assertNull(reader().prepare(b, 1, hash, null));
        assertNull(reader().prepare(b, 1, hash, json.replace("displayNameSnapshot", "missing")));
        var receipt = new Binding(new UUID(0, 1), new UUID(0, 2), RECEIPT);
        byte[] synthetic = new byte[32];
        for (int i = 0; i < synthetic.length; i++) synthetic[i] = (byte) i;
        // Python hmac.digest, independent of Jackson and JCA.
        String[] vectors = {
                "4d80fe0fc41c29afdaec2a15bf0aae8f3783c03dac7d4fb35651e87b84197d34 e165ecc0715f4aa123cc043cf24a370c0b0efbdc051cdecaf861c4f8fd5fcc5f",
                "a6e0737bf46bd0112e44d7d45c1ec02850e1f1806343e832f9fb9bf90971e037 cf6fcdb8b322d7bbe910f75ce9f7c6b96a3e653a0fbed536032c245c12912d8e"
        };
        for (int k = 1; k <= 2; k++) {
            var packet = mapper.readValue(reader().prepare(receipt, k, synthetic, null), VersionedHistory.Packet.class);
            assertEquals(vectors[k-1], packet.exact() + " " + packet.seal());
        }
    }

    static String canonical(ObjectMapper mapper, PutGameSubmissionRequest dto) {
        var tree = (tools.jackson.databind.node.ObjectNode) mapper.valueToTree(dto);
        tree.remove("submittedBySeat");
        var seats = new java.util.ArrayList<tools.jackson.databind.node.ObjectNode>();
        for (var p : tree.get("players")) {
            var seat = (tools.jackson.databind.node.ObjectNode) p;
            seat.remove("playerId");
            seats.add(seat);
        }
        seats.sort(java.util.Comparator.comparing(p -> p.get("seat").asText()));
        var array = tree.putArray("players");
        seats.forEach(array::add);
        return mapper.writeValueAsString(tree);
    }
}
