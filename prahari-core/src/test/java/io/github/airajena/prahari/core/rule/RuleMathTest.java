package io.github.airajena.prahari.core.rule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;

/** The language's arithmetic (spec §5.4, §8.2, §8.3), checked against exact BigInteger maths. */
class RuleMathTest {

    @Test
    void divisionRoundsHalfAwayFromZero() {
        assertThat(RuleMath.div(7, 2)).isEqualTo(4);
        assertThat(RuleMath.div(-7, 2)).isEqualTo(-4);
        assertThat(RuleMath.div(7, -2)).isEqualTo(-4);
        assertThat(RuleMath.div(5, 3)).isEqualTo(2);
        assertThat(RuleMath.div(4, 3)).isEqualTo(1);
        assertThat(RuleMath.div(Long.MIN_VALUE, Long.MIN_VALUE)).isEqualTo(1);
        assertThat(RuleMath.div(Long.MIN_VALUE / 2, Long.MIN_VALUE)).isEqualTo(1);
        assertThat(RuleMath.div(Long.MIN_VALUE / 2 + 1, Long.MIN_VALUE)).isZero();
    }

    @Test
    void factorWorkedExampleFromTheSpec() {
        // ₹1,234.57 × 1.5 = 185,185.5 paise, exactly half, rounds away from zero to 185,186.
        assertThat(RuleMath.scale(123_457, 15_000)).isEqualTo(185_186);
        assertThat(RuleMath.scale(-123_457, 15_000)).isEqualTo(-185_186);
    }

    @Test
    void overflowAndDivisionByZeroAreErrors() {
        assertThatThrownBy(() -> RuleMath.add(Long.MAX_VALUE, 1)).isSameAs(EvalError.INSTANCE);
        assertThatThrownBy(() -> RuleMath.sub(Long.MIN_VALUE, 1)).isSameAs(EvalError.INSTANCE);
        assertThatThrownBy(() -> RuleMath.mul(Long.MAX_VALUE, 2)).isSameAs(EvalError.INSTANCE);
        assertThatThrownBy(() -> RuleMath.neg(Long.MIN_VALUE)).isSameAs(EvalError.INSTANCE);
        assertThatThrownBy(() -> RuleMath.div(1, 0)).isSameAs(EvalError.INSTANCE);
        assertThatThrownBy(() -> RuleMath.div(Long.MIN_VALUE, -1)).isSameAs(EvalError.INSTANCE);
        assertThatThrownBy(() -> RuleMath.scale(Long.MAX_VALUE / 2, 15_000)).isSameAs(EvalError.INSTANCE);
    }

    @Property(tries = 5_000)
    void addSubMulMatchExactMaths(@ForAll("edgy") long a, @ForAll("edgy") long b) {
        BigInteger x = BigInteger.valueOf(a);
        BigInteger y = BigInteger.valueOf(b);
        assertMatches(() -> RuleMath.add(a, b), x.add(y));
        assertMatches(() -> RuleMath.sub(a, b), x.subtract(y));
        assertMatches(() -> RuleMath.mul(a, b), x.multiply(y));
    }

    @Property(tries = 5_000)
    void divMatchesExactHalfUpRounding(@ForAll("edgy") long a, @ForAll("edgy") long b) {
        if (b == 0) {
            assertThatThrownBy(() -> RuleMath.div(a, b)).isSameAs(EvalError.INSTANCE);
            return;
        }
        BigInteger exact = new BigDecimal(a)
                .divide(new BigDecimal(b), 0, RoundingMode.HALF_UP)
                .toBigIntegerExact();
        assertMatches(() -> RuleMath.div(a, b), exact);
    }

    private static void assertMatches(java.util.function.LongSupplier op, BigInteger exact) {
        boolean fits = exact.bitLength() < 64;
        if (fits) {
            assertThat(op.getAsLong()).isEqualTo(exact.longValueExact());
        } else {
            assertThatThrownBy(op::getAsLong).isSameAs(EvalError.INSTANCE);
        }
    }

    @Provide
    Arbitrary<Long> edgy() {
        return Arbitraries.oneOf(
                Arbitraries.longs(),
                Arbitraries.longs().between(-1_000, 1_000),
                Arbitraries.of(Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE, -1L, 0L, 1L, 3_037_000_500L));
    }
}
