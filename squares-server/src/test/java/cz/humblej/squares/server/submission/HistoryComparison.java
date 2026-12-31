package cz.humblej.squares.server.submission;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Test-only equality after authorization, validation and selection of the correct owner/game. */
public final class HistoryComparison {
    public enum Path { OWN, PEER, RECEIPT }
    public record Evidence(UUID game, Path path, String exact, String fallback) {}

    private final ObjectMapper mapper;

    public HistoryComparison(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    // Consume stored JSONB as-is. Rebinding legacy rows to today's DTO could add missing nulls.
    public Evidence prepare(UUID game, Path path, byte[] hash, String storedJson) {
        if (path == Path.RECEIPT) {
            return new Evidence(game, path, HexFormat.of().formatHex(hash), null);
        }
        ObjectNode tree = (ObjectNode) mapper.readTree(storedJson);
        tree.remove("coreVersion");
        return new Evidence(game, path, tag(game, path, "exact", hash),
                tag(game, path, "json", mapper.writeValueAsBytes(sorted(tree))));
    }

    public boolean same(Evidence old, PutGameSubmissionRequest incoming) {
        if (old.path == Path.RECEIPT) {
            return MessageDigest.isEqual(HexFormat.of().parseHex(old.exact),
                    SubmissionFingerprint.semantic(incoming));
        }
        String json = project(incoming, old.path, false);
        Evidence fresh = prepare(old.game, old.path, SubmissionFingerprint.hash(json), json);
        return old.exact.equals(fresh.exact) || old.fallback.equals(fresh.fallback);
    }

    public Evidence ignoringNames(UUID game, PutGameSubmissionRequest original) {
        String json = project(original, Path.PEER, true);
        return prepare(game, Path.PEER, SubmissionFingerprint.hash(json), json);
    }

    private String project(PutGameSubmissionRequest input, Path path, boolean omitNames) {
        if (path == Path.OWN) return mapper.writeValueAsString(input);
        ObjectNode tree = (ObjectNode) mapper.valueToTree(input);
        tree.remove("submittedBySeat");
        var seats = new ArrayList<ObjectNode>();
        for (JsonNode node : tree.get("players")) {
            ObjectNode seat = (ObjectNode) node;
            seat.remove("playerId");
            if (omitNames) seat.remove("displayNameSnapshot");
            seats.add(seat);
        }
        seats.sort(Comparator.comparing(p -> p.get("seat").asText()));
        var players = tree.putArray("players");
        seats.forEach(players::add);
        return mapper.writeValueAsString(tree);
    }

    // The supported DTO has integral numbers, strings, booleans and nulls.
    private Object sorted(JsonNode node) {
        if (node.isObject()) {
            var fields = new TreeMap<String, Object>();
            for (String key : node.propertyNames()) fields.put(key, sorted(node.get(key)));
            return fields;
        }
        if (node.isArray()) {
            var items = new ArrayList<Object>();
            for (JsonNode child : node) items.add(sorted(child));
            return items;
        }
        return node;
    }

    private static String tag(UUID game, Path path, String purpose, byte[] bytes) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec("synthetic-history-only-test-key-3d".getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256"));
            mac.update(("history:v1:" + game + ":" + path + ":" + purpose + ":")
                    .getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(mac.doFinal(bytes));
        } catch (java.security.GeneralSecurityException e) {
            throw new AssertionError(e);
        }
    }
}
