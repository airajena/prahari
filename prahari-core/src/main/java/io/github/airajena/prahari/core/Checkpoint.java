package io.github.airajena.prahari.core;

/** A moment at which a payment service asks Prahari for a decision. */
public enum Checkpoint {
    /** The user is about to send money. */
    PAYMENT,
    /** The user is adding a new payee. */
    ADD_PAYEE
}
