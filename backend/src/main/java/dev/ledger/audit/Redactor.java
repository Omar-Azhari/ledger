package dev.ledger.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Removes secrets from anything that is persisted for humans (audit details, event views, error
 * text). Keys that look like credentials are replaced, long strings are truncated, and IP
 * addresses are stored only as a short hash.
 */
public final class Redactor {

    private static final Pattern SECRET_KEY = Pattern.compile("(?i).*(password|secret|token|authorization|cookie|apikey|api_key|session).*");
    private static final Pattern BEARER = Pattern.compile("(?i)(bearer|basic)\\s+[A-Za-z0-9._~+/=-]+");
    private static final int MAX_STRING = 300;

    private Redactor() {
    }

    public static Map<String, Object> details(Map<String, ?> input) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (input == null) {
            return out;
        }
        input.forEach((k, v) -> {
            if (SECRET_KEY.matcher(k).matches()) {
                out.put(k, "[redacted]");
            } else if ("ip".equals(k) && v != null) {
                out.put("ipHash", hash(v.toString()));
            } else {
                out.put(k, value(v));
            }
        });
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Object value(Object v) {
        if (v instanceof String s) {
            return text(s);
        }
        if (v instanceof Map<?, ?> m) {
            return details((Map<String, ?>) m);
        }
        if (v instanceof List<?> l) {
            return l.stream().limit(50).map(Redactor::value).toList();
        }
        return v;
    }

    public static String text(String s) {
        if (s == null) {
            return null;
        }
        String cleaned = BEARER.matcher(s).replaceAll("$1 [redacted]");
        return cleaned.length() > MAX_STRING ? cleaned.substring(0, MAX_STRING) + "…" : cleaned;
    }

    public static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
