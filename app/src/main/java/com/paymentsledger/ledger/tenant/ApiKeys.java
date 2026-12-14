package com.paymentsledger.ledger.tenant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

// Tenant API keys look like "plk_8Qm2...": the "plk_" marker plus 32 random bytes in URL-safe
// base64 (47 characters in total). The database stores only SHA-256(key); the key itself is
// shown once, when it is issued, and is never written to a table or a log.
//
// SHA-256 rather than bcrypt is deliberate: a bcrypt-style slow hash protects short, guessable
// passwords. These keys are 256 bits of randomness, so they cannot be guessed from the hash, and a
// fast, unsalted hash lets every request find its tenant with one indexed lookup on key_hash.
public final class ApiKeys {

    static final String MARKER = "plk_";
    static final int PREFIX_LENGTH = 12;

    private static final SecureRandom RANDOM = new SecureRandom();

    private ApiKeys() {
    }

    public static String generate() {
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        return MARKER + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    // Hex SHA-256 of the key: what api_keys.key_hash holds and what each request is matched on.
    public static String hash(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    // The first few characters, e.g. "plk_8Qm2xZ4k". Safe to show in the console and in logs so
    // people can tell keys apart, but far too short to be used as the key.
    public static String prefix(String key) {
        return key.substring(0, Math.min(PREFIX_LENGTH, key.length()));
    }
}
