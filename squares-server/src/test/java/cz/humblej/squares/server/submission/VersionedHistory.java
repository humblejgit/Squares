package cz.humblej.squares.server.submission;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import cz.humblej.squares.server.submission.HistoryComparison.Path;

/** Synthetic keys only. No repository or stored requests are retained by a reader. */
final class VersionedHistory {
    enum Decision { SAME, DIFFERENT, UNAVAILABLE }
    record Binding(UUID game, UUID owner, Path path) {
        String prefix(int key) {
            return "1|" + path + "|1|" + key + "|" + game + "|" + owner + "|";
        }
    }
    record Packet(int format, int serializer, int key, Binding binding,
                  String exact, String fallback, String seal) {}
    record Result(boolean exact, boolean fallback, Decision decision) {}
    private static final Result STOP = new Result(false, false, Decision.UNAVAILABLE);
    private final ObjectMapper mapper;
    private final Map<Integer, String> keys;

    VersionedHistory(ObjectMapper mapper, Map<Integer, String> keys) {
        this.mapper = mapper;
        this.keys = Map.copyOf(keys);
    }

    private String mac(int key, String prefix, byte[] input) {
        try {
            var h = Mac.getInstance("HmacSHA256");
            h.init(new SecretKeySpec(keys.get(key).getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            h.update(prefix.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h.doFinal(input));
        } catch (java.security.GeneralSecurityException e) {
            throw new AssertionError(e);
        }
    }

    private String seal(int key, Binding b, String exact, String fallback) {
        return mac(key, b.prefix(key) + "seal|" + exact + "|" + fallback, new byte[0]);
    }

    // Preserve object membership and array order. Never round a PostgreSQL numeric via double.
    private Object normalize(Object value) {
        if (value instanceof Map<?, ?> fields) {
            var sorted = new TreeMap<String, Object>();
            fields.forEach((k, v) -> sorted.put((String) k, normalize(v)));
            return sorted;
        }
        if (value instanceof java.util.List<?> list) return list.stream().map(this::normalize).toList();
        if (value instanceof Number n) return new BigDecimal(n.toString()).stripTrailingZeros();
        return value;
    }

    String prepare(Binding b, int key, byte[] hash, String json) {
        if (b == null || b.game == null || b.owner == null || b.path == null ||
                !keys.containsKey(key) || hash == null || hash.length != 32) return null;
        String prefix = b.prefix(key);
        boolean receipt = b.path == Path.RECEIPT;
        String exact = mac(key, prefix + (receipt ? "semantic|" : "exact|"), hash);
        String fallback = "-";
        if (!receipt) {
            if (json == null) return null;
            try {
                Object raw = mapper.readerFor(Object.class)
                        .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(json);
                if (!(raw instanceof Map<?, ?> fields) || !(fields.get("players") instanceof java.util.List<?> seats)
                        || seats.size() != 2 || !(fields.get("rulesVersion") instanceof Number) || !fields.containsKey("mode")) return null;
                for (String required : java.util.List.of("mode", "finishReason", "startedAt", "finishedAt",
                        "rows", "columns", "thinkingTimeLimitSeconds", "totalSeconds", "randomInitialEdges")) {
                    if (fields.get(required) == null) return null;
                }
                boolean own = b.path == Path.OWN;
                if (own != fields.containsKey("submittedBySeat")) return null;
                var colors = new java.util.HashSet<Object>();
                boolean submitter = false;
                for (Object seat : seats) {
                    if (!(seat instanceof Map<?, ?> p) || !(p.get("displayNameSnapshot") instanceof String)
                            || !colors.add(p.get("seat"))) return null;
                    for (String required : java.util.List.of("playerType", "score", "thinkingSeconds", "outcome")) {
                        if (p.get(required) == null) return null;
                    }
                    if (own && p.get("seat") != null && p.get("seat").equals(fields.get("submittedBySeat"))) {
                        if (!b.owner.toString().equals(p.get("playerId"))) return null;
                        submitter = true;
                    } else if (p.get("playerId") != null) {
                        // 4.5.0 accepted an identified PROFILE opponent. Preserve it in OWN only.
                        if (!own || !"PROFILE".equals(p.get("playerType"))
                                || b.owner.equals(UUID.fromString(p.get("playerId").toString()))) return null;
                    }
                }
                if (!colors.equals(java.util.Set.of("RED", "BLUE")) || own != submitter) return null;
                fields.remove("coreVersion");
                fallback = mac(key, prefix + "json|", mapper.writeValueAsBytes(normalize(fields)));
            } catch (RuntimeException invalid) {
                return null;
            }
        }
        return mapper.writeValueAsString(new Packet(1, 1, key, b, exact, fallback, seal(key, b, exact, fallback)));
    }

    private static boolean equal(String left, String right) {
        return left != null && right != null && MessageDigest.isEqual(
                left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    Result compare(Binding expected, String wire, PutGameSubmissionRequest incoming) {
        if (wire == null || incoming == null || expected == null) return STOP;
        try {
            Packet p = mapper.readValue(wire, Packet.class);
            if (p.format != 1 || p.serializer != 1 || !keys.containsKey(p.key)
                    || !expected.equals(p.binding) || !equal(p.seal, seal(p.key, expected, p.exact, p.fallback))) {
                return STOP;
            }
            boolean receipt = expected.path == Path.RECEIPT;
            String json = receipt ? null : expected.path == Path.PEER
                    ? HistoricalFormats.canonical(mapper, incoming) : mapper.writeValueAsString(incoming);
            byte[] hash = receipt ? SubmissionFingerprint.semantic(incoming) : SubmissionFingerprint.hash(json);
            String candidate = prepare(expected, p.key, hash, json);
            if (candidate == null) return STOP;
            Packet next = mapper.readValue(candidate, Packet.class);
            boolean fast = equal(p.exact, next.exact);
            boolean fallback = !receipt && equal(p.fallback, next.fallback);
            return new Result(fast, fallback, fast || fallback ? Decision.SAME : Decision.DIFFERENT);
        } catch (RuntimeException invalid) {
            return STOP;
        }
    }
}
