package io.github.airajena.prahari.core.snapshot;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/** Reads the values of a snapshot file one after the other. */
public final class SnapshotInput {

    private static final ValueLayout.OfShort SHORT =
            ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private final MemorySegment bytes;
    private long position;

    SnapshotInput(MemorySegment bytes) {
        this.bytes = bytes;
    }

    public byte getByte() {
        return bytes.get(ValueLayout.JAVA_BYTE, position++);
    }

    /** An unsigned 16-bit number. */
    public int getShort() {
        int value = Short.toUnsignedInt(bytes.get(SHORT, position));
        position += Short.BYTES;
        return value;
    }

    public int getInt() {
        int value = bytes.get(INT, position);
        position += Integer.BYTES;
        return value;
    }

    public long getLong() {
        long value = bytes.get(LONG, position);
        position += Long.BYTES;
        return value;
    }

    long position() {
        return position;
    }
}
