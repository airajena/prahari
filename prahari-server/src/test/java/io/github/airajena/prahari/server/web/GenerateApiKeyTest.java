package io.github.airajena.prahari.server.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class GenerateApiKeyTest {

    @Test
    void aGeneratedPairAcceptsItsKeyAndNoOther() {
        String key = GenerateApiKey.newKey();
        String other = GenerateApiKey.newKey();
        assertThat(key).matches("prh_[A-Za-z0-9_-]{43}").isNotEqualTo(other);
        ApiKeys keys = new ApiKeys(GenerateApiKey.pair("aira", key));
        assertThat(keys.nameOf(key)).isEqualTo("aira");
        assertThat(keys.nameOf(other)).isNull();
        assertThat(keys.nameOf(null)).isNull();
        assertThat(GenerateApiKey.pair("aira", key)).doesNotContain(key);
    }
}
