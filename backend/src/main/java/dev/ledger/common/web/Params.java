package dev.ledger.common.web;

import dev.ledger.common.ApiException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.regex.Pattern;

/** Parsing helpers for query parameters and headers, failing with 400 and a field name. */
public final class Params {

    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("^[A-Za-z0-9_-]{8,128}$");

    private Params() {
    }

    public static String idempotencyKey(String header) {
        if (header == null || header.isBlank()) {
            throw ApiException.field("Idempotency-Key", "Send an Idempotency-Key header (8 to 128 characters: letters, digits, - or _).");
        }
        String key = header.trim();
        if (!IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw ApiException.field("Idempotency-Key", "Use 8 to 128 characters: letters, digits, - or _.");
        }
        return key;
    }

    /** Accepts {@code yyyy-MM-dd} (start of that UTC day) or a full ISO-8601 instant. */
    public static Instant instantOrDate(String value, String field, boolean endOfDay) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            if (value.length() == 10) {
                LocalDate d = LocalDate.parse(value);
                return (endOfDay ? d.plusDays(1) : d).atStartOfDay().toInstant(ZoneOffset.UTC);
            }
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw ApiException.field(field, "Use a date like 2026-12-01 or an ISO-8601 timestamp.");
        }
    }

    public static String oneOf(String value, String field, Set<String> allowed) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim().toUpperCase();
        if (!allowed.contains(v)) {
            throw ApiException.field(field, "Must be one of " + String.join(", ", allowed) + ".");
        }
        return v;
    }
}
