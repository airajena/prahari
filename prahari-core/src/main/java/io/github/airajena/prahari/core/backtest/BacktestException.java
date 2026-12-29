package io.github.airajena.prahari.core.backtest;

/** A back-test that cannot be done. The message is meant for the person who asked for it. */
public final class BacktestException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public BacktestException(String message) {
        super(message);
    }
}
