package io.github.airajena.prahari.core.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;

/** The bytes of one record (06 §3.4 and §3.5). */
class RecordCodecTest {

    private static JournaledEvent decode(byte[] bytes) {
        ByteBuffer in = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        assertThat(RecordCodec.validRecordAt(in, 0)).isEqualTo(bytes.length);
        return RecordCodec.decode(in, 0);
    }

    /** Spelled out by hand from the document. If this fails, old journals can no longer be read. */
    @Test
    void aKnownRecordHasExactlyTheDocumentedBytes() {
        JournaledDecision d = new JournaledDecision(
                0x0102030405060708L,
                0x1112131415161718L,
                new DecisionRequest(
                        "r1", Checkpoint.PAYMENT, "U1", "D1", "P9", 500, "", true, false, 9, Map.of("k", "v")),
                -1,
                3,
                4,
                DecisionAction.BLOCK,
                Fallback.NONE,
                true,
                150,
                90,
                List.of(new ShardTouch(2, 7, List.of(new ShardTouch.Key(EntityType.PAIR, 1)))),
                List.of(
                        new JournaledFact(0, JournaledFact.Type.LONG, 4, false, false),
                        new JournaledFact(1, JournaledFact.Type.BOOL, 1, false, true),
                        new JournaledFact(2, JournaledFact.Type.DISTINCT, 37, true, false)),
                List.of(5, 256),
                List.of(6));
        String payload = """
                01 09
                0807060504030201 1817161514131211 01 f401000000000000 ffffffffffffffff
                0300000000000000 0400000000000000 04 00 96000000 5a000000
                0200 7231  0200 5531  0200 5039  0200 4431  0000
                01 0200 0700000000000000 01 04 0100000000000000
                0300 0000 01 0400000000000000  0100 82 01  0200 04 2500000000000000 01
                0200 0500 0001  0100 0600
                0900000000000000
                01 0100 6b 0100 76
                """.replaceAll("\\s", "");
        String body = "01" + payload;
        ByteBuffer framed = ByteBuffer.allocate(4 + body.length() / 2).order(ByteOrder.LITTLE_ENDIAN);
        framed.putInt(body.length() / 2).put(HexFormat.of().parseHex(body));
        CRC32C crc = new CRC32C();
        crc.update(framed.array());
        byte[] bytes = Journals.encoded(d);

        assertThat(HexFormat.of().formatHex(bytes, 0, bytes.length - 4))
                .isEqualTo(HexFormat.of().formatHex(framed.array()));
        assertThat(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(bytes.length - 4))
                .isEqualTo((int) crc.getValue());
        assertThat(decode(bytes)).isEqualTo(d);
    }

    @Test
    void randomRecordsSurviveARoundTrip() {
        Random random = new Random(42);
        for (int i = 0; i < 5_000; i++) {
            JournaledDecision d = random(random);
            assertThat(decode(Journals.encoded(d))).isEqualTo(d);
        }
    }

