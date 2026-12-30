package io.github.airajena.prahari.core.replay;

import io.github.airajena.prahari.core.queue.QueueType;
import io.github.airajena.prahari.core.shard.CounterLayout;
import io.github.airajena.prahari.core.shard.ShardGroup;
import io.github.airajena.prahari.core.snapshot.SnapshotFile;
import io.github.airajena.prahari.core.snapshot.SnapshotHeader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.stream.IntStream;

/**
 * The snapshots that a recovery can still try. It needs one of every shard: without one, that shard's whole
 * day must be read anyway, and reading is what takes the time.
 */
final class SnapshotSet {

    /** The counters that the snapshots show, and which moments those are, by shard. */
    record Loaded(ShardGroup shards, List<SnapshotHeader> headers) {

        /** The receive time from which on events may be missing in the counters. */
        long oldestMicros() {
            return headers.stream()
                    .mapToLong(SnapshotHeader::newestEventMicros)
                    .min()
                    .orElseThrow();
        }
    }

    /** By shard, the newest first. */
    private final List<Deque<Path>> files = new ArrayList<>();

    private final List<String> problems = Collections.synchronizedList(new ArrayList<>());

    SnapshotSet(Path dir) throws IOException {
        if (dir != null) {
            for (int shardId : SnapshotFile.shards(dir)) {
                while (files.size() <= shardId) {
                    files.add(new ArrayDeque<>());
                }
                files.get(shardId).addAll(SnapshotFile.list(dir, shardId));
            }
        }
    }

    /** Does not try this shard's newest one again. */
    void reject(SnapshotRejected e) {
        if (e.shardId() == SnapshotRejected.ALL_SHARDS) {
            problems.add(e.getMessage());
            files.clear();
        } else {
            problem(files.get(e.shardId()).removeFirst(), e.getMessage());
        }
    }

    private void problem(Path file, String why) {
        problems.add(file.getParent().getFileName() + "/" + file.getFileName() + ": " + why);
    }

    /** What was wrong with snapshots, in words. */
    List<String> problems() {
        return List.copyOf(problems);
    }

    /** Loads the newest undamaged snapshot of every shard. {@code null} if there is not one of each. */
    Loaded load() {
        if (files.isEmpty() || files.getFirst().isEmpty()) {
            return null;
        }
        // The files of different shards have nothing to do with each other, so all processors can help.
        List<SnapshotFile> open = new ArrayList<>(IntStream.range(0, files.size())
                .parallel()
                .mapToObj(this::openNewest)
                .toList());
        try {
            SnapshotFile first = open.getFirst();
            int count = first == null ? 0 : first.header().shardCount();
            if (count == 0 || count > open.size()) {
                return null;
            }
            List<SnapshotFile> used = open.subList(0, count); // there may be old ones of when there were more shards
            if (used.stream().anyMatch(f -> f == null || f.header().shardCount() != count)) {
                return null;
            }
            ShardGroup shards = new ShardGroup(count, new CounterLayout(List.of()), QueueType.DEFAULT, 2);
            IntStream.range(0, count).parallel().forEach(i -> used.get(i).loadInto(shards.shard(i)));
            return new Loaded(shards, used.stream().map(SnapshotFile::header).toList());
        } finally {
            open.stream().filter(f -> f != null).forEach(SnapshotFile::close);
        }
    }

    private SnapshotFile openNewest(int shardId) {
        Deque<Path> candidates = files.get(shardId);
        while (!candidates.isEmpty()) {
            try {
                return SnapshotFile.open(candidates.getFirst());
            } catch (IOException e) {
                problem(candidates.removeFirst(), e.getMessage());
            }
        }
        return null;
    }
}
