package io.github.airajena.prahari.server.outcomes;

import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.decision.PaymentOutcome;
import io.github.airajena.prahari.core.profile.Blocklist;
import io.github.airajena.prahari.server.EngineHost;
import io.github.airajena.prahari.server.web.ApiException;
import io.github.airajena.prahari.server.web.Checks;
import io.github.airajena.prahari.server.web.ErrorCode;
import io.github.airajena.prahari.server.web.Page;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Devices and payees of confirmed frauds (FR-54). Postgres has the truth, the engine a copy. Every change goes to
 * Postgres first, so the copy never knows more than a restart would find.
 */
@Service
public class BlocklistService {

    /** One entry in the admin API. */
    record EntryView(String entryId, EntityType kind, String id, String requestId, Instant addedAt) {

        static EntryView of(BlocklistStore.Row row) {
            return new EntryView(Long.toString(row.entryId()), row.kind(), row.id(), row.requestId(), row.addedAt());
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(BlocklistService.class);

    private final BlocklistStore store;
    private final EngineHost host;

    BlocklistService(BlocklistStore store, EngineHost host, MeterRegistry metrics) {
        this.store = store;
        this.host = host;
        for (EntityType kind : List.of(EntityType.DEVICE, EntityType.PAYEE)) {
            Gauge.builder(
                            "prahari.blocklist.entries",
                            () -> host.isRunning() ? host.engine().blocklist().size(kind) : 0)
                    .tag("kind", kind.name().toLowerCase(Locale.ROOT))
                    .register(metrics);
        }
    }

    /** Fills the engine's copy. Call it before the first decision. */
    public void loadForStart() {
        // A back-test may look back as far as the journal goes.
        Duration back = host.journalRetention().plusDays(1);
        List<BlocklistStore.Row> rows = store.since(Instant.now().minus(back));
        rows.forEach(this::remember);
        LOG.info("blocklist_loaded: {} entries", rows.size());
    }

    /** Puts the device and the payee of a confirmed fraud on the list. Doing it again changes nothing. */
    void block(PaymentOutcome fraud) {
        if (!fraud.deviceId().isEmpty()) {
            block(EntityType.DEVICE, fraud.deviceId(), fraud.requestId());
        }
        block(EntityType.PAYEE, fraud.payeeId(), fraud.requestId());
    }

    private void block(EntityType kind, String id, String requestId) {
        store.add(kind, id, requestId, now()).ifPresent(row -> {
            remember(row);
            LOG.atInfo()
                    .addKeyValue("entryId", row.entryId())
                    .addKeyValue("requestId", requestId)
                    .log("blocklist_added: a {}, as entry {}, because of request {}", kind, row.entryId(), requestId);
        });
    }

    Page<EntryView> list(String kind, String id, Integer limit, String cursor) {
        Checks checks = new Checks();
        EntityType wanted = null;
        if (kind != null) {
            checks.require(kind.equals("DEVICE") || kind.equals("PAYEE"), "kind", "must be DEVICE or PAYEE");
        }
        checks.storable("id", id).done();
        if (kind != null) {
            wanted = EntityType.valueOf(kind);
        }
        int size = Page.limit(limit);
        long before = Page.position(cursor, Long.MAX_VALUE, Long::parseLong);
        return Page.of(
                store.active(wanted, id, before, size + 1), size, row -> Long.toString(row.entryId()), EntryView::of);
    }

    /** @throws ApiException {@code NOT_FOUND} if it is not on the list */
    EntryView remove(String entryId, String by) {
        host.engine(); // not before the copy is loaded
        BlocklistStore.Row row = parse(entryId) == null
                ? null
                : store.remove(parse(entryId), by, now()).orElse(null);
        if (row == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "There is no entry " + entryId + " on the blocklist.");
        }
        remember(row);
        return EntryView.of(row);
    }

    private static Long parse(String entryId) {
        try {
            return Long.valueOf(entryId);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void remember(BlocklistStore.Row row) {
        host.engine()
                .blocklist()
                .put(new Blocklist.Entry(
                        row.kind(),
                        row.id(),
                        micros(row.addedAt()),
                        row.removedAt() == null ? Blocklist.Entry.STILL_ON : micros(row.removedAt())));
    }

    /** Postgres does not keep more than microseconds. */
    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static long micros(Instant at) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, at);
    }
}
