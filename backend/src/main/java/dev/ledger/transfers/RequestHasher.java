package dev.ledger.transfers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Canonical request hash for idempotency. Two requests with the same key are "the same request"
 * only if every economically meaningful field is identical after normalisation (ids lowercased,
 * currency uppercased, amount as canonical digits, text trimmed). Each field is length-prefixed
 * so values cannot be shifted between fields to forge a collision.
 */
public final class RequestHasher {

    private RequestHasher() {
    }

    public static String hash(TransferCommand c) {
        StringBuilder sb = new StringBuilder("ledger.transfer.v1");
        field(sb, c.kind());
        field(sb, c.sourceAccountId().toString().toLowerCase());
        field(sb, c.destinationAccountId().toString().toLowerCase());
        field(sb, c.currency().toUpperCase());
        field(sb, Long.toString(c.amountMinor()));
        field(sb, c.memo() == null ? "" : c.memo().trim());
        field(sb, c.externalReference() == null ? "" : c.externalReference().trim());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void field(StringBuilder sb, String value) {
        sb.append('|').append(value.length()).append(':').append(value);
    }
}
