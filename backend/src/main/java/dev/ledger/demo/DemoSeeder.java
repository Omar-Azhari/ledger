package dev.ledger.demo;

import dev.ledger.accounts.AccountRepository;
import dev.ledger.accounts.AccountService;
import dev.ledger.common.Ids;
import dev.ledger.common.LedgerProperties;
import dev.ledger.identity.Actor;
import dev.ledger.identity.IdentityRepository;
import dev.ledger.identity.Role;
import dev.ledger.reconciliation.ReconciliationService;
import dev.ledger.risk.RiskRuleRepository;
import dev.ledger.risk.RiskRules;
import dev.ledger.transfers.TransferCommand;
import dev.ledger.transfers.TransferService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * Builds the fictional demo dataset on an empty database. Every account, person and company is
 * invented; e-mail addresses use the reserved {@code .test} domain. All history goes through the
 * real services (posting engine, risk engine, reconciliation importer) with backdated server
 * timestamps, so the journal, projections, outbox, audit log and risk cases are exactly what the
 * product would have produced. A fixed random seed keeps the dataset reproducible for a given
 * start date.
 */
@Component
public class DemoSeeder {

    private static final Logger log = LoggerFactory.getLogger(DemoSeeder.class);
    private static final long SEED = 20261201L;

    private static final String[] MEMOS = {
            "Invoice settlement", "Supplier payment", "Monthly service fee", "Refund for returned stock",
            "Shared workspace rent", "Consulting retainer", "Equipment lease", "Freight charges",
            "Marketing co-op contribution", "Sample order", "Quarterly licence", "Packaging materials"
    };

    private record Planned(Instant at, Runnable run) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final IdentityRepository identity;
    private final AccountService accountService;
    private final AccountRepository accounts;
    private final TransferService transfers;
    private final RiskRuleRepository riskRules;
    private final ReconciliationService reconciliation;
    private final PasswordEncoder passwords;
    private final LedgerProperties props;
    private final Clock clock;

    private int keyCounter;

    public DemoSeeder(JdbcClient jdbc, TransactionTemplate tx, IdentityRepository identity, AccountService accountService,
                      AccountRepository accounts, TransferService transfers, RiskRuleRepository riskRules,
                      ReconciliationService reconciliation, PasswordEncoder passwords, LedgerProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.identity = identity;
        this.accountService = accountService;
        this.accounts = accounts;
        this.transfers = transfers;
        this.riskRules = riskRules;
        this.reconciliation = reconciliation;
        this.passwords = passwords;
        this.props = props;
        this.clock = clock;
    }

    /** Seeds only when no workspace exists. Returns true when data was created. */
    public boolean seedIfEmpty() {
        if (identity.countWorkspaces() > 0) {
            log.info("demo seed skipped: database already has workspaces");
            return false;
        }
        long started = System.nanoTime();
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        seed(now);
        log.info("demo seed complete in {} ms", Duration.ofNanos(System.nanoTime() - started).toMillis());
        return true;
    }

