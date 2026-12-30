package io.github.airajena.prahari.server;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.kafka.KafkaContainer;

/** One real Kafka for all tests of a JVM. Every test gets empty topics. Skips the test where Docker is missing. */
final class TestKafka implements AutoCloseable {

    static final String TOPIC = "payment-outcomes";
    static final String DEAD_LETTERS = "payment-outcomes.dlq";
    static final int PARTITIONS = 3;

    /** The same image as in deploy/docker-compose.yml. */
    private static KafkaContainer container;

    private final KafkaProducer<String, String> producer;
    private final List<Future<RecordMetadata>> sent = new ArrayList<>();

    TestKafka() throws Exception {
        container();
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", servers()))) {
            for (String group : admin.listGroups().all().get().stream()
                    .map(g -> g.groupId())
                    .toList()) {
                admin.deleteConsumerGroups(List.of(group)).all().get();
            }
            admin.deleteTopics(admin.listTopics().names().get()).all().get();
            for (int tries = 0; ; tries++) {
                try { // a deleted topic needs a moment to go
                    admin.createTopics(List.of(
                                    new NewTopic(TOPIC, PARTITIONS, (short) 1),
                                    new NewTopic(DEAD_LETTERS, 1, (short) 1)))
                            .all()
                            .get();
                    break;
                } catch (ExecutionException e) {
                    if (tries == 50) {
                        throw e;
                    }
                    Thread.sleep(100);
                }
            }
        }
        producer = new KafkaProducer<>(properties(), new StringSerializer(), new StringSerializer());
    }

    static synchronized KafkaContainer container() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "needs Docker");
        assumeTrue(System.getenv("PRAHARI_TEST_DB_URL") == null, "no Linux containers here");
        if (container == null) {
            container = new KafkaContainer("apache/kafka:4.4.0").withEnv("KAFKA_HEAP_OPTS", "-Xms256m -Xmx384m");
            container.start();
        }
        return container;
    }

    static String servers() {
        return container.getBootstrapServers();
    }

    private static Properties properties() {
        Properties properties = new Properties();
        properties.put("bootstrap.servers", servers());
        return properties;
    }

    /** The setting that makes a server read from here. */
    static String setting() {
        return "--prahari.outcomes.bootstrap-servers=" + servers();
    }

    void send(String key, String message) {
        sent.add(producer.send(new ProducerRecord<>(TOPIC, key, message)));
    }

    /** Waits until Kafka has everything that was sent. */
    void flush() throws Exception {
        for (Future<RecordMetadata> one : sent) {
            one.get(30, TimeUnit.SECONDS);
        }
        sent.clear();
    }

    /** All messages that were put aside, once there are {@code count}. */
    static List<String> deadLetters(int count) {
        try (KafkaConsumer<String, String> consumer =
                new KafkaConsumer<>(properties(), new StringDeserializer(), new StringDeserializer())) {
            List<TopicPartition> all = List.of(new TopicPartition(DEAD_LETTERS, 0));
            consumer.assign(all);
            consumer.seekToBeginning(all);
            List<String> found = new ArrayList<>();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (found.size() < count && System.nanoTime() < deadline) {
                for (ConsumerRecord<String, String> message : consumer.poll(Duration.ofMillis(200))) {
                    found.add(message.value());
                }
            }
            return found;
        }
    }

    /** Where Kafka itself would let the server go on, per partition. */
    static long committed(int partition) throws Exception {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", servers()))) {
            var offsets = admin.listConsumerGroupOffsets("prahari")
                    .partitionsToOffsetAndMetadata()
                    .get();
            var offset = offsets.get(new TopicPartition(TOPIC, partition));
            return offset == null ? 0 : offset.offset();
        }
    }

    @Override
    public void close() {
        producer.close();
    }
}
