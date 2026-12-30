package io.github.airajena.prahari.core.decision;

/** Something that changed counters and must therefore be in the journal. */
public sealed interface JournalRecord permits DecisionRecord, OutcomeRecord, PayeeMergeRecord, BackfillRecord {

    long receiveMicros();

    /** {@link System#nanoTime()} when the journal thread was given this record. */
    long handedOffNanos();
}
