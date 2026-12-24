package io.github.airajena.prahari.core.rule;

/**
 * Signals that a rule hit overflow or division by zero at run time, making its result ERROR (spec
 * §8.4).
 *
 * <p>One shared instance with no stack trace and no message: throwing it allocates nothing, so an
 * erroring rule doesn't create garbage on the decision path.
 */
final class EvalError extends RuntimeException {

    private static final long serialVersionUID = 1L;

    static final EvalError INSTANCE = new EvalError();

    private EvalError() {
        super(null, null, false, false);
    }
}
