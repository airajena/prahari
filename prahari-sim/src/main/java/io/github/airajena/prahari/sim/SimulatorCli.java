package io.github.airajena.prahari.sim;

import io.github.airajena.prahari.sim.traffic.Population;
import io.github.airajena.prahari.sim.traffic.Scenario;
import io.github.airajena.prahari.sim.traffic.TrafficConfig;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The command line of the simulator (10 §12). Try {@code ./gradlew :prahari-sim:run --args="run --seed 42
 * --mode fast-forward --rate natural --duration 24h"}.
 */
public final class SimulatorCli {

    static final String USAGE = """
            prahari-sim run --seed <number> [options]
              --mode realtime|fast-forward   default realtime
              --target <host:port>           a running Prahari, for example localhost:9090. Without it, the
                                             engine runs in this process. realtime only
              --outcomes <host:port>         Kafka that hears what became of the payments; needs --target
              --report-delay <30s, 3h>       longest time until a fraud is noticed, and again until it is told,
                                             default 30s
              --rate <per second>|natural    default 1000
              --duration <30s, 10m, 24h, 7d> default 10m
              --users <count>                default 200000
              --mix <name=percent,...>       ato, mule, card_testing, payee_spree, small_shop
              --new-phones <percent>         users who switch phones on one day, default 0.3
              --salary-day <day of the run>  1 is the first day; needs --rate natural
              --festival-day <day of the run>
              --start <time>                 fast-forward only, for example 2027-03-31T10:00:00Z
              --out <folder>                 default runs/<run ID>
              --labels-dir <folder>          default data/sim
            prahari-sim backtest --run <folder> --labels <file> [options]
                                             print what rules catch in a finished run without --target
              --rules <file>                 one per line: <ID> <checkpoint> <action> <condition>.
                                             default: the example rules
            prahari-sim rules --admin <http://...>
                                             create and publish the example rules; needs PRAHARI_API_KEY
            prahari-sim profiles --seed <number> --out <folder> [options]
              --users <count>                default 200000
              --load-postgres <jdbc:...>     also load them; needs PRAHARI_DB_USER and PRAHARI_DB_PASSWORD
              --admin <http://...>           then tell Prahari to use them; needs PRAHARI_API_KEY""";

    private static final Pattern DURATION = Pattern.compile("(\\d{1,6})([smhd])");

    private static final Pattern TARGET = Pattern.compile("[A-Za-z0-9.-]+:\\d{1,5}");

    private SimulatorCli() {}

    public static void main(String[] args) throws Exception {
        // Postgres refuses old time zone names, such as Asia/Calcutta, that Java may use on this computer.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        try {
            execute(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage() + "\n\n" + USAGE);
            System.exit(2);
        }
    }

    private static void execute(String[] args) throws Exception {
        String command = args.length == 0 ? "" : args[0];
        Map<String, String> options = options(args);
        switch (command) {
            case "run" -> parseRun(options).execute(System.out);
            case "backtest" -> {
                Path run = Path.of(required(options, "run"));
                Path labels = Path.of(required(options, "labels"));
                String rules = options.remove("rules");
                refuseLeftovers(options);
                System.out.print(RunBacktest.report(
                        run,
                        labels,
                        rules == null ? StandardRules.DEFINITIONS : RunBacktest.readRules(Path.of(rules))));
            }
            case "rules" -> {
                String admin = required(options, "admin");
                refuseLeftovers(options);
                int created = RuleImport.publish(URI.create(admin), secret("PRAHARI_API_KEY"));
                System.out.println(created == 0 ? "all rules exist already" : "published " + created + " new rules");
            }
            case "profiles" -> {
                long seed = number(required(options, "seed"), "seed");
                int users = users(options);
                Path out = Path.of(required(options, "out"));
                String database = options.remove("load-postgres");
                String admin = options.remove("admin");
                refuseLeftovers(options);
                if (admin != null && database == null) {
                    throw new IllegalArgumentException("--admin needs --load-postgres");
                }
                String apiKey = admin == null ? null : secret("PRAHARI_API_KEY");
                String dbUser = database == null ? null : secret("PRAHARI_DB_USER");
                String dbPassword = database == null ? null : secret("PRAHARI_DB_PASSWORD");
                OutputFiles.writeProfiles(new Population(seed, users), out);
                System.out.println("wrote " + out.resolve("users.csv") + " and " + out.resolve("payees.csv"));
                if (database != null) {
                    long version = ProfileImport.load(database, dbUser, dbPassword, out);
                    System.out.println("loaded them into Postgres as profile version " + version);
                }
                if (admin != null) {
                    System.out.println("Prahari answered: " + ProfileImport.reload(URI.create(admin), apiKey));
                }
            }
            default -> throw new IllegalArgumentException("unknown command: " + command);
        }
    }

    /** Secrets come only from the environment: a command line is visible to other programs (NFR-11). */
    private static String secret(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("set the environment variable " + name);
        }
        return value;
    }

    static Map<String, String> options(String[] args) {
        Map<String, String> options = new HashMap<>();
        for (int i = 1; i < args.length; i += 2) {
            if (!args[i].startsWith("--") || i + 1 == args.length) {
                throw new IllegalArgumentException("expected --name value, got: " + args[i]);
            }
            if (options.put(args[i].substring(2), args[i + 1]) != null) {
                throw new IllegalArgumentException(args[i] + " is given twice");
            }
        }
        return options;
    }

    /** Takes what it knows out of {@code options} and refuses the rest. */
    static SimulatorRun parseRun(Map<String, String> options) {
        long seed = number(required(options, "seed"), "seed");
        SimulatorRun.Mode mode = switch (take(options, "mode", "realtime")) {
            case "realtime" -> SimulatorRun.Mode.REALTIME;
            case "fast-forward" -> SimulatorRun.Mode.FAST_FORWARD;
            default -> throw new IllegalArgumentException("--mode must be realtime or fast-forward");
        };
        String rate = take(options, "rate", "1000");
        int perSecond = TrafficConfig.NATURAL;
        if (!rate.equals("natural")) {
            perSecond = smallNumber(rate, "rate");
            if (perSecond == 0) {
                throw new IllegalArgumentException("--rate must be at least 1, or natural");
            }
        }
        Duration duration = duration("duration", take(options, "duration", "10m"));
        TrafficConfig config = new TrafficConfig(
                seed,
                perSecond,
                duration,
                mix(take(options, "mix", "")),
                percent(take(options, "new-phones", "0.3"), "new-phones"),
                smallNumber(take(options, "salary-day", "0"), "salary-day"),
                smallNumber(take(options, "festival-day", "0"), "festival-day"));
        int users = users(options);
        String start = options.remove("start");
        if (start != null && mode == SimulatorRun.Mode.REALTIME) {
            throw new IllegalArgumentException("--start needs --mode fast-forward");
        }
        String target = options.remove("target");
        if (target != null
                && (mode != SimulatorRun.Mode.REALTIME
                        || !TARGET.matcher(target).matches())) {
            throw new IllegalArgumentException("--target must look like localhost:9090 and needs --mode realtime");
        }
        String outcomes = options.remove("outcomes");
        if (outcomes != null && (target == null || !TARGET.matcher(outcomes).matches())) {
            throw new IllegalArgumentException("--outcomes must look like localhost:9092 and needs --target");
        }
        Duration reportDelay = duration("report-delay", take(options, "report-delay", "30s"));
        String out = options.remove("out");
        Path labels = Path.of(take(options, "labels-dir", "data/sim"));
        refuseLeftovers(options);
        return new SimulatorRun(
                mode,
                target,
                config,
                users,
                start == null ? SimulatorRun.defaultStart(Instant.now(), duration) : time(start),
                out == null ? null : Path.of(out),
                labels,
                outcomes,
                reportDelay);
    }

    /** Scenarios that are not mentioned keep their default share. */
    private static Map<Scenario, Double> mix(String text) {
        Map<Scenario, Double> mix = new EnumMap<>(TrafficConfig.DEFAULT_MIX);
        if (text.isEmpty()) {
            return mix;
        }
        for (String part : text.split(",")) {
            String[] pair = part.split("=");
            Scenario found = null;
            for (Scenario scenario : Scenario.values()) {
                if (!pair[0].isEmpty() && scenario.mixKey().equals(pair[0])) {
                    found = scenario;
                }
            }
            if (found == null || pair.length != 2) {
                throw new IllegalArgumentException("--mix does not understand: " + part);
            }
            mix.put(found, percent(pair[1], "mix"));
        }
        return mix;
    }

    private static Duration duration(String name, String text) {
        Matcher matcher = DURATION.matcher(text);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("--" + name + " must look like 30s, 10m, 24h or 7d");
        }
        String unit = matcher.group(2).toUpperCase(Locale.ROOT);
        return Duration.parse(unit.equals("D") ? "P" + matcher.group(1) + "D" : "PT" + matcher.group(1) + unit);
    }

    private static Instant time(String text) {
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("--start must look like 2027-03-31T10:00:00Z", e);
        }
    }

    private static int users(Map<String, String> options) {
        return smallNumber(take(options, "users", "200000"), "users");
    }

    private static int smallNumber(String text, String name) {
        long number = number(text, name);
        if (number < 0 || number > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("--" + name + " is out of range: " + text);
        }
        return (int) number;
    }

    private static long number(String text, String name) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--" + name + " must be a whole number, got: " + text, e);
        }
    }

    private static double percent(String text, String name) {
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--" + name + " must be a percentage, got: " + text, e);
        }
    }

    private static String take(Map<String, String> options, String name, String otherwise) {
        String value = options.remove(name);
        return value == null ? otherwise : value;
    }

    private static String required(Map<String, String> options, String name) {
        String value = options.remove(name);
        if (value == null) {
            throw new IllegalArgumentException("--" + name + " is required");
        }
        return value;
    }

    private static void refuseLeftovers(Map<String, String> options) {
        if (!options.isEmpty()) {
            throw new IllegalArgumentException(
                    "unknown option: --" + options.keySet().iterator().next());
        }
    }
}
