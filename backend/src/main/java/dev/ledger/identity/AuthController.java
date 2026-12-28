package dev.ledger.identity;

import dev.ledger.audit.AuditLog;
import dev.ledger.common.ApiException;
import dev.ledger.common.LedgerProperties;
import dev.ledger.common.web.RateLimiter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/auth")
@Tag(name = "Authentication")
public class AuthController {

    public record LoginRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 200) String password) {
    }

    public record CsrfView(String headerName, String token) {
    }

    public record UserView(UUID id, String email, String displayName) {
    }

    public record MembershipView(UUID workspaceId, String slug, String name, String baseCurrency, Role role) {
    }

    public record SessionView(UserView user, List<MembershipView> memberships, boolean demoMode, String csrfToken) {
    }

    private final AuthenticationManager authenticationManager;
    private final SecurityContextRepository contextRepository;
    private final CookieCsrfTokenRepository csrfRepository;
    private final IdentityRepository identity;
    private final RateLimiter rateLimiter;
    private final LedgerProperties props;
    private final AuditLog audit;

    public AuthController(AuthenticationManager authenticationManager, SecurityContextRepository contextRepository,
                          CookieCsrfTokenRepository csrfRepository, IdentityRepository identity,
                          RateLimiter rateLimiter, LedgerProperties props, AuditLog audit) {
        this.authenticationManager = authenticationManager;
        this.contextRepository = contextRepository;
        this.csrfRepository = csrfRepository;
        this.identity = identity;
        this.rateLimiter = rateLimiter;
        this.props = props;
        this.audit = audit;
    }

    public record DemoDirectory(boolean demoMode, List<IdentityRepository.DirectoryEntry> users) {
    }

    /**
     * Demo mode only: lists the synthetic sandbox users so the sign-in page can offer them.
     * Never returns passwords; outside demo mode the list is empty.
     */
    @GetMapping("/demo")
    public DemoDirectory demo() {
        if (!props.demo().enabled()) {
            return new DemoDirectory(false, List.of());
        }
        return new DemoDirectory(true, identity.demoDirectory());
    }

    @GetMapping("/csrf")
    public CsrfView csrf(CsrfToken token) {
        return new CsrfView(token.getHeaderName(), token.getToken());
    }

    @PostMapping("/login")
    public SessionView login(@Valid @RequestBody LoginRequest body, HttpServletRequest request, HttpServletResponse response) {
        String email = body.email().trim().toLowerCase(Locale.ROOT);
        String ip = request.getRemoteAddr();
        int perMinute = props.security().loginAttemptsPerMinute();
        rateLimiter.enforce("login-ip:" + ip, perMinute * 3, "Too many sign-in attempts from this address. Wait a minute.");
        rateLimiter.enforce("login-user:" + email, perMinute, "Too many sign-in attempts for this account. Wait a minute.");

        LedgerPrincipal principal;
        try {
            var result = authenticationManager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(email, body.password()));
            principal = ((LedgerPrincipal) result.getPrincipal()).withoutPassword();
        } catch (AuthenticationException e) {
            audit.recordSystem(null, "auth.login_failed", "user", null, Map.of("email", email, "ip", ip));
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "E-mail or password is incorrect.");
        }

        request.getSession(true);
        request.changeSessionId();
        var authenticated = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authenticated);
        SecurityContextHolder.setContext(context);
        contextRepository.saveContext(context, request, response);

        csrfRepository.saveToken(null, request, response);
        CsrfToken fresh = csrfRepository.generateToken(request);
        csrfRepository.saveToken(fresh, request, response);

        audit.recordSystem(null, "auth.login", "user", principal.userId().toString(), Map.of("email", email));
        return view(principal, fresh.getToken());
    }

    @GetMapping("/session")
    public SessionView session(CsrfToken token) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof LedgerPrincipal p)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in to continue.");
        }
        return view(p, token.getToken());
    }

    private SessionView view(LedgerPrincipal p, String csrf) {
        List<MembershipView> memberships = identity.memberships(p.userId()).stream()
                .map(m -> new MembershipView(m.workspaceId(), m.slug(), m.name(), m.baseCurrency(), m.role()))
                .toList();
        return new SessionView(new UserView(p.userId(), p.email(), p.displayName()), memberships,
                props.demo().enabled(), csrf);
    }
}
