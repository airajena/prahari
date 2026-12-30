package io.github.airajena.prahari.core.shard;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.snapshot.SnapshotOutput;
import io.github.airajena.prahari.core.snapshot.SnapshotOutput.State;
import io.github.airajena.prahari.core.snapshot.TestSnapshots;
import org.junit.jupiter.api.Test;

class ShardSnapshotTest {

    private static final long T0 = 1_766_000_000_000_000L;
    private static final CounterLayout LAYOUT = Layouts.full();

    private final Shard shard = shard();
    private final ShardRequest request = new ShardRequest(7, LAYOUT);

    private static Shard shard() {
        return new Shard(3, LAYOUT, QueueType.DEFAULT.create(16));
    }

    private void event(Shard to, long key) {
        request.event(T0 + key, Checkpoint.PAYMENT, 100, key).addKey(EntityType.USER, key);
        to.offer(request);
        to.processOne();
    }

    @Test
    void itShowsTheShardBetweenTwoMessagesAndHoldsNobodyUp() {
        for (int i = 0; i < 2_000; i++) {
            event(shard, i);
        }
        SnapshotOutput out = TestSnapshots.output(5, 4, 3);
        shard.snapshot(out);
        assertThat(out.state()).isEqualTo(State.WAITING);
        int steps = 0;
        while (shard.processOne()) {
            steps++;
            if (steps == 2) {
                event(shard, 1); // now in the middle of it
            }
        }
        assertThat(steps).as("one page at a time").isGreaterThanOrEqualTo(2_000 / 256);
        assertThat(out.state()).isEqualTo(State.DONE);
        assertThat(TestSnapshots.header(out).shardSeq()).isEqualTo(2_000);
        assertThat(TestSnapshots.header(out).layoutVersion()).isEqualTo(7);
        assertThat(TestSnapshots.header(out).keys()).containsExactly(2_000, 0, 0, 0);

        Shard restored = shard();
        restored.restore(TestSnapshots.header(out), TestSnapshots.input(out));
        assertThat(restored.keyCount()).isEqualTo(2_000);
        assertThat(restored.state().layoutVersion()).isEqualTo(7);
        event(restored, 1);
        assertThat(request.shardSeq()).isEqualTo(2_001);
        assertThat(request.value(0, 0)).as("payments before this one").isEqualTo(1);
    }

    /** A shard that never has a quiet moment still gets there. */
    @Test
    void aBusyShardFinishesItToo() {
        for (int i = 0; i < 5_000; i++) {
            event(shard, i);
        }
        SnapshotOutput out = TestSnapshots.output(5, 4, 3);
        shard.snapshot(out);
        for (int i = 0; out.state() != State.DONE; i++) {
            assertThat(i).as("messages").isLessThan(1_000);
            event(shard, i % 10);
        }
    }

    @Test
    void aChangeOfTheCountersEndsIt() {
        for (int i = 0; i < 1_000; i++) {
            event(shard, i);
        }
        SnapshotOutput out = TestSnapshots.output(5, 4, 3);
        shard.snapshot(out);
        shard.processOne();
        assertThat(out.state()).isEqualTo(State.COPYING);
        CounterLayout fewer = new CounterLayout(LAYOUT.specs().subList(0, 1));
        shard.offer(
                new ShardRequest(8, fewer).event(T0, Checkpoint.PAYMENT, 1, 1).addKey(EntityType.USER, 1));
        shard.processOne();
        assertThat(out.state()).isEqualTo(State.ABORTED);

        SnapshotOutput next = TestSnapshots.output(5, 4, 3);
        shard.snapshot(next);
        while (shard.processOne()) {
            // until it is copied
        }
        assertThat(next.state()).isEqualTo(State.DONE);
        assertThat(TestSnapshots.header(next).layout()).isEqualTo(fewer);
        Shard restored = shard();
        restored.restore(TestSnapshots.header(next), TestSnapshots.input(next));
        assertThat(restored.keyCount()).isEqualTo(1_000);
    }
}
