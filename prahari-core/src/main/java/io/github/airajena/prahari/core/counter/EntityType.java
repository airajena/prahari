package io.github.airajena.prahari.core.counter;

/**
 * The kind of thing a counter is kept for.
 *
 * <p>The {@link #code()} byte is part of every key hash and is written to the journal, so it must
 * never change for an existing constant.
 */
public enum EntityType {
    USER((byte) 1),
    DEVICE((byte) 2),
    PAYEE((byte) 3),
    /** A user→payee pair, for example "payments from this user to this payee". */
    PAIR((byte) 4);

    private final byte code;

    EntityType(byte code) {
        this.code = code;
    }

    public byte code() {
        return code;
    }

    /** @throws IllegalArgumentException if there is none with this code */
    public static EntityType ofCode(byte code) {
        for (EntityType entity : values()) {
            if (entity.code == code) {
                return entity;
            }
        }
        throw new IllegalArgumentException("no entity type " + code);
    }
}
