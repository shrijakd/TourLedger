package com.tourledger.payment.domain.model;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * SHA-256 over the fields that define a request. Stored next to the idempotency key: a redelivered command has the
 * same fingerprint (duplicate, ignore it), a different command under the same key does not (reuse, reject it).
 */
public final class RequestFingerprint {

    private static final char SEPARATOR = '\u001F';   // ASCII unit separator: cannot appear in the fields

    private RequestFingerprint() {
    }

    public static String of(Object... parts) {
        StringBuilder canonical = new StringBuilder();
        for (Object part : parts) {
            canonical.append(part).append(SEPARATOR);
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }
}
