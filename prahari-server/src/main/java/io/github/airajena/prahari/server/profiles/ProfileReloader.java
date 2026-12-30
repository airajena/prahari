package io.github.airajena.prahari.server.profiles;

import io.github.airajena.prahari.core.profile.ProfileSet;
import io.github.airajena.prahari.server.EngineHost;
import io.github.airajena.prahari.server.web.ApiException;
import io.github.airajena.prahari.server.web.ErrorCode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Loads a whole profile version next to the current one and swaps it in (FR-23). If anything goes wrong,
 * the current one stays.
 */
@Service
public class ProfileReloader {

    private static final Logger LOG = LoggerFactory.getLogger(ProfileReloader.class);

    /**
     * Memory that one profile takes. Measured with 8-character IDs: 163 bytes at the peak of a load and
     * 114 afterwards. Rounded up, because IDs may have 64 characters.
     */
    private static final long BYTES_PER_PROFILE = 256;

    /** The answer of a reload (05 P1). */
    record Reloaded(
            long profileVersion, long previousVersion, int users, int payees, long loadedInMs, Instant loadedAt) {}

    /** The answer of 05 P2. {@code loadedAt} is {@code null} if there were never any profiles. */
    record Current(long profileVersion, int users, int payees, Instant loadedAt) {}

    private final ProfileStore store;
    private final EngineHost host;
    private final ReentrantLock reloading = new ReentrantLock();
    private final Counter succeeded;
    private final Counter failed;
    private volatile Instant loadedAt;

    ProfileReloader(ProfileStore store, EngineHost host, MeterRegistry metrics) {
        this.store = store;
        this.host = host;
        this.succeeded = metrics.counter("prahari.profile.reloads", "result", "success");
        this.failed = metrics.counter("prahari.profile.reloads", "result", "failed");
    }

    /** The profiles to start with. Without any, every user and payee gets the defaults (FR-25). */
    public ProfileSet loadForStart() {
        Optional<ProfileStore.Load> load = store.forStart();
        if (load.isEmpty()) {
            LOG.warn("no_profiles: every user and payee counts as brand new until profiles are loaded");
            return ProfileSet.EMPTY;
        }
        return load(load.get());
    }

    /**
     * Switches to the newest complete profile version. Changes nothing if it is in use already.
     *
     * @throws ApiException {@code RELOAD_IN_PROGRESS}, or {@code PROFILES_REFUSED} if the new version is bad
     */
    Reloaded reload() {
        if (!reloading.tryLock()) {
            throw new ApiException(ErrorCode.RELOAD_IN_PROGRESS, "A profile reload is already running.");
        }
        try {
            long from = System.nanoTime();
            ProfileSet before = host.engine().profiles();
            Optional<ProfileStore.Load> newer = store.newestAfter(before.version());
            if (newer.isPresent()) {
                host.engine().publish(load(newer.get()));
                deleteOld();
            }
            Current now = current();
            long millis = (System.nanoTime() - from) / 1_000_000;
            LOG.atInfo()
                    .addKeyValue("profileVersion", now.profileVersion())
                    .log(
                            "profiles_reloaded: version {} after {}, {} users and {} payees in {} ms",
                            now.profileVersion(),
                            before.version(),
                            now.users(),
                            now.payees(),
                            millis);
            succeeded.increment();
            return new Reloaded(
                    now.profileVersion(), before.version(), now.users(), now.payees(), millis, now.loadedAt());
        } catch (RuntimeException e) {
            failed.increment();
            throw e;
        } finally {
            reloading.unlock();
        }
    }

    /**
     * Finds a profile version that was in use at some time, for a back-test.
     *
     * @return {@code null} if it was deleted, or if there is not enough memory for it now
     */
    public ProfileSet find(long version) {
        ProfileSet active = host.engine().profiles();
        if (version == active.version()) {
            return active;
        }
        if (version == ProfileSet.EMPTY.version()) {
            return ProfileSet.EMPTY;
        }
        Optional<ProfileStore.Load> load = store.find(version);
        if (load.isEmpty()) {
            return null;
        }
        try {
            requireMemory(load.get(), ProfileReloader::freeMemory, System::gc);
        } catch (ApiException e) {
            LOG.warn("profiles_not_loaded_for_backtest: {}", e.getMessage());
            return null;
        }
        return store.read(load.get());
    }

    Current current() {
        ProfileSet now = host.engine().profiles();
        return new Current(now.version(), now.users().size(), now.payees().size(), loadedAt);
    }

    /** Reads, checks and marks a version as the active one. The caller swaps it in. */
    private ProfileSet load(ProfileStore.Load load) {
        try {
            requireMemory(load, ProfileReloader::freeMemory, System::gc);
            ProfileSet loaded = store.read(load);
            if (loaded.users().size() != load.users() || loaded.payees().size() != load.payees()) {
                throw refused(
                        load,
                        "it should have " + load.users() + " users and " + load.payees()
                                + " payees, but has " + loaded.users().size() + " and "
                                + loaded.payees().size());
            }
            store.activate(load.version());
            loadedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            return loaded;
        } catch (RuntimeException e) {
            LOG.error("profiles_reload_failed: version {}: {}", load.version(), e.toString());
            try {
                store.noteError(load.version(), e.getMessage());
            } catch (RuntimeException second) {
                e.addSuppressed(second);
            }
            throw e;
        }
    }

    /**
     * Refuses early rather than run out of memory with two profile versions in it (FM-PRF-3).
     *
     * @param free counts garbage as used, because Java doesn't know better before it has collected it
     * @param collectGarbage called only if there seems to be too little. The server's ZGC does it while payments
     *     go on, and only this thread waits
     */
    static void requireMemory(ProfileStore.Load load, LongSupplier free, Runnable collectGarbage) {
        long needed = 2 * BYTES_PER_PROFILE * ((long) load.users() + load.payees());
        if (free.getAsLong() >= needed) {
            return;
        }
        collectGarbage.run();
        long freeBytes = free.getAsLong();
        if (freeBytes < needed) {
            throw refused(
                    load,
                    "it needs " + (needed >> 20) + " MB of free memory, and there are only " + (freeBytes >> 20)
                            + " MB");
        }
    }

    private static long freeMemory() {
        Runtime jvm = Runtime.getRuntime();
        return jvm.maxMemory() - (jvm.totalMemory() - jvm.freeMemory());
    }

    private static ApiException refused(ProfileStore.Load load, String why) {
        return new ApiException(
                ErrorCode.PROFILES_REFUSED, "Profile version " + load.version() + " was not loaded: " + why + ".");
    }

    private void deleteOld() {
        try {
            int deleted = store.deleteOld();
            if (deleted > 0) {
                LOG.info("profiles_deleted: {} old versions", deleted);
            }
        } catch (RuntimeException e) {
            LOG.warn("profiles_not_deleted: the next reload tries again: {}", e.toString());
        }
    }
}
