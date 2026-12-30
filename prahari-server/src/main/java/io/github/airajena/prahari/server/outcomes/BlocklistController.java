package io.github.airajena.prahari.server.outcomes;

import io.github.airajena.prahari.server.outcomes.BlocklistService.EntryView;
import io.github.airajena.prahari.server.web.AuditLog;
import io.github.airajena.prahari.server.web.Caller;
import io.github.airajena.prahari.server.web.Page;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The blocklist endpoints (05 §3.10). Only confirmed frauds add entries, so there is none for that. */
@RestController
@RequestMapping("/api/v1/blocklist")
class BlocklistController {

    private final BlocklistService blocklist;
    private final AuditLog audit;

    BlocklistController(BlocklistService blocklist, AuditLog audit) {
        this.blocklist = blocklist;
        this.audit = audit;
    }

    @GetMapping
    Page<EntryView> list(
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) String id,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return blocklist.list(kind, id, limit, cursor);
    }

    @DeleteMapping("/{entryId}")
    EntryView remove(@PathVariable String entryId, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        return audit.run(
                caller,
                "blocklist.remove",
                "blocklist entry " + entryId,
                () -> blocklist.remove(entryId, caller.name()),
                removed -> new AuditLog.Entry(
                        "blocklist entry " + entryId,
                        Map.of("kind", removed.kind(), "id", removed.id(), "requestId", removed.requestId())));
    }
}
