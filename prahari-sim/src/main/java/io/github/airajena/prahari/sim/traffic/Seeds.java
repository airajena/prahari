package io.github.airajena.prahari.sim.traffic;

import java.util.HexFormat;
import java.util.SplittableRandom;

/** Turns the run's one seed into separate random streams and into IDs. */
final class Seeds {

    private static final HexFormat HEX = HexFormat.of();

    private Seeds() {}

    /** A stream of its own per name, so drawing more from one never changes what another gives. */
    static SplittableRandom stream(long seed, String name) {
        return new SplittableRandom(mix(seed ^ mix(name.hashCode())));
    }

    /** 16 random-looking hex digits. Different numbers never give the same ID. */
    static String id(char prefix, long seed, long number) {
        return prefix + HEX.toHexDigits(mix(mix(seed + prefix) ^ number));
    }

    /** 32 random hex digits. */
    static String requestId(SplittableRandom random) {
        return HEX.toHexDigits(random.nextLong()) + HEX.toHexDigits(random.nextLong());
    }

    /** Scrambles a number. It can be undone, so two numbers never collide. */
    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }
}