    private void seed(Instant now) {
        Instant start = now.truncatedTo(ChronoUnit.DAYS).minus(30, ChronoUnit.DAYS);
        Instant setup = start.plus(Duration.ofHours(7));
        String hash = passwords.encode(props.demo().password());

        UUID aldermoor = Ids.newId(setup);
        UUID kestrel = Ids.newId(setup.plusMillis(1));
        UUID ada = Ids.newId(setup.plusMillis(2));
        UUID ravi = Ids.newId(setup.plusMillis(3));
        UUID lena = Ids.newId(setup.plusMillis(4));
        UUID sam = Ids.newId(setup.plusMillis(5));
        UUID mira = Ids.newId(setup.plusMillis(6));
        tx.executeWithoutResult(s -> {
            identity.insertWorkspace(aldermoor, "aldermoor-sandbox", "Aldermoor Sandbox", "USD", setup);
            identity.insertWorkspace(kestrel, "kestrel-labs-sandbox", "Kestrel Labs Sandbox", "EUR", setup);
            identity.insertUser(ada, "ada.okafor@aldermoor.test", "Ada Okafor", hash, setup);
            identity.insertUser(ravi, "ravi.menon@aldermoor.test", "Ravi Menon", hash, setup);
            identity.insertUser(lena, "lena.fischer@aldermoor.test", "Lena Fischer", hash, setup);
            identity.insertUser(sam, "sam.ortiz@aldermoor.test", "Sam Ortiz", hash, setup);
            identity.insertUser(mira, "mira.kowalski@kestrel.test", "Mira Kowalski", hash, setup);
            identity.insertMembership(aldermoor, ada, Role.ADMIN, setup);
            identity.insertMembership(aldermoor, ravi, Role.REVIEWER, setup);
            identity.insertMembership(aldermoor, lena, Role.OPERATOR, setup);
            identity.insertMembership(aldermoor, sam, Role.VIEWER, setup);
            identity.insertMembership(kestrel, mira, Role.ADMIN, setup);
            identity.insertMembership(kestrel, ada, Role.VIEWER, setup);
            riskRules.insertNext(aldermoor, RiskRules.defaults(), "Initial sandbox rules", ada, setup);
            riskRules.insertNext(kestrel, RiskRules.defaults(), "Initial sandbox rules", mira, setup);
        });

        Actor adaA = new Actor(ada, "ada.okafor@aldermoor.test", "Ada Okafor", aldermoor, Role.ADMIN, "seed");
        Actor raviA = new Actor(ravi, "ravi.menon@aldermoor.test", "Ravi Menon", aldermoor, Role.REVIEWER, "seed");
        Actor lenaA = new Actor(lena, "lena.fischer@aldermoor.test", "Lena Fischer", aldermoor, Role.OPERATOR, "seed");
        Actor miraK = new Actor(mira, "mira.kowalski@kestrel.test", "Mira Kowalski", kestrel, Role.ADMIN, "seed");

        // Accounts and opening balances (minor units). Fictional businesses only.
        Map<String, UUID> a = new LinkedHashMap<>();
        Instant t = setup.plus(Duration.ofMinutes(20));
        String[][] aldermoorAccounts = {
                {"harbor", "Harbor Street Pottery", "USD", "4000000"},
                {"bright", "Brightwater Analytics", "USD", "12000000"},
                {"copper", "Copperleaf Studio", "USD", "1800000"},
                {"north", "Northgate Freight Co-op", "USD", "7500000"},
                {"willow", "Willow & Pine Florists", "USD", "950000"},
                {"quarry", "Quarry Lane Imports", "USD", "2200000"},
                {"oldmill", "Old Mill Bakery", "USD", "120000"},
                {"fjord", "Fjordline Design GmbH", "EUR", "3000000"},
                {"atelier", "Atelier Rousseau", "EUR", "1500000"},
                {"thistle", "Thistle & Thorn Ltd", "GBP", "2000000"},
                {"marlow", "Marlow Cycle Works", "GBP", "800000"},
        };
        for (String[] row : aldermoorAccounts) {
            t = t.plusSeconds(37);
            a.put(row[0], accountService.createAt(row[1], row[2], adaA, t));
        }
        int fundingNo = 1;
        for (String[] row : aldermoorAccounts) {
            t = t.plusSeconds(53);
            accountService.fund(a.get(row[0]), Long.parseLong(row[3]), key("fund"),
                    "SIM-OPEN-" + String.format("%04d", fundingNo++), "Opening balance (simulated funds)", adaA, t);
        }
        Map<String, UUID> k = new LinkedHashMap<>();
        String[][] kestrelAccounts = {
                {"vantage", "Vantage Robotics BV", "EUR", "5000000"},
                {"lumen", "Lumen Archive", "EUR", "1200000"},
                {"ostra", "Ostra Field Services", "EUR", "2600000"},
        };
        for (String[] row : kestrelAccounts) {
            t = t.plusSeconds(41);
            k.put(row[0], accountService.createAt(row[1], row[2], miraK, t));
        }
        for (String[] row : kestrelAccounts) {
            t = t.plusSeconds(47);
            accountService.fund(k.get(row[0]), Long.parseLong(row[3]), key("fund"),
                    "SIM-OPEN-" + String.format("%04d", fundingNo++), "Opening balance (simulated funds)", miraK, t);
        }

        Random rnd = new Random(SEED);
        Map<String, UUID> refs = new LinkedHashMap<>();
        for (int day = 1; day <= 30; day++) {
            Instant dayStart = start.plus(day, ChronoUnit.DAYS);
            List<Planned> plan = new ArrayList<>();
            boolean quarryActive = day < 19;
            List<String> usdSources = new ArrayList<>(List.of("harbor", "bright", "copper", "north", "willow"));
            List<String> usdTargets = new ArrayList<>(List.of("harbor", "bright", "copper", "north"));
            if (quarryActive) {
                usdSources.add("quarry");
                usdTargets.add("quarry");
            }
            int count = day == 30 ? 3 : 3 + rnd.nextInt(3);
            for (int i = 0; i < count; i++) {
                String src = usdSources.get(rnd.nextInt(usdSources.size()));
                String dst;
                do {
                    dst = usdTargets.get(rnd.nextInt(usdTargets.size()));
                } while (dst.equals(src));
                long amount = 2000 + rnd.nextInt(93000);
                Instant at = dayStart.plus(Duration.ofMinutes(8 * 60 + rnd.nextInt(600))).plusSeconds(rnd.nextInt(60));
                String memo = MEMOS[rnd.nextInt(MEMOS.length)];
                String s = src;
                String d = dst;
                plan.add(new Planned(at, () -> regular(a.get(s), a.get(d), "USD", amount, memo, lenaA, at)));
            }
            if (day % 2 == 0) {
                boolean forward = rnd.nextBoolean();
                long amount = 5000 + rnd.nextInt(60000);
                Instant at = dayStart.plus(Duration.ofMinutes(9 * 60 + rnd.nextInt(480)));
                String memo = MEMOS[rnd.nextInt(MEMOS.length)];
                plan.add(new Planned(at, () -> regular(a.get(forward ? "fjord" : "atelier"), a.get(forward ? "atelier" : "fjord"),
                        "EUR", amount, memo, lenaA, at)));
            }
            if (day % 3 == 0) {
                boolean forward = rnd.nextBoolean();
                long amount = 3000 + rnd.nextInt(40000);
                Instant at = dayStart.plus(Duration.ofMinutes(10 * 60 + rnd.nextInt(420)));
                String memo = MEMOS[rnd.nextInt(MEMOS.length)];
                plan.add(new Planned(at, () -> regular(a.get(forward ? "thistle" : "marlow"), a.get(forward ? "marlow" : "thistle"),
                        "GBP", amount, memo, lenaA, at)));
            }
            if (day % 2 == 1) {
                List<String> ks = List.of("vantage", "lumen", "ostra");
                String src = ks.get(rnd.nextInt(3));
                String dst = ks.get((ks.indexOf(src) + 1 + rnd.nextInt(2)) % 3);
                long amount = 4000 + rnd.nextInt(80000);
                Instant at = dayStart.plus(Duration.ofMinutes(9 * 60 + rnd.nextInt(480)));
                String memo = MEMOS[rnd.nextInt(MEMOS.length)];
                plan.add(new Planned(at, () -> regular(k.get(src), k.get(dst), "EUR", amount, memo, miraK, at)));
            }

            // Deliberate scenarios, each reproducible and visible in the UI.
            switch (day) {
                case 3 -> {
                    plan.add(new Planned(dayStart.plus(Duration.ofHours(10).plusMinutes(15)), () ->
                            create(a.get("oldmill"), a.get("harbor"), "USD", 120000, "Final settlement before closure", lenaA,
                                    dayStart.plus(Duration.ofHours(10).plusMinutes(15)))));
                    plan.add(new Planned(dayStart.plus(Duration.ofHours(16)), () ->
                            accountService.changeStatusAt(a.get("oldmill"), AccountService.StatusAction.CLOSE,
                                    "Customer relationship ended (sandbox scenario)", adaA, dayStart.plus(Duration.ofHours(16)))));
                }
                case 4 -> {
                    Instant p1 = dayStart.plus(Duration.ofHours(11).plusMinutes(5));
                    Instant p2 = dayStart.plus(Duration.ofHours(15).plusMinutes(40));
                    plan.add(new Planned(p1, () -> create(a.get("harbor"), a.get("bright"), "USD", 48000, "Workshop booking", lenaA, p1)));
                    plan.add(new Planned(p2, () -> create(a.get("copper"), a.get("north"), "USD", 48000, "Courier account top-up", lenaA, p2)));
                }
                case 12 -> {
                    Instant f1 = dayStart.plus(Duration.ofHours(14).plusMinutes(20));
                    Instant f2 = f1.plus(Duration.ofMinutes(4));
                    plan.add(new Planned(f1, () -> create(a.get("willow"), a.get("bright"), "USD", 980000, "Seasonal stock prepayment", lenaA, f1)));
                    plan.add(new Planned(f2, () -> create(a.get("willow"), a.get("bright"), "USD", 980000, "Seasonal stock prepayment (retry)", lenaA, f2)));
                }
                case 13 -> {
                    Instant c = dayStart.plus(Duration.ofHours(10));
                    Instant d = c.plus(Duration.ofMinutes(42));
                    plan.add(new Planned(c, () -> refs.put("approved", create(a.get("bright"), a.get("north"), "USD", 1450000,
                            "Annual freight contract", lenaA, c))));
                    plan.add(new Planned(d, () -> transfers.decideAt(caseFor(refs.get("approved")), TransferService.Decision.APPROVE,
                            "Invoice NGF-2291 checked against the signed contract", raviA, d)));
                }
                case 15 -> {
                    Instant importAt = dayStart.plus(Duration.ofHours(9).plusMinutes(30));
                    plan.add(new Planned(importAt, () -> seedReconciliation(aldermoor, start.plus(1, ChronoUnit.DAYS),
                            start.plus(15, ChronoUnit.DAYS), lenaA, importAt)));
                }
                case 17 -> {
                    Instant c = dayStart.plus(Duration.ofHours(11).plusMinutes(30));
                    Instant d = dayStart.plus(Duration.ofHours(13).plusMinutes(5));
                    plan.add(new Planned(c, () -> refs.put("rejected", create(a.get("north"), a.get("copper"), "USD", 1100000,
                            "Studio fit-out deposit", lenaA, c))));
                    plan.add(new Planned(d, () -> transfers.decideAt(caseFor(refs.get("rejected")), TransferService.Decision.REJECT,
                            "Counterparty invoice not on file; sender asked to resubmit", raviA, d)));
                }
                case 19 -> {
                    Instant f = dayStart.plus(Duration.ofHours(16));
                    Instant tr = f.plus(Duration.ofMinutes(30));
                    plan.add(new Planned(f, () -> accountService.changeStatusAt(a.get("quarry"), AccountService.StatusAction.FREEZE,
                            "Sandbox scenario: ownership documents pending", adaA, f)));
                    plan.add(new Planned(tr, () -> create(a.get("quarry"), a.get("harbor"), "USD", 30000, "Tile samples", lenaA, tr)));
                }
                case 20 -> {
                    Instant p1 = dayStart.plus(Duration.ofHours(10).plusMinutes(50));
                    Instant p2 = dayStart.plus(Duration.ofHours(14).plusMinutes(5));
                    plan.add(new Planned(p1, () -> create(a.get("north"), a.get("harbor"), "USD", 48000, "Display shelving", lenaA, p1)));
                    plan.add(new Planned(p2, () -> create(a.get("bright"), a.get("copper"), "USD", 48000, "Brand photography", lenaA, p2)));
                }
                case 22 -> {
                    Instant c = dayStart.plus(Duration.ofHours(10).plusMinutes(10));
                    plan.add(new Planned(c, () -> refs.put("reversed", create(a.get("harbor"), a.get("copper"), "USD", 86000,
                            "Glaze supplies", lenaA, c))));
                }
                case 23 -> {
                    Instant r = dayStart.plus(Duration.ofHours(9).plusMinutes(20));
                    plan.add(new Planned(r, () -> transfers.reverseAt(refs.get("reversed"),
                            "Duplicate payment instruction confirmed by the sender", raviA, r)));
                }
                case 29 -> {
                    Instant c = dayStart.plus(Duration.ofHours(15));
                    plan.add(new Planned(c, () -> create(a.get("bright"), a.get("harbor"), "USD", 1275000,
                            "Kiln replacement grant", lenaA, c)));
                }
                case 30 -> {
                    Instant burst = now.minus(Duration.ofMinutes(95));
                    for (int i = 0; i < 6; i++) {
                        Instant at = burst.plus(Duration.ofSeconds(80L * i));
                        long amount = 4000 + 900L * i;
                        String dst = i % 2 == 0 ? "north" : "harbor";
                        plan.add(new Planned(at, () -> create(a.get("copper"), a.get(dst), "USD", amount, "Courier label batch", lenaA, at)));
                    }
                }
                default -> {
                }
            }
            plan.stream()
                    .filter(p -> p.at().isBefore(now.minus(Duration.ofMinutes(5))))
                    .sorted(Comparator.comparing(Planned::at))
                    .forEach(p -> p.run().run());
        }
    }

