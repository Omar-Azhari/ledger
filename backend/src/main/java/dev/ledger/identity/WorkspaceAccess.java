package dev.ledger.identity;

import dev.ledger.common.ApiException;
import dev.ledger.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.UUID;

/**
 * Tenant boundary. Every workspace-scoped endpoint calls {@link #require} first. A user who is
 * not a member gets 404 (the workspace's existence is not disclosed); a member without the
 * required role gets 403 with the role that is needed.
 */
@Component
public class WorkspaceAccess {

    private final IdentityRepository identity;

    public WorkspaceAccess(IdentityRepository identity) {
        this.identity = identity;
    }

    public LedgerPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof LedgerPrincipal p)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in to continue.");
        }
        return p;
    }

    public Actor require(UUID workspaceId, Role minimum) {
        LedgerPrincipal p = principal();
        Role role = identity.findRole(workspaceId, p.userId())
                .orElseThrow(() -> ApiException.notFound("WORKSPACE_NOT_FOUND", "Workspace not found."));
        if (!role.atLeast(minimum)) {
            throw ApiException.forbidden("ROLE_REQUIRED",
                    "This action requires the " + minimum.name().toLowerCase() + " role. Your role in this workspace is "
                            + role.name().toLowerCase() + ".");
        }
        return new Actor(p.userId(), p.email(), p.displayName(), workspaceId, role, currentRequestId());
    }

    private static String currentRequestId() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            HttpServletRequest request = attrs.getRequest();
            return RequestIdFilter.current(request);
        }
        return null;
    }
}
