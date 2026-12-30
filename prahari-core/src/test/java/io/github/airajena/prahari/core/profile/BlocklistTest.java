package io.github.airajena.prahari.core.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.core.counter.EntityType;
import org.junit.jupiter.api.Test;

class BlocklistTest {

    private static final long STILL_ON = Blocklist.Entry.STILL_ON;

    private final Blocklist blocklist = new Blocklist();

    private void put(EntityType entity, String id, long from, long until) {
        blocklist.put(new Blocklist.Entry(entity, id, from, until));
    }

    @Test
    void knowsWhoWasOnItWhen() {
        put(EntityType.DEVICE, "X", 100, STILL_ON);
        assertThat(blocklist.contains(EntityType.DEVICE, "X", 99)).isFalse();
        assertThat(blocklist.contains(EntityType.DEVICE, "X", 100)).isTrue();
        assertThat(blocklist.contains(EntityType.PAYEE, "X", 100))
                .as("a payee with the same ID")
                .isFalse();

        put(EntityType.DEVICE, "X", 100, 200); // removed
        put(EntityType.DEVICE, "X", 300, STILL_ON); // and back again
        assertThat(blocklist.contains(EntityType.DEVICE, "X", 199)).isTrue();
        assertThat(blocklist.contains(EntityType.DEVICE, "X", 200)).isFalse();
        assertThat(blocklist.contains(EntityType.DEVICE, "X", 299)).isFalse();
        assertThat(blocklist.contains(EntityType.DEVICE, "X", 300)).isTrue();
    }

    @Test
    void sizeIsWhoIsOnItNow() {
        put(EntityType.PAYEE, "A", 1, STILL_ON);
        put(EntityType.PAYEE, "B", 1, STILL_ON);
        put(EntityType.PAYEE, "B", 1, 5);
        assertThat(blocklist.size(EntityType.PAYEE)).isEqualTo(1);
        assertThat(blocklist.size(EntityType.DEVICE)).isZero();
    }

    @Test
    void takesOnlyDevicesAndPayees() {
        assertThatThrownBy(() -> put(EntityType.USER, "U", 1, STILL_ON)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> put(EntityType.DEVICE, "", 1, STILL_ON)).isInstanceOf(IllegalArgumentException.class);
    }
}
