package io.github.airajena.prahari.bench;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** {@code --name value} pairs from the command line. */
final class Options {

    private final Map<String, String> values = new HashMap<>();

    Options(String[] args) {
        if (args.length % 2 != 0) {
            throw new IllegalArgumentException("expected --name value pairs");
        }
        for (int i = 0; i < args.length; i += 2) {
            if (!args[i].startsWith("--") || values.put(args[i].substring(2), args[i + 1]) != null) {
                throw new IllegalArgumentException("unexpected or repeated: " + args[i]);
            }
        }
    }

    String text(String name, String otherwise) {
        String value = values.remove(name);
        return value == null ? otherwise : value;
    }

    String text(String name) {
        String value = values.remove(name);
        if (value == null) {
            throw new IllegalArgumentException("--" + name + " is required");
        }
        return value;
    }

    int number(String name, int otherwise) {
        return Integer.parseInt(text(name, Integer.toString(otherwise)));
    }

    /** {@code null} if it is not given. */
    Path path(String name) {
        String value = values.remove(name);
        return value == null ? null : Path.of(value);
    }

    /** Call after reading every option, so that a misspelt one is not silently ignored. */
    void refuseLeftovers() {
        if (!values.isEmpty()) {
            throw new IllegalArgumentException("unknown options: " + values.keySet());
        }
    }
}
