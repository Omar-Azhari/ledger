package dev.ledger.identity;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.io.Serial;
import java.io.Serializable;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Session principal. Workspace roles are deliberately not cached here: they are read from the
 * database on every request, so a role change takes effect immediately.
 */
public final class LedgerPrincipal implements UserDetails, Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    private final UUID userId;
    private final String email;
    private final String displayName;
    private final String passwordHash;
    private final boolean disabled;

    public LedgerPrincipal(UUID userId, String email, String displayName, String passwordHash, boolean disabled) {
        this.userId = userId;
        this.email = email;
        this.displayName = displayName;
        this.passwordHash = passwordHash;
        this.disabled = disabled;
    }

    public UUID userId() {
        return userId;
    }

    public String email() {
        return email;
    }

    public String displayName() {
        return displayName;
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_USER"));
    }

    @Override
    public String getPassword() {
        return passwordHash;
    }

    @Override
    public String getUsername() {
        return email;
    }

    @Override
    public boolean isEnabled() {
        return !disabled;
    }

    /** Drops the hash once authentication succeeded so it is never stored in the session. */
    public LedgerPrincipal withoutPassword() {
        return new LedgerPrincipal(userId, email, displayName, "", disabled);
    }
}
