package io.github.airajena.prahari.core.journal;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.Fallback;
import io.github.airajena.prahari.core.decision.ShardTouch;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Helpers for the journal tests. */
final class Journals {

    /** 2025-12-17T19:00:00Z, a full hour. */
    static final long HOUR = 1_765_998_000_000_000L;

    private Journals() {}

    /** Everything one read of a journal reports. */
    static final class Contents implements JournalReader.Visitor {
        final List<JournaledDecision> decisions = new ArrayList<>();
        final List<JournalReader.Damage> damage = new ArrayList<>();
        final List<String> files = new ArrayList<>();
        final List<Long> boots = new ArrayList<>();

        @Override
        public void segment(String file, long bootId, int shardCount) {
            files.add(file);
            boots.add(bootId);
        }

        @Override
        public void decision(JournaledDecision decision) {
            decisions.add(decision);
        }

        @Override
        public void damage(JournalReader.Damage d) {
            damage.add(d);
        }

        List<Long> sequences() {
            return decisions.stream().map(JournaledDecision::sequence).toList();
        }
    }

    static Contents read(Path dir) throws IOException {
        Contents contents = new Contents();
        new JournalReader(dir).read(contents);
        return contents;
    }

    static JournaledDecision decision(long sequence) {
        return new JournaledDecision(
                sequence,
                HOUR + sequence,
                new DecisionRequest(
                        "req-" + sequence, Checkpoint.PAYMENT, "U1", "D1", "P9", 12_345, "5411", true, false),
                77,
                3,
                4,
                DecisionAction.REVIEW,
                Fallback.NONE,
                false,
                150,
                90,
                List.of(new ShardTouch(2, 1_000 + sequence, List.of(new ShardTouch.Key(EntityType.USER, -5)))),
                List.of(new JournaledFact(1, JournaledFact.Type.DISTINCT, 37, true, false)),
                List.of(4),
                List.of());
    }

    static byte[] encoded(JournaledDecision d) {
        ByteBuffer out = ByteBuffer.allocate(RecordCodec.MAX_RECORD_BYTES + 100).order(ByteOrder.LITTLE_ENDIAN);
        RecordCodec.encode(d, out);
        byte[] bytes = new byte[out.position()];
        out.flip().get(bytes);
        return bytes;
    }

    /** Writes a segment by hand. Returns the offset at which each record starts, then the file size. */
    static List<Long> segment(Path dir, SegmentName name, long bootId, JournaledDecision... decisions)
            throws IOException {
        ByteBuffer header = ByteBuffer.allocate(SegmentHeader.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        new SegmentHeader(name.hourStartMicros(), name.hourStartMicros(), bootId, 4).encode(header);
        java.io.ByteArrayOutputStream file = new java.io.ByteArrayOutputStream();
        file.writeBytes(header.array());
        List<Long> offsets = new ArrayList<>();
        for (JournaledDecision d : decisions) {
            offsets.add((long) file.size());
            file.writeBytes(encoded(d));
        }
        offsets.add((long) file.size());
        Files.write(name.in(dir), file.toByteArray());
        return offsets;
    }

    static JournaledDecision[] decisions(int from, int to) {
        List<JournaledDecision> out = new ArrayList<>();
        for (int i = from; i < to; i++) {
            out.add(decision(i));
        }
        return out.toArray(new JournaledDecision[0]);
    }

    static Map<String, String> bigMetadata(String character) {
        Map<String, String> metadata = new java.util.HashMap<>();
        for (int i = 0; i < DecisionRequest.MAX_METADATA_ENTRIES; i++) {
            String key = (char) ('a' + i) + character.repeat(DecisionRequest.MAX_TEXT_LENGTH - 1);
            metadata.put(key, character.repeat(DecisionRequest.MAX_TEXT_LENGTH));
        }
        return metadata;
    }
}
