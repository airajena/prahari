package io.github.airajena.prahari.core.counter;

/** What a counter accumulates. */
public enum CounterKind {
    /** Number of events. */
    COUNT,
    /** Total amount of the events, in paise. */
    SUM,
    /** Number of different payers. Only kept for payees. */
    DISTINCT
}
