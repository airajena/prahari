package io.github.airajena.prahari.server;

import java.util.TimeZone;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.annotation.EnableScheduling;

/** The Prahari process: the decision engine and its admin API. */
@SpringBootApplication
@EnableScheduling
public class PrahariServer {

    public static void main(String[] args) {
        start(args);
    }

    /**
     * Starts Prahari in UTC, whatever the computer is set to. Besides giving logs in UTC, this is needed to
     * connect at all: the driver sends Postgres the time zone's name, and Java may use an old one, such as
     * Asia/Calcutta, that Postgres refuses.
     */
    static ConfigurableApplicationContext start(String... args) {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        return SpringApplication.run(PrahariServer.class, args);
    }
}
