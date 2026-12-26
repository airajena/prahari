package io.github.airajena.prahari.core.journal;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Predicate;

/**
 * Command line tool that prints decisions from a journal directory. It only reads, so it is safe to
 * run next to a live process.
 *
 * <pre>
 * ./gradlew :prahari-core:journalInspect --args="&lt;dir&gt; request &lt;requestId&gt;"
 * ./gradlew :prahari-core:journalInspect --args="&lt;dir&gt; decision d-1766570400000123"
 * ./gradlew :prahari-core:journalInspect --args="&lt;dir&gt; last 5"
 * </pre>
 */
public final class JournalInspect {

    private static final String USAGE =
            "usage: <journal dir> request <requestId> | decision <decisionId> | last <count>";

    private JournalInspect() {}

    public static void main(String[] args) throws IOException {
        System.exit(run(args, System.out));
    }

    /** Returns the exit code: 0 if something was printed, 1 if nothing matched, 2 for wrong arguments. */
    static int run(String[] args, PrintStream out) throws IOException {
        if (args.length != 3 || !Files.isDirectory(Path.of(args[0]))) {
            out.println(args.length == 3 ? "no such directory: " + args[0] : USAGE);
            return 2;
        }
        Predicate<JournaledDecision> wanted;
        int keep = Integer.MAX_VALUE;
        try {
            switch (args[1]) {
                case "request" -> wanted = d -> d.request().requestId().equals(args[2]);
                case "decision" -> {
                    long sequence = Long.parseLong(args[2].startsWith("d-") ? args[2].substring(2) : args[2]);
                    wanted = d -> d.sequence() == sequence;
                }
                case "last" -> {
                    wanted = d -> true;
                    keep = Integer.parseInt(args[2]);
                }
                default -> {
                    out.println(USAGE);
                    return 2;
                }
            }
        } catch (NumberFormatException e) {
            out.println("not a number: " + args[2]);
            return 2;
        }

        int limit = keep;
        long[] total = new long[1];
        Deque<JournaledDecision> found = new ArrayDeque<>();
        new JournalReader(Path.of(args[0])).read(new JournalReader.Visitor() {
            @Override
            public void decision(JournaledDecision decision) {
                total[0]++;
                if (wanted.test(decision)) {
                    found.addLast(decision);
                    if (found.size() > limit) {
                        found.removeFirst();
                    }
                }
            }

            @Override
            public void damage(JournalReader.Damage damage) {
                out.println(damage);
            }
        });
        for (JournaledDecision decision : found) {
            out.println(JournalPrinter.print(decision, null));
        }
        out.println(found.size() + " shown, " + total[0] + " decisions in the journal");
        return found.isEmpty() ? 1 : 0;
    }
}
