package io.github.airajena.prahari.server.outcomes;

import io.github.airajena.prahari.core.EventType;
import io.github.airajena.prahari.core.decision.OutcomeFeed;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import io.github.airajena.prahari.server.EngineHost;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Reads what became of payments from Kafka and gives it to the engine (03 §14.3).
 *
 * <p>Kafka may give a message twice, but each outcome must count once. So the journal says where to go on after a
 * restart, not Kafka: an outcome and its place in the feed are one journal record, so both survive a crash or
 * neither does. Kafka hears of an outcome only when it is on disk. That is for people who look at the lag, for the
 * messages that nobody can use, and for a start without a journal.
 *
 * <p>Takes all partitions itself instead of joining a consumer group, because only one engine has the counters.
 * If Kafka is away, decisions go on without news (FM-KFK-1).
 */
@Component
public class OutcomeConsumer {

    static final String TOPIC = "payment-outcomes";
    /** Gets the messages that cannot be used, as they were. */
    static final String DEAD_LETTERS = TOPIC + ".dlq";

    private static final Logger LOG = LoggerFactory.getLogger(OutcomeConsumer.class);
    private static final String GROUP = "prahari";
    private static final Duration POLL = Duration.ofMillis(100);
    private static final Duration PAUSE_AFTER_ERROR = Duration.ofSeconds(1);
    private static final long COMMIT_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** After this long without a message, Kafka is asked whether it is still there. */
    private static final long QUIET_NANOS = TimeUnit.SECONDS.toNanos(5);

    private static final Duration ANSWER = Duration.ofSeconds(5);

    private final String servers;
    private final EngineHost host;
    private final BlocklistService blocklist;
    private final OutcomeMetrics metrics;
    private final CountDownLatch stopping = new CountDownLatch(1);
    private Thread thread;

    /** Per partition, the last message that was dealt with, and the last of them that the journal has to get. */
    private final Map<Integer, Long> handled = new HashMap<>();

    private final Map<Integer, Long> journaled = new HashMap<>();
    private final Map<Integer, Long> committed = new HashMap<>();
    private final Set<TopicPartition> assigned = new HashSet<>();

    OutcomeConsumer(
            @Value("${prahari.outcomes.bootstrap-servers}") String servers,
            EngineHost host,
            BlocklistService blocklist,
            OutcomeMetrics metrics) {
        this.servers = servers;
        this.host = host;
        this.blocklist = blocklist;
        this.metrics = metrics;
    }

    /** Starts reading in the background. Does nothing if no Kafka is configured. */
    public synchronized void start() {
        if (servers.isBlank() || isStopping()) {
            return;
        }
        thread = Thread.ofPlatform().name("prahari-outcomes").daemon(true).start(this::run);
    }

    private void run() {
        while (!isStopping()) {
            try (Consumer<byte[], byte[]> consumer = new KafkaConsumer<>(consumerSettings());
                    Producer<byte[], byte[]> deadLetters = new KafkaProducer<>(producerSettings())) {
                read(consumer, deadLetters);
            } catch (InterruptException e) {
                return; // told to stop
            } catch (KafkaException e) {
                LOG.warn("outcome_feed_waits: Kafka does not answer: {}", e.toString());
            } catch (RuntimeException e) {
                if (!isStopping()) {
                    LOG.error("outcome_feed_failed: starting again where the engine is", e);
                }
            }
            pause();
        }
    }

    private void read(Consumer<byte[], byte[]> consumer, Producer<byte[], byte[]> deadLetters) {
        List<PartitionInfo> partitions = consumer.partitionsFor(TOPIC);
        if (partitions.isEmpty()) {
            return; // Kafka is just creating it
        }
        goOn(consumer, partitions);
        long lastCommit = System.nanoTime();
        long lastHeard = lastCommit;
        while (!isStopping()) {
            ConsumerRecords<byte[], byte[]> messages = consumer.poll(POLL);
            if (!messages.isEmpty()) {
                lastHeard = System.nanoTime();
            } else if (System.nanoTime() - lastHeard > QUIET_NANOS) {
                // poll() never says that Kafka is gone. It returns nothing, as if nobody had paid.
                consumer.endOffsets(assigned, ANSWER);
                lastHeard = System.nanoTime();
            }
            for (ConsumerRecord<byte[], byte[]> message : messages) {
                if (!handle(message, deadLetters)) {
                    return;
                }
            }
            metrics.lag(assigned.stream()
                    .mapToLong(partition -> consumer.currentLag(partition).orElse(0))
                    .sum());
            if (System.nanoTime() - lastCommit > COMMIT_NANOS) {
                lastCommit = System.nanoTime();
                commit(consumer);
            }
        }
    }

