package io.github.airajena.prahari.core.journal;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The 64 bytes at the start of every segment file (06 §3.3).
 *
 * @param hourStartMicros start of the UTC hour the file covers
 * @param createdMicros when the file was created
 * @param bootId the same for all files of one run of the process
 * @param shardCount how many shards that run used
 */
record SegmentHeader(long hourStartMicros, long createdMicros, long bootId, int shardCount) {

    static final int BYTES = 64;

    private static final int MAGIC = 0x4A485250; // "PRHJ" in little-endian order
    private static final short FORMAT_VERSION = 1;
    private static final int CRC_OFFSET = 60;

    void encode(ByteBuffer out) {
        int start = out.position();
        out.putInt(MAGIC);
        out.putShort(FORMAT_VERSION);
        out.putShort((short) BYTES);
        out.putLong(hourStartMicros);
        out.putLong(createdMicros);
        out.putLong(bootId);
        out.putShort((short) shardCount);
        while (out.position() < start + CRC_OFFSET) {
            out.put((byte) 0);
        }
        out.putInt(RecordCodec.checksum(out, start, start + CRC_OFFSET));
    }

    /**
     * Reads a header from the start of the buffer. Returns {@code null} if it is damaged or incomplete.
     *
     * @throws JournalFormatException if the header is intact but of an unknown version
     */
    static SegmentHeader decode(ByteBuffer in) {
        if (in.limit() < BYTES
                || in.order() != ByteOrder.LITTLE_ENDIAN
                || in.getInt(0) != MAGIC
                || in.getInt(CRC_OFFSET) != RecordCodec.checksum(in, 0, CRC_OFFSET)) {
            return null;
        }
        short version = in.getShort(4);
        if (version != FORMAT_VERSION) {
            throw new JournalFormatException(
                    "journal format version " + version + ", but this build only knows version " + FORMAT_VERSION);
        }
        return new SegmentHeader(in.getLong(8), in.getLong(16), in.getLong(24), Short.toUnsignedInt(in.getShort(32)));
    }
}
