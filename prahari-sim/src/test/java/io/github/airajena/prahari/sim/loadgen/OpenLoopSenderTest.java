package io.github.airajena.prahari.sim.loadgen;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.decision.Decision;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.core.decision.Fallback;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

class OpenLoopSenderTest {

    private static final DecisionRequest REQUEST =
            new DecisionRequest("r", Checkpoint.PAYMENT, "u", "d", "p", 100, "", false, false);
    private static final Decision ANSWER = new Decision(1, DecisionAction.ALLOW, List.of(), 1, 1, Fallback.NONE, false);

    @Test
    void keepsSendingWhileTheEngineIsStuckAndCountsTheWait() throws Exception {
        CountDownLatch stuck = new CountDownLatch(1);
        OpenLoopSender sender = new OpenLoopSender(request -> {
            try {
                stuck.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return ANSWER;
        });
        List<CompletableFuture<Decision>> answers = new ArrayList<>();
        // 100 requests over 99 ms, and no answer before the last one is sent.
        for (int i = 0; i < 100; i++) {
            answers.add(sender.send(i * 1_000L, REQUEST));
        }
        assertThat(answers).noneMatch(CompletableFuture::isDone);
        stuck.countDown();
        sender.close();

        assertThat(answers).allMatch(a -> a.join() == ANSWER);
        assertThat(sender.latency().getTotalCount()).isEqualTo(100);
        // The first request waited for the whole run, the median one for half of it.
        assertThat(sender.latency().getMaxValue()).isGreaterThan(98_000_000L);
        assertThat(sender.latency().getValueAtPercentile(50)).isGreaterThan(48_000_000L);
    }

    @Test
    void neverSendsEarlyAndCountsFailedCalls() {
        OpenLoopSender sender = new OpenLoopSender(request -> {
            throw new IllegalStateException("no");
        });
        long from = System.nanoTime();
        CompletableFuture<Decision> first = sender.send(0, REQUEST);
        sender.send(30_000, REQUEST);
        assertThat(System.nanoTime() - from).isGreaterThanOrEqualTo(30_000_000L);
        sender.close();
        assertThat(first).isCompletedExceptionally();
        assertThat(sender.latency().getTotalCount()).isEqualTo(2);
        assertThat(sender.lag().getTotalCount()).isEqualTo(2);
    }
}
