package io.github.airajena.prahari.core.journal;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.KeyHistory;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import io.github.airajena.prahari.core.decision.ShardTouch;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.ToIntFunction;
import java.util.zip.CRC32C;

/**
 * Turns records into bytes and back (06 §3.4 and §3.5). Buffers must be little-endian.
 *
 * <p>Every record is {@code length u32, type u8, payload, crc u32}. The length covers type and
 * payload; the checksum covers length, type and payload.
 */
final class RecordCodec {

    static final byte TYPE_DECISION = 1;
    static final byte TYPE_OUTCOME = 2;
    static final byte TYPE_BACKFILL = 4;
    static final byte TYPE_PAYEE_MERGE = 6;

    /** Largest value of the length field. */
    static final int MAX_LENGTH = 65_536;

    /** Bytes around the type and payload: the length and the checksum. */
    static final int FRAME_BYTES = 8;

    static final int MAX_RECORD_BYTES = MAX_LENGTH + FRAME_BYTES;

    private static final byte PAYLOAD_VERSION = 1;
    private static final int RECEIVE_MICROS_OFFSET = 10;

    private static final int FLAG_RULE_ERROR = 1;
    private static final int FLAG_SHARD_SEQ_UNKNOWN = 1 << 2;
    private static final int FLAG_DEVICE_IS_NEW = 1 << 3;
    private static final int FLAG_PAYEE_IS_NEW = 1 << 4;
    private static final int FACT_DEFAULTED = 0x80;

    private RecordCodec() {}

    /** Appends one framed record at the buffer's position. */
    static void encode(JournaledEvent event, ByteBuffer out) {
        int start = out.position();
        out.putInt(0); // length, filled in below
        switch (event) {
            case JournaledDecision d -> {
                out.put(TYPE_DECISION);
                putDecision(d, out);
            }
            case JournaledOutcome o -> {
                out.put(TYPE_OUTCOME);
                putOutcome(o, out);
            }
            case JournaledMerge m -> {
                out.put(TYPE_PAYEE_MERGE);
                putMerge(m, out);
            }
            case JournaledBackfill b -> {
                out.put(TYPE_BACKFILL);
                putBackfill(b, out);
            }
        }
        int length = out.position() - start - Integer.BYTES;
        if (length > MAX_LENGTH) {
            throw new IllegalStateException("record of " + length + " bytes is over the limit of " + MAX_LENGTH);
        }
        out.putInt(start, length);
        out.putInt(checksum(out, start, out.position()));
    }

    /**
     * The length of the valid record at {@code at}, framing included, or -1 if the bytes there are not
     * a valid record. {@code in} must hold the whole record up to its limit.
     */
    static int validRecordAt(ByteBuffer in, int at) {
        int available = in.limit() - at;
        if (available < FRAME_BYTES + 1) {
            return -1;
        }
        int length = in.getInt(at);
        if (length < 1 || length > MAX_LENGTH || length + FRAME_BYTES > available) {
            return -1;
        }
        byte type = in.get(at + Integer.BYTES);
        if (type != TYPE_DECISION && type != TYPE_OUTCOME && type != TYPE_BACKFILL && type != TYPE_PAYEE_MERGE) {
            return -1;
        }
        int end = at + Integer.BYTES + length;
        return checksum(in, at, end) == in.getInt(end) ? length + FRAME_BYTES : -1;
    }

    /** Decodes a record that {@link #validRecordAt} accepted. Bytes after the known fields are skipped. */
    static JournaledEvent decode(ByteBuffer in, int at) {
        int length = in.getInt(at);
        ByteBuffer payload = in.slice(at + Integer.BYTES + 1, length - 1).order(in.order());
        byte type = in.get(at + Integer.BYTES);
        byte version = payload.get();
        if (version != PAYLOAD_VERSION) {
            throw new JournalFormatException("payload version " + version + " of record type " + type
                    + ", but this build only knows version " + PAYLOAD_VERSION);
        }
        return switch (type) {
            case TYPE_DECISION -> getDecision(payload);
            case TYPE_OUTCOME -> getOutcome(payload);
            case TYPE_BACKFILL -> getBackfill(payload);
            default -> getMerge(payload);
        };
    }