    private void regular(UUID src, UUID dst, String currency, long amount, String memo, Actor actor, Instant at) {
        var source = accounts.find(actor.workspaceId(), src).orElseThrow();
        long available = source.availableMinor();
        long value = amount;
        if (available < value + 50_000) {
            value = available / 4;
        }
        if (value < 1_000) {
            return;
        }
        create(src, dst, currency, value, memo, actor, at);
    }

    private UUID create(UUID src, UUID dst, String currency, long amount, String memo, Actor actor, Instant at) {
        return transfers.createAt(new TransferCommand("TRANSFER", src, dst, currency, amount, memo, null, key("trf")), actor, at)
                .transferId();
    }

    private UUID caseFor(UUID transferId) {
        return jdbc.sql("SELECT id FROM risk_cases WHERE transfer_id = :t").param("t", transferId).query(UUID.class).single();
    }

    private void seedReconciliation(UUID ws, Instant from, Instant to, Actor actor, Instant at) {
        String csv = reconciliation.sampleStatement(ws, from, to);
        String name = "aldermoor-clearing-" + from.toString().substring(0, 10) + "-to-" + to.minusSeconds(1).toString().substring(0, 10) + ".csv";
        UUID importId = reconciliation.importStatementAt("ledger-clearing-v1", name, "Sandbox clearing partner (fictional)",
                csv.getBytes(StandardCharsets.UTF_8), actor, at);
        record Line(UUID id, String code, String candidates) {
        }
        List<Line> lines = jdbc.sql("""
                        SELECT id, exception_code, candidates::text AS candidates FROM statement_lines
                         WHERE import_id = :i AND status = 'EXCEPTION' ORDER BY line_no
                        """)
                .param("i", importId)
                .query((rs, n) -> new Line(rs.getObject("id", UUID.class), rs.getString("exception_code"), rs.getString("candidates")))
                .list();
        for (Line line : lines) {
            if ("NO_REFERENCE_AMBIGUOUS".equals(line.code()) || "NO_REFERENCE_SINGLE_CANDIDATE".equals(line.code())) {
                UUID first = UUID.fromString(line.candidates().replaceAll("(?s).*?\"transferId\"\\s*:\\s*\"([0-9a-f-]{36})\".*", "$1"));
                reconciliation.manualMatchAt(line.id(), first, "Value date and clearing advice text match the earlier transfer",
                        actor, at.plus(Duration.ofMinutes(12)));
            } else if ("UNKNOWN_REFERENCE".equals(line.code())) {
                reconciliation.dismissAt(line.id(), "Partner fee adjustment; not a ledger transfer. Raised with the partner.",
                        actor, at.plus(Duration.ofMinutes(15)));
            }
        }
    }

    private String key(String prefix) {
        keyCounter++;
        return "seed-" + prefix + "-" + String.format("%05d", keyCounter);
    }
}
