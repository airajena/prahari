package io.github.airajena.prahari.core.journal;

import java.io.IOException;

/** Hears what the journal writer does, for metrics and logs. Called on the journal thread: be quick. */
public interface JournalListener {

    JournalListener NONE = new JournalListener() {};

    /**
     * A batch is safely on disk.
     *
     * @param syncNanos how long the fsync took
     * @param oldestWaitNanos from the hand-over of the batch's oldest record until now: how much a
     *     crash just before this moment would have lost
     */
    default void committed(int records, long bytes, long syncNanos, long oldestWaitNanos) {}

    /** A write or sync failed. The writer keeps the records and tries again in a new file. */
    default void writeFailed(IOException error) {}

    default void segmentDeleted(String fileName) {}
}
