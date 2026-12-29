package io.github.airajena.prahari.server.backtest;

import io.github.airajena.prahari.core.backtest.BacktestException;
import io.github.airajena.prahari.core.backtest.Labels;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * Finds label files by name in the one folder they may come from. The name is sent by a caller, so it must
 * never lead anywhere else.
 */
final class LabelFiles {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]*(\\.[A-Za-z0-9_-]+)*\\.csv");
    private static final int MAX_NAME_LENGTH = 200;

    private LabelFiles() {}

    static boolean isPlainName(String name) {
        return name.length() <= MAX_NAME_LENGTH && NAME.matcher(name).matches();
    }

    /** Links are not followed: they could point outside the folder. */
    static boolean exists(Path dir, String name) {
        return isPlainName(name) && Files.isRegularFile(dir.resolve(name), LinkOption.NOFOLLOW_LINKS);
    }

    static Labels read(Path dir, String name, long maxBytes) throws IOException {
        if (!exists(dir, name)) {
            throw new BacktestException("The labels file " + name + " is gone.");
        }
        return Labels.read(dir.resolve(name), maxBytes);
    }
}
