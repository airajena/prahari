package io.github.airajena.prahari.sim.loadgen;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.airajena.prahari.core.Checkpoint;
import io.github.airajena.prahari.core.decision.DecisionAction;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

class OpenLoopSenderTest {

    private static final DecisionRequest REQUEST =
            new DecisionRequest("r", Checkpoint.PAYMENT, "u", "d", "p", 100, "", false, false);
    private static final Answer ANSWER = new Answer(DecisionAction.ALLOW, List.of(), Answer.Source.RULES, 1, 1);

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
        List<CompletableFuture<Answer>> answers = new ArrayList<>();
        // 100 requests over 99 ms, and no answer before the last one is sent.
        for (int i = 0; i < 100; i++) {
            answers.add(sender.send(i * 1_000L, REQUEST));
        }
        assertThat(answers).noneMatch(CompletableFuture::isDone);
        assertThat(sender.waiting()).isEqualTo(100);
        stuck.countDown();
        sender.close();
        assertThat(sender.waiting()).isZero();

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
        CompletableFuture<Answer> first = sender.send(0, REQUEST);
        sender.send(30_000, REQUEST);
        assertThat(System.nanoTime() - from).isGreaterThanOrEqualTo(30_000_000L);
        sender.close();
        assertThat(first).isCompletedExceptionally();
        assertThat(sender.latency().getTotalCount()).isEqualTo(2);
        assertThat(sender.lag().getTotalCount()).isEqualTo(2);
    }

    @Test
    void countsAnswersWithoutRulesAfterTheWarmUp() {
        Answer fallback = new Answer(DecisionAction.REVIEW, List.of(), Answer.Source.FALLBACK, 1, 1);
        Answer none = new Answer(DecisionAction.REVIEW, List.of(), Answer.Source.CLIENT_FALLBACK, 0, 0);
        LatencyTimeline latency = new LatencyTimeline(Duration.ofSeconds(2), Duration.ofSeconds(1));
        LatencyTimeline lag = new LatencyTimeline(Duration.ofSeconds(2), Duration.ofSeconds(1));
        Iterator<Answer> answers =
                List.of(fallback, none, fallback, none, none, ANSWER).iterator();
        OpenLoopSender sender = new OpenLoopSender(request -> answers.next(), latency, lag);
        for (long offset : new long[] {900_000, 950_000, 1_000_000, 1_010_000, 1_020_000, 1_030_000}) {
            sender.send(offset, REQUEST).join();
        }
        sender.close();
        assertThat(sender.fallbacks()).isEqualTo(1);
        assertThat(sender.unanswered()).isEqualTo(2);
        assertThat(sender.errors()).isZero();
        assertThat(sender.latency().getTotalCount()).isEqualTo(4);
    }
}
