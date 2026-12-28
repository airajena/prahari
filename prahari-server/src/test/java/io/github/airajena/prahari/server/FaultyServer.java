package io.github.airajena.prahari.server;

import io.github.airajena.prahari.core.FaultHooks;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import org.springframework.boot.SpringApplication;

/** Prahari with a fault that a test asks for through a system property. */
final class FaultyServer {

    private FaultyServer() {}

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(PrahariServer.class);
        application.addInitializers(context -> context.getBeanFactory().registerSingleton("faultHooks", hooks()));
        PrahariServer.start(application, args);
    }

    private static FaultHooks hooks() {
        String killFile = System.getProperty("faulty.killShardWhenExists");
        if (killFile != null) {
            Path file = Path.of(killFile);
            return new FaultHooks() {
                @Override
                public void beforeShardApply(int shardId) {
                    if (Files.exists(file)) {
                        throw new StackOverflowError("asked for by the test");
                    }
                }
            };
        }
        int slowInMillion = Integer.getInteger("faulty.slowInMillion");
        long longestNanos = Long.getLong("faulty.longestMillis") * 1_000_000;
        return new FaultHooks() {
            @Override
            public void beforeShardApply(int shardId) {
                ThreadLocalRandom random = ThreadLocalRandom.current();
                if (random.nextInt(1_000_000) < slowInMillion) {
                    LockSupport.parkNanos(random.nextLong(longestNanos));
                }
            }
        };
    }
}