    @Test
    void aMergeSurvivesARoundTrip() {
        JournaledMerge merge = new JournaledMerge(
                1L << 60,
                1_766_000_000_000_001L,
                7,
                1_765_999_999_000_000L,
                EventType.ADD_PAYEE,
                3_000_000_000L,
                1L << 50,
                List.of(new ShardTouch(3, 99, List.of(new ShardTouch.Key(EntityType.PAYEE, -5)))));
        byte[] bytes = Journals.encoded(merge);
        assertThat(decode(bytes)).isEqualTo(merge);
        assertThat(RecordCodec.receiveMicros(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), 0))
                .as("at the same place as in a decision")
                .isEqualTo(merge.receiveMicros());
    }

    @Test
    void theBiggestBackfillSurvivesARoundTrip() {
        for (CounterKind kind : CounterKind.values()) {
            CounterSpec counter = new CounterSpec(EntityType.PAYEE, kind, Window.ONE_DAY, EventType.CHARGEBACK);
            List<KeyHistory.Cell> cells = LongStream.range(0, KeyHistory.MAX_CELLS)
                    .mapToObj(i -> new KeyHistory.Cell(i, -i))
                    .toList();
            JournaledBackfill backfill = new JournaledBackfill(
                    1L << 60,
                    1_766_000_000_000_001L,
                    7,
                    new KeyHistory(counter, -5, 1_765_999_999_000_000L, cells),
                    List.of(new ShardTouch(3, 99, List.of(new ShardTouch.Key(EntityType.PAYEE, -5)))));
            byte[] bytes = Journals.encoded(backfill);
            assertThat(decode(bytes)).isEqualTo(backfill);
            assertThat(RecordCodec.receiveMicros(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), 0))
                    .as("at the same place as in a decision")
                    .isEqualTo(backfill.receiveMicros());
        }
    }

    /** The example of 06 §3.7, byte by byte. */
    @Test
    void anOutcomeHasTheDocumentedBytes() {
        JournaledOutcome outcome = new JournaledOutcome(
                10,
                1_766_000_000_000_001L,
                7,
                new PaymentOutcome(
                        EventType.CHARGEBACK, "r1", "U1", "", "P9", 5_000, 1_765_999_999_000_000L, 3, 1L << 40),
                List.of(new ShardTouch(2, 99, List.of(new ShardTouch.Key(EntityType.PAYEE, 1)))));
        String payload = """
                01 00
                0a00000000000000 0160acea2a460600 0700000000000000
                c01d9dea2a460600 05 8813000000000000 0300 0000000000010000
                0200 7231  0200 5531  0200 5039  0000
                01 0200 6300000000000000 01 03 0100000000000000
                """.replaceAll("\\s", "");
        byte[] bytes = Journals.encoded(outcome);
        assertThat(HexFormat.of().formatHex(bytes, 5, bytes.length - 4)).isEqualTo(payload);
        assertThat(bytes[4]).as("record type").isEqualTo((byte) 2);
        assertThat(decode(bytes)).isEqualTo(outcome);
    }

    @Test
    void outcomesSurviveARoundTrip() {
        Random random = new Random(43);
        List<EventType> types =
                Arrays.stream(EventType.values()).filter(EventType::isOutcome).toList();
        for (int i = 0; i < 1_000; i++) {
            JournaledDecision any = random(random);
            JournaledOutcome outcome = new JournaledOutcome(
                    any.sequence(),
                    any.receiveMicros(),
                    any.ruleSetVersion(),
                    new PaymentOutcome(
                            types.get(random.nextInt(types.size())),
                            text(random),
                            text(random),
                            text(random),
                            text(random),
                            random.nextLong(),
                            random.nextLong(),
                            random.nextInt(65_536),
                            random.nextLong() >>> 1),
                    any.shardTouches());
            assertThat(decode(Journals.encoded(outcome))).isEqualTo(outcome);
        }
    }

    static JournaledDecision random(Random random) {
        Map<String, String> metadata = new HashMap<>();
        for (int i = random.nextInt(4); i > 0; i--) {
            metadata.put(text(random), text(random));
        }
        List<ShardTouch> touches = new ArrayList<>();
        for (int i = random.nextInt(5); i > 0; i--) {
            List<ShardTouch.Key> keys = new ArrayList<>();
            for (int k = 1 + random.nextInt(4); k > 0; k--) {
                keys.add(new ShardTouch.Key(pick(EntityType.values(), random), random.nextLong()));
            }
            touches.add(new ShardTouch(
                    random.nextInt(65_536), random.nextInt(5) == 0 ? -1 : random.nextLong() >>> 1, keys));
        }
        List<JournaledFact> facts = new ArrayList<>();
        for (int i = random.nextInt(20); i > 0; i--) {
            JournaledFact.Type type = pick(JournaledFact.Type.values(), random);
            facts.add(new JournaledFact(
                    random.nextInt(65_536),
                    type,
                    type == JournaledFact.Type.BOOL ? random.nextInt(2) : random.nextLong(),
                    type == JournaledFact.Type.DISTINCT && random.nextBoolean(),
                    random.nextBoolean()));
        }
        return new JournaledDecision(
                random.nextLong(),
                random.nextLong(),
                new DecisionRequest(
                        text(random),
                        pick(Checkpoint.values(), random),
                        text(random),
                        text(random),
                        text(random),
                        random.nextLong() >>> 1,
                        text(random),
                        random.nextBoolean(),
                        random.nextBoolean(),
                        random.nextLong(),
                        metadata),
                random.nextLong(),
                random.nextLong(),
                random.nextLong(),
                pick(DecisionAction.values(), random),
                pick(Fallback.values(), random),
                random.nextBoolean(),
                random.nextLong(1L << 32),
                random.nextLong(1L << 32),
                touches,
                facts,
                random.ints(random.nextInt(4), 0, 65_536).boxed().toList(),
                random.ints(random.nextInt(4), 0, 65_536).boxed().toList());
    }

    private static <T> T pick(T[] values, Random random) {
        return values[random.nextInt(values.length)];
    }

    private static String text(Random random) {
        String alphabet = "abcXYZ019-_:é₹😀 ";
        int[] codePoints = alphabet.codePoints().toArray();
        StringBuilder out = new StringBuilder();
        for (int i = random.nextInt(30); i > 0; i--) {
            out.appendCodePoint(codePoints[random.nextInt(codePoints.length)]);
        }
        return out.toString();
    }

    @Test
    void theLargestPossibleRequestWithEveryRuleMatchingStillFits() {
        String wide = "₹".repeat(DecisionRequest.MAX_TEXT_LENGTH); // 3 bytes per character
        JournaledDecision d = new JournaledDecision(
                1,
                1,
                new DecisionRequest(
                        wide, Checkpoint.PAYMENT, wide, wide, wide, 1, wide, true, true, 1, Journals.bigMetadata("₹")),
                1,
                1,
                1,
                DecisionAction.BLOCK,
                Fallback.NONE,
                false,
                1,
                1,
                List.of(),
                IntStream.range(0, 80)
                        .mapToObj(i -> new JournaledFact(i, JournaledFact.Type.DISTINCT, 1, true, false))
                        .toList(),
                IntStream.range(0, 500).boxed().toList(),
                List.of());
        assertThat(decode(Journals.encoded(d))).isEqualTo(d);
        assertThatThrownBy(
                        () -> new DecisionRequest(wide + "x", Checkpoint.PAYMENT, "U", "D", "P", 1, "", false, false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anyFlippedBitIsNoticed() {
        byte[] good = Journals.encoded(Journals.decision(1));
        for (int bit = 0; bit < good.length * 8; bit++) {
            byte[] bad = good.clone();
            bad[bit / 8] ^= (byte) (1 << bit % 8);
            assertThat(RecordCodec.validRecordAt(ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN), 0))
                    .as("bit %d", bit)
                    .isEqualTo(-1);
        }
    }

    @Test
    void fieldsAddedByANewerBuildAreSkippedButANewPayloadVersionIsRefused() {
        JournaledDecision d = Journals.decision(1);
        byte[] bytes = Journals.encoded(d);
        assertThat(decode(reframe(bytes, 7, -1))).isEqualTo(d);
        assertThatThrownBy(() -> decode(reframe(bytes, 0, 2)))
                .isInstanceOf(JournalFormatException.class)
                .hasMessageContaining("payload version 2");
    }

    /** Adds bytes at the end of the payload and optionally changes its version, with a correct checksum. */
    static byte[] reframe(byte[] record, int extra, int version) {
        ByteBuffer out = ByteBuffer.allocate(record.length + extra).order(ByteOrder.LITTLE_ENDIAN);
        out.put(record, 0, record.length - 4).position(out.capacity() - 4);
        out.putInt(0, out.capacity() - RecordCodec.FRAME_BYTES);
        if (version >= 0) {
            out.put(5, (byte) version);
        }
        out.putInt(RecordCodec.checksum(out, 0, out.capacity() - 4));
        return out.array();
    }
}
