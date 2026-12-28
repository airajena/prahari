package io.github.airajena.prahari.server.web;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/** Creates an admin API key (12 §6.2). Prints the key once; Prahari itself only ever gets the hash. */
public final class GenerateApiKey {

    private GenerateApiKey() {}

    public static void main(String[] args) {
        if (args.length != 1 || !args[0].matches("[A-Za-z0-9._-]{1,64}")) {
            System.err.println("usage: generateApiKey <name>, where the name has letters, digits, '.', '_' and '-'");
            System.exit(2);
        }
        String key = newKey();
        System.out.println("Key, shown only now. Keep it in a password manager:");
        System.out.println("  " + key);
        System.out.println("Add this to PRAHARI_ADMIN_KEYS (separate entries with commas) and restart Prahari:");
        System.out.println("  " + pair(args[0], key));
    }

    static String newKey() {
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        return "prh_" + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    }

    static String pair(String name, String key) {
        return name + ":" + HexFormat.of().formatHex(ApiKeys.hash(key));
    }
}