    /** The receive time of the valid record at {@code at}. It is at the same place in all types and versions. */
    static long receiveMicros(ByteBuffer in, int at) {
        return in.getLong(at + Integer.BYTES + 1 + RECEIVE_MICROS_OFFSET);
    }

    /** CRC32C of the bytes from {@code from} to {@code to}. */
    static int checksum(ByteBuffer buffer, int from, int to) {
        CRC32C crc = new CRC32C();
        crc.update(buffer.slice(from, to - from));
        return (int) crc.getValue();
    }

    private static void putDecision(JournaledDecision d, ByteBuffer out) {
        DecisionRequest r = d.request();
        out.put(PAYLOAD_VERSION);
        out.put((byte) ((d.ruleError() ? FLAG_RULE_ERROR : 0)
                | (d.hasUnknownShardSeq() ? FLAG_SHARD_SEQ_UNKNOWN : 0)
                | (r.deviceIsNew() ? FLAG_DEVICE_IS_NEW : 0)
                | (r.payeeIsNew() ? FLAG_PAYEE_IS_NEW : 0)));
        out.putLong(d.sequence());
        out.putLong(d.receiveMicros());
        out.put(r.checkpoint().code());
        out.putLong(r.amountPaise());
        out.putLong(d.fingerprint());
        out.putLong(d.ruleSetVersion());
        out.putLong(d.profileVersion());
        out.put(d.action().code());
        out.put(d.fallback().code());
        out.putInt(u32(d.latencyMicros()));
        out.putInt(u32(d.gatherMicros()));

        putText(r.requestId(), out);
        putText(r.userId(), out);
        putText(r.payeeId(), out);
        putText(r.deviceId(), out);
        putText(r.merchantCategory(), out);

        putTouches(d.shardTouches(), out);
        out.putShort((short) d.facts().size());
        for (JournaledFact fact : d.facts()) {
            out.putShort((short) fact.featureId());
            out.put((byte) (fact.type().code() | (fact.defaulted() ? FACT_DEFAULTED : 0)));
            switch (fact.type()) {
                case LONG -> out.putLong(fact.value());
                case BOOL -> out.put((byte) fact.value());
                case DISTINCT -> {
                    out.putLong(fact.value());
                    out.put((byte) (fact.saturated() ? 1 : 0));
                }
            }
        }
        putPositions(d.reasons(), out);
        putPositions(d.shadowMatches(), out);
        out.putLong(r.clientTimeMicros());
        out.put((byte) r.metadata().size());
        // sorted, so that the same record always gives the same bytes
        new TreeMap<>(r.metadata()).forEach((key, value) -> {
            putText(key, out);
            putText(value, out);
        });
    }

    private static JournaledDecision getDecision(ByteBuffer in) {
        int flags = in.get();
        long sequence = in.getLong();
        long receiveMicros = in.getLong();
        Checkpoint checkpoint = byCode(Checkpoint.values(), Checkpoint::code, in.get());
        long amountPaise = in.getLong();
        long fingerprint = in.getLong();
        long ruleSetVersion = in.getLong();
        long profileVersion = in.getLong();
        DecisionAction action = byCode(DecisionAction.values(), DecisionAction::code, in.get());
        Fallback fallback = byCode(Fallback.values(), Fallback::code, in.get());
        long latencyMicros = Integer.toUnsignedLong(in.getInt());
        long gatherMicros = Integer.toUnsignedLong(in.getInt());

        String requestId = getText(in);
        String userId = getText(in);
        String payeeId = getText(in);
        String deviceId = getText(in);
        String merchantCategory = getText(in);

        List<ShardTouch> touches = getTouches(in);
        int factCount = Short.toUnsignedInt(in.getShort());
        List<JournaledFact> facts = new ArrayList<>(factCount);
        for (int i = 0; i < factCount; i++) {
            int featureId = Short.toUnsignedInt(in.getShort());
            int typeByte = Byte.toUnsignedInt(in.get());
            JournaledFact.Type type =
                    byCode(JournaledFact.Type.values(), JournaledFact.Type::code, (byte) (typeByte & ~FACT_DEFAULTED));
            long value = type == JournaledFact.Type.BOOL ? in.get() : in.getLong();
            boolean saturated = type == JournaledFact.Type.DISTINCT && in.get() != 0;
            facts.add(new JournaledFact(featureId, type, value, saturated, (typeByte & FACT_DEFAULTED) != 0));
        }
        List<Integer> reasons = getPositions(in);
        List<Integer> shadowMatches = getPositions(in);
        long clientTimeMicros = in.getLong();
        int metadataCount = Byte.toUnsignedInt(in.get());
        Map<String, String> metadata = new HashMap<>();
        for (int i = 0; i < metadataCount; i++) {
            String key = getText(in);
            metadata.put(key, getText(in));
        }
        DecisionRequest request = new DecisionRequest(
                requestId,
                checkpoint,
                userId,
                deviceId,
                payeeId,
                amountPaise,
                merchantCategory,
                (flags & FLAG_DEVICE_IS_NEW) != 0,
                (flags & FLAG_PAYEE_IS_NEW) != 0,
                clientTimeMicros,
                metadata);
        return new JournaledDecision(
                sequence,
                receiveMicros,
                request,
                fingerprint,
                ruleSetVersion,
                profileVersion,
                action,
                fallback,
                (flags & FLAG_RULE_ERROR) != 0,
                latencyMicros,
                gatherMicros,
                touches,
                facts,
                reasons,
                shadowMatches);
    }