    /** Continues in every partition behind the last message that is dealt with. */
    private void goOn(Consumer<byte[], byte[]> consumer, List<PartitionInfo> partitions) {
        handled.clear();
        journaled.clear();
        assigned.clear();
        partitions.forEach(partition -> assigned.add(new TopicPartition(TOPIC, partition.partition())));
        consumer.assign(assigned);
        Map<Integer, Long> counted = host.engine().outcomes().positions();
        Map<TopicPartition, OffsetAndMetadata> known = consumer.committed(assigned);
        for (TopicPartition partition : assigned) {
            OffsetAndMetadata last = known.get(partition);
            // Kafka can only be ahead by messages that could not be used, or after the journal was deleted.
            long next =
                    Math.max(counted.getOrDefault(partition.partition(), -1L) + 1, last == null ? 0 : last.offset());
            if (next > 0) {
                consumer.seek(partition, next);
            } else {
                consumer.seekToBeginning(Set.of(partition));
            }
            LOG.info("outcome_feed: reading partition {} from {} on", partition.partition(), next);
        }
    }

    /** Returns {@code false} if it was told to stop before it was done. */
    private boolean handle(ConsumerRecord<byte[], byte[]> message, Producer<byte[], byte[]> deadLetters) {
        PaymentOutcome outcome;
        try {
            outcome = OutcomeMessage.parse(message.value(), message.partition(), message.offset(), Instant.now());
        } catch (OutcomeMessage.UnusableException e) {
            if (!putAside(message, deadLetters, e.getMessage())) {
                return false;
            }
            handled.put(message.partition(), message.offset());
            return true;
        }
        // First the blocklist, because it may be written twice, but the counters may not.
        if (outcome.type() == EventType.FRAUD_CONFIRMED && !block(outcome)) {
            return false;
        }
        if (!host.engine().outcomes().apply(outcome, this::isStopping)) {
            return false;
        }
        handled.put(message.partition(), message.offset());
        journaled.put(message.partition(), message.offset());
        long now = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());
        metrics.counted(outcome, now, OutcomeFeed.isTooOld(outcome.eventMicros(), now));
        return true;
    }

    /** Keeps trying: without its entry, the fraud would never get on the list. */
    private boolean block(PaymentOutcome fraud) {
        while (!isStopping()) {
            try {
                blocklist.block(fraud);
                return true;
            } catch (RuntimeException e) {
                LOG.warn("blocklist_not_saved: the outcome feed waits and tries again: {}", e.toString());
                pause();
            }
        }
        return false;
    }

    /** One bad message must not stop all that come after it (FM-KFK-2). */
    private boolean putAside(ConsumerRecord<byte[], byte[]> message, Producer<byte[], byte[]> deadLetters, String why) {
        while (!isStopping()) {
            try {
                deadLetters
                        .send(new ProducerRecord<>(DEAD_LETTERS, message.key(), message.value()))
                        .get();
                metrics.unusable();
                LOG.error(
                        "outcome_unusable: partition {}, offset {}: {}. It is in {} now",
                        message.partition(),
                        message.offset(),
                        why,
                        DEAD_LETTERS);
                return true;
            } catch (ExecutionException e) {
                LOG.warn("outcome_not_put_aside: the outcome feed waits and tries again: {}", e.toString());
                pause();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** Tells Kafka what nobody has to read again. */
    private void commit(Consumer<byte[], byte[]> consumer) {
        Map<Integer, Long> onDisk = host.outcomesOnDisk();
        Map<TopicPartition, OffsetAndMetadata> done = new HashMap<>();
        handled.forEach((partition, last) -> {
            Long needsDisk = journaled.get(partition);
            long safe = onDisk.getOrDefault(partition, -1L);
            long upTo = needsDisk == null || needsDisk <= safe ? last : safe;
            if (upTo >= 0 && upTo != committed.getOrDefault(partition, -1L)) {
                committed.put(partition, upTo);
                done.put(new TopicPartition(TOPIC, partition), new OffsetAndMetadata(upTo + 1));
            }
        });
        if (!done.isEmpty()) {
            consumer.commitAsync(done, (_, error) -> {
                if (error != null) {
                    committed.clear(); // try again
                }
            });
        }
    }

    private boolean isStopping() {
        return stopping.getCount() == 0;
    }

    private void pause() {
        try {
            var _ = stopping.await(PAUSE_AFTER_ERROR.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Spring calls this before the engine stops, because this bean needs the engine. */
    @PreDestroy
    synchronized void stop() throws InterruptedException {
        stopping.countDown();
        if (thread != null) {
            thread.join(TimeUnit.SECONDS.toMillis(5));
            thread.interrupt(); // a call that waits for Kafka
            thread.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    private Map<String, Object> consumerSettings() {
        return Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                servers,
                ConsumerConfig.GROUP_ID_CONFIG,
                GROUP,
                ConsumerConfig.CLIENT_ID_CONFIG,
                "prahari-outcomes",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                false,
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                ByteArrayDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                ByteArrayDeserializer.class);
    }

    private Map<String, Object> producerSettings() {
        return Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                servers,
                ProducerConfig.CLIENT_ID_CONFIG,
                "prahari-dead-letters",
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                ByteArraySerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                ByteArraySerializer.class);
    }
}
