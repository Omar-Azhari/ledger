package dev.ledger.identity;

import java.util.UUID;

/**
 * The authenticated user acting inside one workspace, resolved and authorised per request by
 * {@link WorkspaceAccess}. Services take an Actor instead of trusting ids from the request body.
 */
public record Actor(UUID userId, String email, String displayName, UUID workspaceId, Role role, String requestId) {

    public String label() {
        return displayName + " <" + email + ">";
    }
}