    private static void putOutcome(JournaledOutcome o, ByteBuffer out) {
        PaymentOutcome outcome = o.outcome();
        out.put(PAYLOAD_VERSION);
        out.put((byte) (o.hasUnknownShardSeq() ? FLAG_SHARD_SEQ_UNKNOWN : 0));
        out.putLong(o.sequence());
        out.putLong(o.receiveMicros());
        out.putLong(o.ruleSetVersion());
        out.putLong(outcome.eventMicros());
        out.put(outcome.type().code());
        out.putLong(outcome.amountPaise());
        out.putShort((short) outcome.partition());
        out.putLong(outcome.offset());
        putText(outcome.requestId(), out);
        putText(outcome.userId(), out);
        putText(outcome.payeeId(), out);
        putText(outcome.deviceId(), out);
        putTouches(o.shardTouches(), out);
    }

    private static JournaledOutcome getOutcome(ByteBuffer in) {
        in.get(); // flags, only for people
        long sequence = in.getLong();
        long receiveMicros = in.getLong();
        long ruleSetVersion = in.getLong();
        long eventMicros = in.getLong();
        EventType type = byCode(EventType.values(), EventType::code, in.get());
        long amountPaise = in.getLong();
        int partition = Short.toUnsignedInt(in.getShort());
        long offset = in.getLong();
        String requestId = getText(in);
        String userId = getText(in);
        String payeeId = getText(in);
        String deviceId = getText(in);
        return new JournaledOutcome(
                sequence,
                receiveMicros,
                ruleSetVersion,
                new PaymentOutcome(
                        type, requestId, userId, deviceId, payeeId, amountPaise, eventMicros, partition, offset),
                getTouches(in));
    }

    private static void putMerge(JournaledMerge m, ByteBuffer out) {
        out.put(PAYLOAD_VERSION);
        out.put((byte) (m.hasUnknownShardSeq() ? FLAG_SHARD_SEQ_UNKNOWN : 0));
        out.putLong(m.sequence());
        out.putLong(m.receiveMicros());
        out.putLong(m.ruleSetVersion());
        out.putLong(m.eventMicros());
        out.put(m.type().code());
        out.putLong(m.count());
        out.putLong(m.amountPaise());
        putTouches(m.shardTouches(), out);
    }

    private static JournaledMerge getMerge(ByteBuffer in) {
        in.get(); // flags, only for people
        return new JournaledMerge(
                in.getLong(),
                in.getLong(),
                in.getLong(),
                in.getLong(),
                byCode(EventType.values(), EventType::code, in.get()),
                in.getLong(),
                in.getLong(),
                getTouches(in));
    }

