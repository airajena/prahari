package io.github.airajena.prahari.core.rule;

/**
 * The language's arithmetic on {@code long}: exact, or {@link EvalError} (spec §8.2, §8.3).
 *
 * <p>Java's {@code Math.addExact} family would do the overflow checks, but it allocates a new
 * {@code ArithmeticException} on failure; these helpers throw the shared, allocation-free {@link
 * EvalError} instead.
 */
final class RuleMath {

    /** Factors are stored as whole numbers scaled by this (spec §5.4). */
    static final long FACTOR_SCALE = 10_000;

    private RuleMath() {}

    static long add(long a, long b) {
        long r = a + b;
        // Overflow happened iff a and b have the same sign and r has the other one.
        if (((a ^ r) & (b ^ r)) < 0) {
            throw EvalError.INSTANCE;
        }
        return r;
    }

    static long sub(long a, long b) {
        long r = a - b;
        // Overflow happened iff a and b have different signs and r's sign differs from a's.
        if (((a ^ b) & (a ^ r)) < 0) {
            throw EvalError.INSTANCE;
        }
        return r;
    }

    static long mul(long a, long b) {
        long high = Math.multiplyHigh(a, b);
        long low = a * b;
        // The 128-bit product fits in 64 bits iff the high half is just the sign extension of low.
        if (high != (low >> 63)) {
            throw EvalError.INSTANCE;
        }
        return low;
    }

    static long neg(long a) {
        if (a == Long.MIN_VALUE) {
            throw EvalError.INSTANCE;
        }
        return -a;
    }

    /**
     * {@code a / b} rounded to the nearest whole number, exact halves away from zero: {@code 7 / 2}
     * is 4 and {@code -7 / 2} is -4 (unlike Java, which truncates to 3 and -3).
     */
    static long div(long a, long b) {
        if (b == 0 || (a == Long.MIN_VALUE && b == -1)) {
            throw EvalError.INSTANCE;
        }
        long q = a / b;
        long r = a % b;
        if (r == 0) {
            return q;
        }
        // Round away from zero when 2|r| >= |b|. Work with negated magnitudes, which always fit in
        // a long (unlike |Long.MIN_VALUE|): |b| - |r| = nr - nb, and the test is |b| - |r| <= |r|.
        long nr = r > 0 ? -r : r;
        long nb = b > 0 ? -b : b;
        if (nr - nb <= -nr) {
            q += (a ^ b) < 0 ? -1 : 1;
        }
        return q;
    }

    /** {@code value × factor}: exact multiply by the scaled factor, then divide by 10,000 with rounding. */
    static long scale(long value, long scaledFactor) {
        return div(mul(value, scaledFactor), FACTOR_SCALE);
    }
}
