package io.github.airajena.prahari.core;

/** A moment at which a payment service asks Prahari for a decision. */
public enum Checkpoint {
    /** The user is about to send money. */
    PAYMENT(1),
    /** The user is adding a new payee. */
    ADD_PAYEE(2);

    private final byte code;

    Checkpoint(int code) {
        this.code = (byte) code;
    }

    /** The number stored in the journal. Must never change. */
    public byte code() {
        return code;
    }

    /** What counters call a request at this checkpoint. */
    public EventType eventType() {
        return this == PAYMENT ? EventType.PAYMENT : EventType.ADD_PAYEE;
    }

    /** @throws IllegalArgumentException if there is none with this code */
    public static Checkpoint ofCode(byte code) {
        for (Checkpoint checkpoint : values()) {
            if (checkpoint.code == code) {
                return checkpoint;
            }
        }
        throw new IllegalArgumentException("no checkpoint " + code);
    }
}
