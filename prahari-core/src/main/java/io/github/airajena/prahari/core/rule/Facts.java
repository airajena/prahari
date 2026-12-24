package io.github.airajena.prahari.core.rule;

import java.util.Arrays;

/**
 * All facts gathered for one request, in flat arrays indexed by slot ({@link FactSlots}).
 *
 * <p>The decision pipeline fills it; compiled rules only read it. A fact nobody set reads as its
 * "missing" value: 0, {@code false} or {@code ""} (spec §8.1).
 */
public final class Facts {

    private final long[] longs;
    private final String[] strings;

    Facts(int longSlots, int stringSlots) {
        this.longs = new long[longSlots];
        this.strings = new String[stringSlots];
        Arrays.fill(strings, "");
    }

    public void setLong(int slot, long value) {
        longs[slot] = value;
    }

    public void setBool(int slot, boolean value) {
        longs[slot] = value ? 1 : 0;
    }

    public void setString(int slot, String value) {
        strings[slot] = value == null ? "" : value;
    }

    /** Resets every fact to its missing value, so the object can be reused for the next request. */
    public void clear() {
        Arrays.fill(longs, 0);
        Arrays.fill(strings, "");
    }

    public long getLong(int slot) {
        return longs[slot];
    }

    public boolean getBool(int slot) {
        return longs[slot] != 0;
    }

    public String getString(int slot) {
        return strings[slot];
    }
}
