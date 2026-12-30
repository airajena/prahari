package io.github.airajena.prahari.core;

/** What counters can count: requests at a checkpoint, and what became of payments afterwards. */
public enum EventType {
    PAYMENT(1),
    ADD_PAYEE(2),
    /** The money arrived. */
    SUCCESS(3),
    /** The payment did not work, for example because of a wrong PIN. */
    FAILED(4),
    /** The payer got the money back through their bank. */
    CHARGEBACK(5),
    /** Somebody looked into it, and it was fraud. */
    FRAUD_CONFIRMED(6);

    private final byte code;

    EventType(int code) {
        this.code = (byte) code;
    }

    /** The number stored in the journal and in snapshots. Must never change. Checkpoints have the same number. */
    public byte code() {
        return code;
    }

    /** {@code true} for the types that come from the outcome feed instead of a request. */
    public boolean isOutcome() {
        return compareTo(SUCCESS) >= 0;
    }

    /** @throws IllegalArgumentException if there is none with this code */
    public static EventType ofCode(byte code) {
        for (EventType type : values()) {
            if (type.code == code) {
                return type;
            }
        }
        throw new IllegalArgumentException("no event type " + code);
    }
}
