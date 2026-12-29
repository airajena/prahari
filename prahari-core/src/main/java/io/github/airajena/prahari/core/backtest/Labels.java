package io.github.airajena.prahari.core.backtest;

import com.dynatrace.hash4j.hashing.Hashing;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.agrona.collections.Long2LongHashMap;

/**
 * The truth about simulated requests, read from a label file of the simulator (06 §7).
 *
 * <p>Only the report of a back-test may use this. Neither the engine nor the journal ever sees a label
 * (FR-49).
 *
 * <p>Holds 64-bit hashes instead of request IDs, or a day of traffic would not fit in memory. Two of ten
 * million IDs share a hash with a probability of about one in 400,000.
 */
public final class Labels {

    /** Why a request exists. */
    record Scenario(String name, boolean fraud) {}

    private static final String HEADER = "request_id,label,scenario,actor_id,step";
    private static final Pattern SCENARIO = Pattern.compile("[A-Z][A-Z0-9_]{0,39}");
    private static final int MAX_SCENARIOS = 64;

    private static final long NONE = -1;
    private static final int SCENARIO_BITS = 8;
    private static final int SCENARIO_MASK = (1 << SCENARIO_BITS) - 1;

    /** The low bits hold the scenario, the rest the number of the fraud incident plus 1, or 0. */
    private final Long2LongHashMap byRequest = new Long2LongHashMap(1 << 12, 0.6f, NONE);

    private final List<Scenario> scenarios = new ArrayList<>();
    private final Map<String, Integer> scenarioIndex = new HashMap<>();
    private final Map<String, Integer> incidents = new HashMap<>();
    private final List<Integer> scenarioOfIncident = new ArrayList<>();

    private Labels() {}

    /**
     * @throws BacktestException if this is not a label file, or it needs more than {@code maxBytes} of memory
     */
    public static Labels read(Path file, long maxBytes) throws IOException {
        Labels labels = new Labels();
        try (BufferedReader rows = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            if (!HEADER.equals(rows.readLine())) {
                throw new BacktestException("The labels file does not start with \"" + HEADER + "\".");
            }
            String row;
            for (int line = 2; (row = rows.readLine()) != null; line++) {
                if (!labels.add(row.split(",", -1))) {
                    // The row itself is not repeated: the file may be anything.
                    throw new BacktestException("Line " + line + " of the labels file is not a label.");
                }
                if ((line & 0xFFFF) == 0 && labels.memoryBytes() > maxBytes) {
                    throw new BacktestException("The labels file needs more than the " + (maxBytes >> 20)
                            + " MB of memory that a back-test may use.");
                }
            }
        } catch (CharacterCodingException e) {
            throw new BacktestException("The labels file is not a text file.");
        }
        return labels;
    }

    private boolean add(String[] cells) {
        if (cells.length != 5
                || cells[0].isEmpty()
                || !SCENARIO.matcher(cells[2]).matches()
                || !cells[1].equals("FRAUD") && !cells[1].equals("HONEST")) {
            return false;
        }
        boolean fraud = cells[1].equals("FRAUD");
        Integer scenario = scenarioIndex.get(cells[2]);
        if (scenario == null) {
            if (scenarios.size() == MAX_SCENARIOS) {
                return false;
            }
            scenario = scenarios.size();
            scenarioIndex.put(cells[2], scenario);
            scenarios.add(new Scenario(cells[2], fraud));
        } else if (scenarios.get(scenario).fraud() != fraud) {
            return false;
        }
        long incident = 0;
        if (fraud && !cells[3].isEmpty()) {
            int found = incidents.computeIfAbsent(cells[2] + "," + cells[3], _ -> scenarioOfIncident.size());
            if (found == scenarioOfIncident.size()) {
                scenarioOfIncident.add(scenario);
            }
            incident = found + 1L;
        }
        byRequest.put(hash(cells[0]), incident << SCENARIO_BITS | scenario);
        return true;
    }

    private static long hash(String requestId) {
        return Hashing.xxh3_64().hashCharsToLong(requestId);
    }

    /** What is known about a request, for the methods below, or a negative number if it has no label. */
    long of(String requestId) {
        return byRequest.get(hash(requestId));
    }

    static int scenario(long label) {
        return (int) (label & SCENARIO_MASK);
    }

    /** The number of the fraud incident a request belongs to, or -1. */
    static int incident(long label) {
        return (int) (label >>> SCENARIO_BITS) - 1;
    }

    List<Scenario> scenarios() {
        return scenarios;
    }

    int scenarioOfIncident(int incident) {
        return scenarioOfIncident.get(incident);
    }

    long memoryBytes() {
        return byRequest.capacity() * 2L * Long.BYTES + incidents.size() * 150L;
    }
}
