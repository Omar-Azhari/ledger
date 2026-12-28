package dev.ledger.common;

import java.util.regex.Pattern;

/**
 * Exact money helpers. Amounts are {@code long} minor units; no floating point anywhere.
 *
 * <p>API amounts travel as strings of decimal digits ({@code "125000"} = 1,250.00 in a scale-2
 * currency) so JavaScript clients never round them through IEEE-754 doubles.
 */
public final class Money {

    /** Largest single transfer: 1,000,000,000.00 in a scale-2 currency. Mirrored by a DB CHECK. */
    public static final long MAX_TRANSFER_MINOR = 100_000_000_000L;

    private static final Pattern MINOR_DIGITS = Pattern.compile("^[0-9]{1,15}$");
    private static final Pattern DECIMAL = Pattern.compile("^([0-9]{1,13})(?:\\.([0-9]{1,4}))?$");

    private Money() {
    }

    /**
     * Parses a transfer amount given as minor-unit digits, enforcing 1..MAX_TRANSFER_MINOR.
     *
     * @throws ApiException 400 with field error on any malformed, zero, negative or oversized input
     */
    public static long parseTransferAmount(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.field(field, "Amount is required.");
        }
        // Strict: no whitespace, signs, separators or exponents. The client sends canonical digits.
        String value = raw;
        if (value.startsWith("-")) {
            throw ApiException.field(field, "Amount must be positive.");
        }
        if (!MINOR_DIGITS.matcher(value).matches()) {
            throw ApiException.field(field, "Amount must be whole minor units as digits, for example \"125000\" for 1,250.00.");
        }
        long amount = Long.parseLong(value);
        if (amount <= 0) {
            throw ApiException.field(field, "Amount must be greater than zero.");
        }
        if (amount > MAX_TRANSFER_MINOR) {
            throw ApiException.field(field, "Amount exceeds the sandbox limit of " + MAX_TRANSFER_MINOR + " minor units.");
        }
        return amount;
    }

    /**
     * Parses a statement decimal such as {@code 1250.5} into minor units for a currency scale.
     * Returns -1 when the text is not a valid non-negative decimal with at most {@code scale}
     * fraction digits, so the caller can attach a row-level error.
     */
    public static long parseDecimal(String raw, int scale) {
        if (raw == null) {
            return -1;
        }
        var m = DECIMAL.matcher(raw.trim());
        if (!m.matches()) {
            return -1;
        }
        String whole = m.group(1);
        String frac = m.group(2) == null ? "" : m.group(2);
        if (frac.length() > scale) {
            return -1;
        }
        String digits = whole + frac + "0".repeat(scale - frac.length());
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Formats minor units as a grouped decimal string, for example {@code 125000, 2 -> "1,250.00"}. */
    public static String format(long minor, int scale) {
        boolean negative = minor < 0;
        String digits = Long.toString(Math.abs(minor));
        if (minor == Long.MIN_VALUE) {
            digits = "9223372036854775808";
        }
        while (digits.length() <= scale) {
            digits = "0" + digits;
        }
        String whole = digits.substring(0, digits.length() - scale);
        String frac = scale == 0 ? "" : "." + digits.substring(digits.length() - scale);
        StringBuilder grouped = new StringBuilder();
        for (int i = 0; i < whole.length(); i++) {
            if (i > 0 && (whole.length() - i) % 3 == 0) {
                grouped.append(',');
            }
            grouped.append(whole.charAt(i));
        }
        return (negative ? "-" : "") + grouped + frac;
    }

    /** Plain decimal without grouping, used in CSV exports, for example {@code "1250.00"}. */
    public static String plain(long minor, int scale) {
        return format(minor, scale).replace(",", "");
    }
}
