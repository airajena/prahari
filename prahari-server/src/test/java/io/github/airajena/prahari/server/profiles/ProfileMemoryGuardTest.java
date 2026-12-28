package io.github.airajena.prahari.server.profiles;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.airajena.prahari.server.web.ApiException;
import org.junit.jupiter.api.Test;

class ProfileMemoryGuardTest {

    @Test
    void refusesALoadThatMayNotFit() {
        var load = new ProfileStore.Load(3, 200_000, 50_000);
        assertThatThrownBy(() -> ProfileReloader.requireMemory(load, 100L << 20))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("Profile version 3 was not loaded: it needs 122 MB");
        assertThatCode(() -> ProfileReloader.requireMemory(load, 130L << 20)).doesNotThrowAnyException();
    }
}