    private static void putBackfill(JournaledBackfill b, ByteBuffer out) {
        KeyHistory missed = b.missed();
        CounterSpec counter = missed.counter();
        out.put(PAYLOAD_VERSION);
        out.put((byte) (b.hasUnknownShardSeq() ? FLAG_SHARD_SEQ_UNKNOWN : 0));
        out.putLong(b.sequence());
        out.putLong(b.receiveMicros());
        out.putLong(b.ruleSetVersion());
        out.put(counter.entity().code());
        out.put((byte) counter.kind().ordinal());
        out.put((byte) counter.window().ordinal());
        out.put(counter.event().code());
        out.putLong(missed.keyHash());
        out.putLong(missed.newestMicros());
        out.putShort((short) missed.cells().size());
        for (KeyHistory.Cell cell : missed.cells()) {
            out.putLong(cell.bucket());
            out.putLong(cell.value());
        }
        putTouches(b.shardTouches(), out);
    }

    private static JournaledBackfill getBackfill(ByteBuffer in) {
        in.get(); // flags, only for people
        long sequence = in.getLong();
        long receiveMicros = in.getLong();
        long ruleSetVersion = in.getLong();
        CounterSpec counter = new CounterSpec(
                byCode(EntityType.values(), EntityType::code, in.get()),
                byCode(CounterKind.values(), CounterKind::ordinal, in.get()),
                byCode(Window.values(), Window::ordinal, in.get()),
                byCode(EventType.values(), EventType::code, in.get()));
        long keyHash = in.getLong();
        long newestMicros = in.getLong();
        int count = Short.toUnsignedInt(in.getShort());
        List<KeyHistory.Cell> cells = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            cells.add(new KeyHistory.Cell(in.getLong(), in.getLong()));
        }
        return new JournaledBackfill(
                sequence,
                receiveMicros,
                ruleSetVersion,
                new KeyHistory(counter, keyHash, newestMicros, cells),
                getTouches(in));
    }

    private static void putTouches(List<ShardTouch> touches, ByteBuffer out) {
        out.put((byte) touches.size());
        for (ShardTouch touch : touches) {
            out.putShort((short) touch.shardId());
            out.putLong(touch.shardSeq());
            out.put((byte) touch.keys().size());
            for (ShardTouch.Key key : touch.keys()) {
                out.put(key.entity().code());
                out.putLong(key.keyHash());
            }
        }
    }

    private static List<ShardTouch> getTouches(ByteBuffer in) {
        int touchCount = Byte.toUnsignedInt(in.get());
        List<ShardTouch> touches = new ArrayList<>(touchCount);
        for (int i = 0; i < touchCount; i++) {
            int shardId = Short.toUnsignedInt(in.getShort());
            long shardSeq = in.getLong();
            int keyCount = Byte.toUnsignedInt(in.get());
            List<ShardTouch.Key> keys = new ArrayList<>(keyCount);
            for (int k = 0; k < keyCount; k++) {
                EntityType entity = byCode(EntityType.values(), EntityType::code, in.get());
                keys.add(new ShardTouch.Key(entity, in.getLong()));
            }
            touches.add(new ShardTouch(shardId, shardSeq, keys));
        }
        return touches;
    }

    private static int u32(long value) {
        return (int) Math.clamp(value, 0, 0xFFFF_FFFFL);
    }

    private static void putText(String text, ByteBuffer out) {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        out.putShort((short) utf8.length);
        out.put(utf8);
    }

    private static String getText(ByteBuffer in) {
        byte[] utf8 = new byte[Short.toUnsignedInt(in.getShort())];
        in.get(utf8);
        return new String(utf8, StandardCharsets.UTF_8);
    }

    private static void putPositions(List<Integer> positions, ByteBuffer out) {
        out.putShort((short) positions.size());
        positions.forEach(p -> out.putShort((short) p.intValue()));
    }

    private static List<Integer> getPositions(ByteBuffer in) {
        int count = Short.toUnsignedInt(in.getShort());
        List<Integer> positions = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            positions.add(Short.toUnsignedInt(in.getShort()));
        }
        return positions;
    }

    private static <E extends Enum<E>> E byCode(E[] values, ToIntFunction<E> code, byte wanted) {
        for (E value : values) {
            if (code.applyAsInt(value) == wanted) {
                return value;
            }
        }
        throw new JournalFormatException("unknown code " + wanted + " for "
                + values[0].getDeclaringClass().getSimpleName());
    }
}
