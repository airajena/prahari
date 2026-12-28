package io.github.airajena.prahari.server.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The admin API keys, as {@code name:SHA-256-hash} pairs (12 §6). A name may appear twice with
 * different hashes, so that a person can move to a new key while the old one still works.
 */
@Component
final class ApiKeys {

    private static final Pattern PAIR = Pattern.compile("([A-Za-z0-9._-]{1,64}):([0-9a-fA-F]{64})");

    private record Key(String name, byte[] hash) {}

    private final List<Key> keys = new ArrayList<>();

    /** @throws IllegalArgumentException if there is no key, or a pair is malformed. Never repeats the text */
    ApiKeys(@Value("${prahari.admin-keys}") String pairs) {
        int number = 0;
        for (String pair : pairs.isBlank() ? new String[0] : pairs.split(",", -1)) {
            number++;
            var matcher = PAIR.matcher(pair.strip());
            if (!matcher.matches()) {
                throw new IllegalArgumentException("PRAHARI_ADMIN_KEYS: entry " + number
                        + " is not name:hash with a SHA-256 hash of 64 hex digits");
            }
            keys.add(new Key(matcher.group(1), HexFormat.of().parseHex(matcher.group(2))));
        }
        if (keys.isEmpty()) {
            throw new IllegalArgumentException("PRAHARI_ADMIN_KEYS is empty, so nobody could use the admin API."
                    + " Create a key with: ./gradlew :prahari-server:generateApiKey --args=\"<name>\"");
        }
    }

    /**
     * The name of a key, or {@code null} if it is not valid. Compares with every hash in constant time,
     * so the time it takes says nothing about how close a guess was.
     */
    String nameOf(String key) {
        if (key == null) {
            return null;
        }
        byte[] hash = hash(key);
        String name = null;
        for (Key k : keys) {
            if (MessageDigest.isEqual(k.hash(), hash)) {
                name = k.name();
            }
        }
        return name;
    }

    static byte[] hash(String key) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java platform has SHA-256", e);
        }
    }
}
