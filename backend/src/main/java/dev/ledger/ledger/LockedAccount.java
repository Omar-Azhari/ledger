package dev.ledger.ledger;

import java.util.UUID;

/**
 * An account as read after its balance row was locked {@code FOR UPDATE} in the current
 * transaction. Values are therefore stable until commit.
 *
 * @param postedMinor balance on the account's normal side, from posted journal lines
 * @param heldMinor   funds reserved by ACTIVE holds
 */
public record LockedAccount(UUID id, UUID workspaceId, String code, String name, String type, String normalSide,
                            String currency, String status, boolean allowNegative, long postedMinor, long heldMinor) {

    public long availableMinor() {
        return postedMinor - heldMinor;
    }

    public boolean isActive() {
        return "ACTIVE".equals(status);
    }

    public boolean isCustomer() {
        return "CUSTOMER".equals(type);
    }

    public boolean isFunding() {
        return "FUNDING".equals(type);
    }

    /** The same locked account after this transaction changed its held amount. */
    public LockedAccount withHeldDelta(long delta) {
        return new LockedAccount(id, workspaceId, code, name, type, normalSide, currency, status, allowNegative,
                postedMinor, Math.addExact(heldMinor, delta));
    }
}
