package io.github.airajena.prahari.core.snapshot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.CounterKind;
import io.github.airajena.prahari.core.counter.CounterSpec;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.counter.Window;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.shard.CounterLayout;
import io.github.airajena.prahari.core.shard.Shard;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.core.shard.ShardRequest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SnapshotWriterTest {

    private static final long T0 = 1_766_000_000_000_000L;

    private static final CounterLayout LAYOUT = new CounterLayout(List.of(
            new CounterSpec(EntityType.USER, CounterKind.COUNT, Window.ONE_DAY, Checkpoint.PAYMENT),
            new CounterSpec(EntityType.PAYEE, CounterKind.DISTINCT, Window.ONE_HOUR, Checkpoint.ADD_PAYEE)));

    @TempDir
    Path dir;

    private final ShardGroup shards = new ShardGroup(2, LAYOUT, QueueType.DEFAULT, 64);
    private final List<SnapshotHeader> taken = new CopyOnWriteArrayList<>();
    private final List<Exception> failures = new CopyOnWriteArrayList<>();
    private final SnapshotListener listener = new SnapshotListener() {
        @Override
        public void taken(SnapshotHeader header, long bytes, long copyNanos, long longestHoldNanos, long tookNanos) {
            assertThat(copyNanos).isBetween(longestHoldNanos, tookNanos);
            assertThat(bytes).isPositive();
            taken.add(header);
        }

        @Override
        public void failed(int shardId, Exception error) {
            failures.add(error);
        }
    };

    @AfterEach
    void stop() {
        shards.close();
    }

    private SnapshotWriter writer(Duration interval) {
        return new SnapshotWriter(shards, dir, interval, 42, listener);
    }

    private void event(int shard, long key) {
        ShardRequest request =
                new ShardRequest(1, LAYOUT).event(T0, Checkpoint.PAYMENT, 1, 1).addKey(EntityType.USER, key);
        assertThat(shards.shard(shard).offer(request)).isTrue();
        request.awaitReply();
    }

    private List<String> files(int shard) throws IOException {
        try (Stream<Path> files = Files.list(dir.resolve("shard-0" + shard))) {
            return files.map(f -> f.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void keepsTheTwoNewestAndSkipsShardsWithoutNews() throws IOException {
        shards.start();
        SnapshotWriter writer = writer(Duration.ofDays(1));
        writer.takeAll();
        assertThat(taken).as("nothing has happened yet").isEmpty();
        for (int i = 1; i <= 4; i++) {
            event(1, i);
            writer.takeAll();
        }
        assertThat(failures).isEmpty();
        assertThat(taken).extracting(SnapshotHeader::shardId).containsExactly(1, 1, 1, 1);
        assertThat(taken).extracting(SnapshotHeader::shardSeq).containsExactly(1L, 2L, 3L, 4L);
        assertThat(files(1))
                .containsExactly(
                        "snap-0000000000000042-000000000000003.snap", "snap-0000000000000042-000000000000004.snap");
        assertThat(SnapshotFile.shards(dir)).containsExactly(1);
        assertThat(SnapshotFile.list(dir, 1).getFirst()).hasFileName("snap-0000000000000042-000000000000004.snap");
    }

    @Test
    void theFileGivesBackTheShard() throws IOException {
        SnapshotWriter writer = writer(Duration.ofDays(1));
        shards.start();
        for (int i = 0; i < 1_000; i++) {
            event(0, i);
        }
        event(0, 5);
        writer.takeAll();
        try (SnapshotFile file = SnapshotFile.open(SnapshotFile.list(dir, 0).getFirst())) {
            assertThat(file.header()).isEqualTo(taken.getFirst());
            assertThat(file.header())
                    .isEqualTo(new SnapshotHeader(42, 2, 0, 1_001, T0, 1, LAYOUT, List.of(1_000, 0, 0, 0), List.of()));
            Shard restored = new Shard(0, LAYOUT, QueueType.DEFAULT.create(2));
            file.loadInto(restored);
            ShardRequest request = new ShardRequest(1, LAYOUT)
                    .event(T0, Checkpoint.PAYMENT, 1, 1)
                    .addKey(EntityType.USER, 5);
            restored.offer(request);
            restored.processOne();
            assertThat(request.value(0, 0)).isEqualTo(2);
        }
    }

    @Test
    void anyDamageIsNoticed() throws IOException {
        SnapshotWriter writer = writer(Duration.ofDays(1));
        shards.start();
        event(0, 1);
        event(0, 2);
        writer.takeAll();
        Path file = SnapshotFile.list(dir, 0).getFirst();
        byte[] good = Files.readAllBytes(file);
        for (int i = 0; i < good.length; i++) {
            byte[] bad = good.clone();
            bad[i] ^= 0x10;
            Files.write(file, bad);
            assertThatThrownBy(() -> SnapshotFile.open(file)).as("byte %d", i).isInstanceOf(IOException.class);
        }
        for (int length = 0; length < good.length; length++) {
            Files.write(file, java.util.Arrays.copyOf(good, length));
            assertThatThrownBy(() -> SnapshotFile.open(file))
                    .as("cut at %d", length)
                    .isInstanceOf(IOException.class);
        }
        Files.write(file, good);
        SnapshotFile.open(file).close();
    }

    @Test
    void worksOnItsOwnThreadAndCleansUpAfterACrash() throws Exception {
        Path leftover = Files.createDirectories(dir.resolve("shard-00")).resolve("snap-1-2.snap.tmp");
        Files.write(leftover, new byte[10]);
        shards.start();
        try (SnapshotWriter writer = writer(Duration.ofMillis(5))) {
            writer.start();
            long deadline = System.nanoTime() + 20_000_000_000L;
            for (long key = 0;
                    taken.stream().map(SnapshotHeader::shardId).distinct().count() < 2;
                    key++) {
                assertThat(System.nanoTime()).as("time is up").isLessThan(deadline);
                event(0, key);
                event(1, key);
            }
        }
        assertThat(leftover).doesNotExist();
        assertThat(failures).isEmpty();
        assertThat(files(0)).noneMatch(name -> name.endsWith(".tmp"));
    }

    @Test
    void aFullDiskOrADeadShardIsReportedAndLeavesNothingBehind() throws IOException {
        Files.write(dir.resolve("shard-00"), new byte[1]); // a file where the directory belongs
        SnapshotWriter writer = writer(Duration.ofDays(1));
        shards.start();
        event(0, 1);
        event(1, 1);
        writer.takeAll();
        assertThat(failures).hasSize(1);
        assertThat(taken).extracting(SnapshotHeader::shardId).containsExactly(1);

        event(1, 2);
        shards.close();
        writer.takeAll(); // does not wait for a shard that will not answer
        assertThat(taken).hasSize(1);
    }

    /** The numbers in the file are positions in these enums. */
    @Test
    void theOrderOfTheEnumsIsPartOfTheFormat() {
        assertThat(CounterKind.values()).containsExactly(CounterKind.COUNT, CounterKind.SUM, CounterKind.DISTINCT);
        assertThat(Window.values()).containsExactly(Window.ONE_MINUTE, Window.ONE_HOUR, Window.ONE_DAY);
        assertThat(EntityType.values())
                .containsExactly(EntityType.USER, EntityType.DEVICE, EntityType.PAYEE, EntityType.PAIR);
    }
}
