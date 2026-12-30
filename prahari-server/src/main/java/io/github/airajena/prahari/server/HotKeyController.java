package io.github.airajena.prahari.server;

import io.github.airajena.prahari.core.counter.EntityType;
import io.github.airajena.prahari.core.shard.HotKey;
import io.github.airajena.prahari.core.shard.ShardGroup;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Names the keys that metrics only show by rank (05 K1). */
@RestController
class HotKeyController {

    record HotKeys(List<Entry> items) {}

    /** @param split whether this payee's counters are spread over all shards */
    record Entry(int shard, EntityType entity, String id, double share, boolean split) {}

    private final EngineHost host;

    HotKeyController(EngineHost host) {
        this.host = host;
    }

    @GetMapping("/api/v1/hot-keys")
    HotKeys hotKeys() {
        ShardGroup shards = host.engine().shards();
        List<Entry> items = new ArrayList<>();
        for (int i = 0; i < shards.size(); i++) {
            for (HotKey key : shards.shard(i).stats().hottestKeys()) {
                boolean split =
                        key.entity() == EntityType.PAYEE && host.splitPayees().contains(key.name());
                items.add(new Entry(i, key.entity(), key.name(), key.share(), split));
            }
        }
        items.sort(Comparator.comparingDouble(Entry::share).reversed());
        return new HotKeys(items);
    }
}
