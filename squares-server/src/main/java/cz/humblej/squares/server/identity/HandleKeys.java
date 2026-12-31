package cz.humblej.squares.server.identity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
final class HandleKeys {
    private static final Logger LOG = LoggerFactory.getLogger(HandleKeys.class);
    private final Map<Integer, SecretKeySpec> keys;
    private final Integer active;
    private final boolean valid;

    HandleKeys(Environment environment) {
        Map<Integer, SecretKeySpec> verified = Map.of();
        Integer writer = null;
        boolean ok = false;
        String fault = "invalid configuration";
        try {
            String ring = environment.getProperty("squares.handles.keys");
            String version = environment.getProperty("squares.handles.active");
            String source = environment.getProperty("squares.handles.reference-file");
            if (ring == null && version == null && source == null) {
                ok = true; // Legacy installation. DB coverage is still checked under lock.
            } else {
                if (ring == null) throw new IllegalArgumentException();
                var material = decode(ring);
                if (version != null) {
                    writer = version(version.strip());
                    if (!material.containsKey(writer)) throw new IllegalArgumentException();
                }
                fault = "missing or unreadable reference source";
                if (source == null) throw new IllegalArgumentException();
                Path path = Path.of(source);
                if (!path.isAbsolute() || !Files.isRegularFile(path)) throw new IllegalArgumentException();
                String contents = Files.readString(path, StandardCharsets.US_ASCII);
                fault = "invalid reference set";
                var references = decode(contents);
                if (!material.keySet().equals(references.keySet())) throw new IllegalArgumentException();
                var checked = new HashMap<Integer, SecretKeySpec>();
                fault = "reference mismatch";
                for (var entry : material.entrySet()) {
                    int id = entry.getKey();
                    var key = new SecretKeySpec(entry.getValue(), "HmacSHA256");
                    Mac mac = Mac.getInstance("HmacSHA256");
                    mac.init(key);
                    mac.update("squares:handle-key-check:v1".getBytes(StandardCharsets.US_ASCII));
                    mac.update((byte) 0);
                    byte[] actual = mac.doFinal(Integer.toString(id).getBytes(StandardCharsets.US_ASCII));
                    if (!MessageDigest.isEqual(actual, references.get(id))) throw new IllegalArgumentException();
                    checked.put(id, key);
                }
                verified = Map.copyOf(checked);
                ok = true;
            }
        } catch (IOException | GeneralSecurityException | RuntimeException ignored) {
            // Configuration, filesystem and provider exceptions may contain sensitive input.
            LOG.error("Handle verification unavailable: {}", fault);
        }
        keys = verified;
        active = ok ? writer : null;
        valid = ok;
    }

    private static Map<Integer, byte[]> decode(String input) {
        var result = new HashMap<Integer, byte[]>();
        for (String item : input.strip().split(",", -1)) {
            String[] pair = item.split(":", 2);
            if (pair.length != 2) throw new IllegalArgumentException();
            int id = version(pair[0]);
            byte[] value = Base64.getDecoder().decode(pair[1]);
            if (value.length != 32 || !Base64.getEncoder().encodeToString(value).equals(pair[1])
                    || result.put(id, value) != null) throw new IllegalArgumentException();
        }
        return result;
    }

    private static int version(String text) {
        if (!text.matches("[1-9][0-9]*")) throw new IllegalArgumentException();
        return Integer.parseInt(text);
    }

    int active() {
        if (!valid || active == null) throw new Unavailable();
        return active;
    }

    void requireCoverage(Iterable<Integer> versions) {
        if (!valid) throw new Unavailable();
        for (int version : versions) {
            if (!keys.containsKey(version)) throw new Unavailable();
        }
    }

    byte[] tag(int version, String normalized) {
        if (!valid || !keys.containsKey(version)) throw new Unavailable();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(keys.get(version));
            mac.update("squares:reserved-handle:v1".getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) 0);
            return mac.doFinal(normalized.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException failure) {
            throw new Unavailable();
        }
    }

    static final class Unavailable extends RuntimeException {}
}
