package dev.ledger.common;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

/**
 * Server-generated identifiers. UUID version 7 (RFC 9562): 48-bit Unix millisecond timestamp
 * followed by random bits, so ids sort roughly by creation time and index well.
 */
public final class Ids {

    private static final SecureRandom RANDOM = new SecureRandom();

    private Ids() {
    }

    public static UUID newId() {
        return newId(Instant.now());
    }

    public static UUID newId(Instant at) {
        long millis = at.toEpochMilli() & 0xFFFF_FFFF_FFFFL;
        long randA = RANDOM.nextInt(1 << 12);
        long msb = (millis << 16) | (0x7L << 12) | randA;
        long lsb = (RANDOM.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
        return new UUID(msb, lsb);
    }

    /** Parses a path or body id, turning malformed input into a 400 instead of a 500. */
    public static UUID parse(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw ApiException.badRequest("INVALID_ID", field + " must be a UUID");
        }
    }
}
