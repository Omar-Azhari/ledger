package dev.ledger.transfers;

import java.util.UUID;

/**
 * A validated request to move simulated funds. {@code kind} is TRANSFER (customer to customer)
 * or FUNDING (simulated opening balance from the workspace funding clearing account).
 */
public record TransferCommand(String kind, UUID sourceAccountId, UUID destinationAccountId, String currency,
                              long amountMinor, String memo, String externalReference, String idempotencyKey) {
}
