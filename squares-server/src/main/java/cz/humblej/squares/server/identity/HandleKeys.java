package cz.humblej.squares.server.identity;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
final class HandleKeys {
    private final Map<Integer, SecretKeySpec> keys;
    private final Integer active;
    private final boolean valid;

    HandleKeys(Environment environment) {
        var parsed = new HashMap<Integer, SecretKeySpec>();
        Integer writer = null;
        boolean ok = false;
        try {
            String ring = environment.getProperty("squares.handles.keys");
            String version = environment.getProperty("squares.handles.active");
            if (ring != null) {
                for (String item : ring.strip().split(",", -1)) {
                    String[] pair = item.split(":", 2);
                    if (pair.length != 2) throw new IllegalArgumentException();
                    int id = version(pair[0]);
                    byte[] material = Base64.getDecoder().decode(pair[1]);
                    if (material.length != 32 || parsed.put(id, new SecretKeySpec(material, "HmacSHA256")) != null) {
                        throw new IllegalArgumentException();
                    }
                }
            }
            if (version != null) writer = version(version.strip());
            ok = writer == null || parsed.containsKey(writer);
        } catch (IllegalArgumentException | IllegalStateException ignored) {
            // Parser errors may contain secret material. Do not retain or log them.
        }
        keys = Map.copyOf(parsed);
        active = writer;
        valid = ok;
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
