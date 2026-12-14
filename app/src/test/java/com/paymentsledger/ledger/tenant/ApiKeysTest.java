package com.paymentsledger.ledger.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

// Unit tests: API key format and hashing, no database and no Spring.
class ApiKeysTest {

    @Test
    void generatedKeysHaveTheMarkerAnd256RandomBits() {
        String key = ApiKeys.generate();
        assertThat(key).startsWith("plk_").hasSize(4 + 43); // 32 bytes = 43 base64url characters
        assertThat(key.substring(4)).matches("[A-Za-z0-9_-]{43}");
    }

    @Test
    void generatedKeysAreNeverRepeated() {
        Set<String> keys = new HashSet<>();
        for (int i = 0; i < 1_000; i++) {
            keys.add(ApiKeys.generate());
        }
        assertThat(keys).hasSize(1_000);
    }

    @Test
    void hashIsSha256HexAndStable() {
        String key = ApiKeys.generate();
        assertThat(ApiKeys.hash(key)).hasSize(64).matches("[0-9a-f]{64}").isEqualTo(ApiKeys.hash(key));
        // Known SHA-256 test vector, so a change of algorithm cannot slip through unnoticed.
        assertThat(ApiKeys.hash("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void hashNeverContainsTheKey() {
        String key = ApiKeys.generate();
        assertThat(ApiKeys.hash(key)).doesNotContain(key.substring(4, 16));
    }

    @Test
    void prefixIsShortAndPublic() {
        String key = ApiKeys.generate();
        assertThat(ApiKeys.prefix(key)).hasSize(12).isEqualTo(key.substring(0, 12));
        assertThat(ApiKeys.prefix("short")).isEqualTo("short");
    }
}
