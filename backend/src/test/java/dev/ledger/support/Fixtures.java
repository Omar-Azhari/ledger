package dev.ledger.support;

import dev.ledger.accounts.AccountService;
import dev.ledger.common.Ids;
import dev.ledger.identity.Actor;
import dev.ledger.identity.IdentityRepository;
import dev.ledger.identity.LedgerPrincipal;
import dev.ledger.identity.Role;
import dev.ledger.ledger.IntegrityService;
import dev.ledger.risk.RiskRuleRepository;
import dev.ledger.risk.RiskRules;
import dev.ledger.transfers.TransferCommand;
import dev.ledger.transfers.TransferService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;

/** Creates isolated workspaces, users, accounts and transfers through the real services. */
@Component
public class Fixtures {

    public static final String PASSWORD = "test-password-1";
    private static final AtomicInteger SEQ = new AtomicInteger();

    public record Ws(UUID id, String slug, Actor admin, Actor reviewer, Actor operator, Actor viewer, Actor reviewer2) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final IdentityRepository identity;
    private final RiskRuleRepository rules;
    private final AccountService accounts;
    private final TransferService transfers;
    private final IntegrityService integrity;
    private final PasswordEncoder passwords;

    public Fixtures(JdbcClient jdbc, TransactionTemplate tx, IdentityRepository identity, RiskRuleRepository rules,
                    AccountService accounts, TransferService transfers, IntegrityService integrity, PasswordEncoder passwords) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.identity = identity;
        this.rules = rules;
        this.accounts = accounts;
        this.transfers = transfers;
        this.integrity = integrity;
        this.passwords = passwords;
    }

    public Ws workspace() {
        return workspace(RiskRules.defaults());
    }

    /** All rules disabled: for concurrency tests where bursts would otherwise trip the velocity rule. */
    public static RiskRules noRules() {
        RiskRules d = RiskRules.defaults();
        return new RiskRules(
                new RiskRules.LargeAmount(false, d.largeAmount().thresholdMinor(), d.largeAmount().severity(), d.largeAmount().action()),
                new RiskRules.Velocity(false, d.velocity().maxTransfers(), d.velocity().windowMinutes(), d.velocity().severity(),
                        d.velocity().action()),
                new RiskRules.RepeatedFailures(false, d.repeatedFailures().maxFailures(), d.repeatedFailures().windowMinutes(),
                        d.repeatedFailures().severity(), d.repeatedFailures().action()),
                new RiskRules.NewCounterparty(false, d.newCounterparty().minAmountMinor(), d.newCounterparty().severity(),
                        d.newCounterparty().action()));
    }

    public Ws workspace(RiskRules riskRules) {
        int n = SEQ.incrementAndGet();
        String slug = "ws-" + n + "-" + Long.toHexString(System.nanoTime()).substring(0, 6);
        Instant now = Instant.now();
        UUID ws = Ids.newId(now);
        String hash = passwords.encode(PASSWORD);
        Actor[] actors = new Actor[5];
        Role[] roles = {Role.ADMIN, Role.REVIEWER, Role.OPERATOR, Role.VIEWER, Role.REVIEWER};
        String[] names = {"admin", "reviewer", "operator", "viewer", "reviewer2"};
        tx.executeWithoutResult(s -> {
            identity.insertWorkspace(ws, slug, "Test " + slug, "USD", now);
            for (int i = 0; i < 5; i++) {
                UUID user = Ids.newId(now);
                String email = names[i] + "@" + slug + ".test";
                identity.insertUser(user, email, "Test " + names[i], hash, now);
                identity.insertMembership(ws, user, roles[i], now);
                actors[i] = new Actor(user, email, "Test " + names[i], ws, roles[i], "test");
            }
            rules.insertNext(ws, riskRules, "test rules", actors[0].userId(), now);
        });
        return new Ws(ws, slug, actors[0], actors[1], actors[2], actors[3], actors[4]);
    }

    public UUID account(Ws w, String name, String currency, long fundMinor) {
        UUID id = accounts.create(name, currency, w.admin());
        if (fundMinor > 0) {
            accounts.fund(id, fundMinor, "fund-" + UUID.randomUUID(), null, "test funding", w.admin(), null);
        }
        return id;
    }

    public TransferService.CreateOutcome transfer(Actor actor, UUID src, UUID dst, String currency, long amount) {
        return transfer(actor, src, dst, currency, amount, "key-" + UUID.randomUUID());
    }

    public TransferService.CreateOutcome transfer(Actor actor, UUID src, UUID dst, String currency, long amount, String key) {
        return transfers.create(new TransferCommand("TRANSFER", src, dst, currency, amount, "test", null, key), actor);
    }

    public long posted(UUID account) {
        return jdbc.sql("SELECT posted_minor FROM account_balances WHERE account_id = :a").param("a", account).query(Long.class).single();
    }

    public long held(UUID account) {
        return jdbc.sql("SELECT held_minor FROM account_balances WHERE account_id = :a").param("a", account).query(Long.class).single();
    }

    public long available(UUID account) {
        return posted(account) - held(account);
    }

    public String state(UUID transfer) {
        return jdbc.sql("SELECT state FROM transfers WHERE id = :t").param("t", transfer).query(String.class).single();
    }

    public long count(String sql, Object... params) {
        var spec = jdbc.sql(sql);
        for (int i = 0; i < params.length; i++) {
            spec = spec.param(i + 1, params[i]);
        }
        return spec.query(Long.class).single();
    }

    public UUID caseFor(UUID transfer) {
        return jdbc.sql("SELECT id FROM risk_cases WHERE transfer_id = :t").param("t", transfer).query(UUID.class).single();
    }

    public IntegrityService.Report integrity(Ws w) {
        return integrity.check(w.id());
    }

    /**
     * A real double-submit CSRF pair (cookie plus matching header), validated by the production
     * CookieCsrfTokenRepository. Used instead of spring-security-test's csrf(), which swaps the
     * filter's repository for the whole cached context.
     */
    public RequestPostProcessor csrf() {
        return request -> {
            jakarta.servlet.http.Cookie[] existing = request.getCookies();
            java.util.List<jakarta.servlet.http.Cookie> cookies = new java.util.ArrayList<>();
            if (existing != null) {
                cookies.addAll(java.util.List.of(existing));
            }
            cookies.add(new jakarta.servlet.http.Cookie("XSRF-TOKEN", "test-csrf-token-0001"));
            request.setCookies(cookies.toArray(jakarta.servlet.http.Cookie[]::new));
            request.addHeader("X-XSRF-TOKEN", "test-csrf-token-0001");
            return request;
        };
    }

    /** MockMvc authentication as the given actor (session and CSRF are tested separately). */
    public RequestPostProcessor as(Actor actor) {
        LedgerPrincipal p = identity.findUserByEmail(actor.email()).orElseThrow().withoutPassword();
        return user(p);
    }
}
