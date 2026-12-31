package io.github.airajena.prahari.sim.loadgen;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.decision.DecisionRequest;
import io.github.airajena.prahari.sim.traffic.Aftermath;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;

/** Writes the outcomes of payments to Kafka, each at its time, as a payment system would (05 §4). */
public final class OutcomeSender implements AutoCloseable {

    public static final String TOPIC = "payment-outcomes";

    private final KafkaProducer<String, String> kafka;
    private final ScheduledThreadPoolExecutor timer;
    private final AtomicLong planned = new AtomicLong();
    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    /** @param servers host:port of Kafka */
    public OutcomeSender(String servers) {
        kafka = new KafkaProducer<>(
                Map.of(
                        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                        servers,
                        ProducerConfig.CLIENT_ID_CONFIG,
                        "prahari-sim",
                        ProducerConfig.MAX_BLOCK_MS_CONFIG,
                        5_000,
                        ProducerConfig.LINGER_MS_CONFIG,
                        5),
                new StringSerializer(),
                new StringSerializer());
        kafka.partitionsFor(TOPIC); // fails now, and not during the run, if there is no Kafka
        timer = new ScheduledThreadPoolExecutor(
                1, Thread.ofPlatform().daemon(true).name("outcomes").factory());
        timer.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    /** Sends what becomes of a payment that was answered now. */
    public void plan(DecisionRequest payment, List<Aftermath> aftermath) {
        Instant now = Instant.now();
        for (Aftermath next : aftermath) {
            planned.incrementAndGet();
            timer.schedule(
                    () -> send(payment, next.type(), now.plus(next.happensAfter())),
                    next.heardAfter().toMillis(),
                    TimeUnit.MILLISECONDS);
        }
    }

    /** Sends one outcome now, without waiting for Kafka. */
    public void send(DecisionRequest payment, EventType type, Instant happened) {
        try {
            // The key keeps the outcomes of one user in order.
            kafka.send(
                    new ProducerRecord<>(TOPIC, payment.userId(), json(payment, type, happened)),
                    (_, error) -> (error == null ? sent : failed).incrementAndGet());
        } catch (RuntimeException e) {
            failed.incrementAndGet();
        }
    }

    /** IDs have no character that JSON would have to escape. */
    static String json(DecisionRequest payment, EventType type, Instant happened) {
        return """
                {"requestId":"%s","outcome":"%s","eventTime":"%s","userId":"%s","deviceId":"%s","payeeId":"%s",\
                "amountPaise":%d}""".formatted(
                        payment.requestId(),
                        type,
                        happened.truncatedTo(ChronoUnit.MILLIS),
                        payment.userId(),
                        payment.deviceId(),
                        payment.payeeId(),
                        payment.amountPaise());
    }

    /** Waits until the last payments are settled. Frauds that nobody reported by then stay unreported. */
    @Override
    public void close() {
        try {
            Thread.sleep(Aftermath.SETTLED);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        timer.shutdown();
        kafka.close();
    }

    /** Call after {@link #close}. */
    public String summary() {
        return "outcomes sent %,d, failed %,d, not reported before the end %,d"
                .formatted(sent.get(), failed.get(), planned.get() - sent.get() - failed.get());
    }
}
