package dev.ledger.web;

import dev.ledger.support.Fixtures;
import dev.ledger.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** HTTP-level checks: authentication, CSRF, roles, tenant isolation, validation and export safety. */
class ApiSecurityTest extends IntegrationTest {

    private static String body(UUID src, UUID dst, String ccy, String amount) {
        return "{\"sourceAccountId\":\"" + src + "\",\"destinationAccountId\":\"" + dst + "\",\"currency\":\"" + ccy
                + "\",\"amountMinor\":\"" + amount + "\",\"memo\":\"api test\"}";
    }

    /** MockMvc records the Set-Cookie header but not always the parsed cookie, so read the header. */
    private static Cookie xsrf(MvcResult result) {
        for (String h : result.getResponse().getHeaders("Set-Cookie")) {
            if (h.startsWith("XSRF-TOKEN=")) {
                return new Cookie("XSRF-TOKEN", h.substring("XSRF-TOKEN=".length(), h.indexOf(';') > 0 ? h.indexOf(';') : h.length()));
            }
        }
        return null;
    }

    @Test
    void demoDirectoryIsPublicButNeverContainsPasswords() throws Exception {
        Fixtures.Ws w = fx.workspace();
        String body = mvc.perform(get("/api/auth/demo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.demoMode").value(true))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains(w.admin().email());
        assertThat(body.toLowerCase()).doesNotContain("password").doesNotContain("$2a$").doesNotContain(Fixtures.PASSWORD);
    }

    @Test
    void unauthenticatedRequestsGet401AndNoData() throws Exception {
        Fixtures.Ws w = fx.workspace();
        mvc.perform(get("/api/workspaces/" + w.id() + "/accounts"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    @Test
    void loginRotatesSessionAndRequiresCsrfForMutations() throws Exception {
        Fixtures.Ws w = fx.workspace();
        MvcResult csrfResult = mvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn();
        Cookie xsrf = xsrf(csrfResult);
        assertThat(xsrf).isNotNull();
        MockHttpSession anonymous = (MockHttpSession) csrfResult.getRequest().getSession(true);
        String anonymousId = anonymous.getId();

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + w.operator().email() + "\",\"password\":\"wrong-password\"}")
                        .cookie(xsrf).header("X-XSRF-TOKEN", xsrf.getValue()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + w.operator().email() + "\",\"password\":\"" + Fixtures.PASSWORD + "\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_TOKEN_INVALID"));

        MvcResult login = mvc.perform(post("/api/auth/login").session(anonymous).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + w.operator().email().toUpperCase() + "\",\"password\":\"" + Fixtures.PASSWORD + "\"}")
                        .cookie(xsrf).header("X-XSRF-TOKEN", xsrf.getValue()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.email").value(w.operator().email()))
                .andExpect(jsonPath("$.memberships[0].role").value("OPERATOR"))
                .andReturn();
        MockHttpSession session = (MockHttpSession) login.getRequest().getSession(false);
        assertThat(session).isNotNull();
        assertThat(session.getId()).isNotEqualTo(anonymousId);
        String body = login.getResponse().getContentAsString();
        assertThat(body).doesNotContain("password").doesNotContain("$2a$");

        mvc.perform(get("/api/workspaces/" + w.id() + "/accounts").session(session)).andExpect(status().isOk());
        mvc.perform(post("/api/workspaces/" + w.id() + "/transfers").session(session).header("Idempotency-Key", "api-key-0001")
                        .contentType(MediaType.APPLICATION_JSON).content(body(UUID.randomUUID(), UUID.randomUUID(), "USD", "100")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_TOKEN_INVALID"));
    }

    @Test
    void nonMembersSeeNotFoundAndLowRolesSeeForbidden() throws Exception {
        Fixtures.Ws mine = fx.workspace();
        Fixtures.Ws theirs = fx.workspace();
        UUID a = fx.account(theirs, "Theirs A", "USD", 10_000);
        UUID b = fx.account(theirs, "Theirs B", "USD", 0);

        mvc.perform(get("/api/workspaces/" + theirs.id() + "/accounts").with(fx.as(mine.admin())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("WORKSPACE_NOT_FOUND"));
        mvc.perform(get("/api/workspaces/" + mine.id() + "/accounts/" + a).with(fx.as(mine.admin())))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/workspaces/" + theirs.id() + "/transfers/export.csv").with(fx.as(mine.admin())))
                .andExpect(status().isNotFound());

        mvc.perform(post("/api/workspaces/" + theirs.id() + "/transfers").with(fx.as(theirs.viewer())).with(fx.csrf())
                        .header("Idempotency-Key", "api-key-viewer").contentType(MediaType.APPLICATION_JSON).content(body(a, b, "USD", "100")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ROLE_REQUIRED"));
        mvc.perform(post("/api/workspaces/" + theirs.id() + "/accounts").with(fx.as(theirs.operator())).with(fx.csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Nope\",\"currency\":\"USD\"}"))
                .andExpect(status().isForbidden());
        assertThat(fx.posted(b)).isZero();
    }

    @Test
    void transferApiValidatesAmountsKeysAndCurrency() throws Exception {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 10_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID e = fx.account(w, "Euro", "EUR", 0);
        String url = "/api/workspaces/" + w.id() + "/transfers";

        for (String bad : new String[]{"-100", "0", "10.50", "1e3", "100000000001", "999999999999999999999", " 100", "abc"}) {
            mvc.perform(post(url).with(fx.as(w.operator())).with(fx.csrf()).header("Idempotency-Key", "api-key-" + Math.abs(bad.hashCode()))
                            .contentType(MediaType.APPLICATION_JSON).content(body(a, b, "USD", bad)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errors[0].field").value("amountMinor"));
        }
        mvc.perform(post(url).with(fx.as(w.operator())).with(fx.csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body(a, b, "USD", "100")))
                .andExpect(status().isBadRequest());
        mvc.perform(post(url).with(fx.as(w.operator())).with(fx.csrf()).header("Idempotency-Key", "short")
                        .contentType(MediaType.APPLICATION_JSON).content(body(a, b, "USD", "100")))
                .andExpect(status().isBadRequest());
        mvc.perform(post(url).with(fx.as(w.operator())).with(fx.csrf()).header("Idempotency-Key", "api-key-ccy-001")
                        .contentType(MediaType.APPLICATION_JSON).content(body(a, e, "USD", "100")))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("CURRENCY_MISMATCH"));
        mvc.perform(post(url).with(fx.as(w.operator())).with(fx.csrf()).header("Idempotency-Key", "api-key-ccy-002")
                        .contentType(MediaType.APPLICATION_JSON).content(body(a, b, "XYZ", "100")))
                .andExpect(status().isBadRequest());

        String huge = "{\"memo\":\"" + "x".repeat(70_000) + "\"}";
        mvc.perform(post(url).with(fx.as(w.operator())).with(fx.csrf()).header("Idempotency-Key", "api-key-huge-01")
                        .contentType(MediaType.APPLICATION_JSON).content(huge))
                .andExpect(status().isPayloadTooLarge());
        assertThat(fx.posted(b)).isZero();
    }

    @Test
    void transferApiReplaysAndConflicts() throws Exception {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 10_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        String url = "/api/workspaces/" + w.id() + "/transfers";
        mvc.perform(post(url).with(fx.as(w.operator())).with(fx.csrf()).header("Idempotency-Key", "api-key-replay-1")
                        .contentType(MediaType.APPLICATION_JSON).content(body(a, b, "USD", "2500")))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "false"))
                .andExpect(jsonPath("$.state").value("POSTED"));
        mvc.perform(post(url).with(fx.as(w.operator())).with(fx.csrf()).header("Idempotency-Key", "api-key-replay-1")
                        .contentType(MediaType.APPLICATION_JSON).content(body(a, b, "USD", "2500")))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"));
        mvc.perform(post(url).with(fx.as(w.operator())).with(fx.csrf()).header("Idempotency-Key", "api-key-replay-1")
                        .contentType(MediaType.APPLICATION_JSON).content(body(a, b, "USD", "2600")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"))
                .andExpect(jsonPath("$.existingReference").exists());
        assertThat(fx.posted(b)).isEqualTo(2_500);
    }

    @Test
    void csvExportsNeutraliseFormulaCells() throws Exception {
        Fixtures.Ws w = fx.workspace();
        UUID evil = fx.account(w, "=HYPERLINK(\"http://example.invalid\",\"x\")", "USD", 10_000);
        UUID plus = fx.account(w, "+SUM(A1:A2)", "USD", 0);
        fx.transfer(w.operator(), evil, plus, "USD", 100);

        String csv = mvc.perform(get("/api/workspaces/" + w.id() + "/transfers/export.csv").with(fx.as(w.viewer())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(csv).contains("\"'=HYPERLINK(\"\"http://example.invalid\"\",\"\"x\"\")\"");
        assertThat(csv).contains("'+SUM(A1:A2)");
        for (String line : csv.split("\r\n")) {
            for (String cell : line.split(",")) {
                String c = cell.startsWith("\"") ? cell.substring(1) : cell;
                assertThat(c).doesNotStartWith("=").doesNotStartWith("+").doesNotStartWith("@");
            }
        }
        String entries = mvc.perform(get("/api/workspaces/" + w.id() + "/accounts/" + plus + "/entries.csv").with(fx.as(w.viewer())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(entries).doesNotContain(",=").doesNotContain(",+SUM");
    }

    @Test
    void repeatedFailedSignInsAreRateLimited() throws Exception {
        Fixtures.Ws w = fx.workspace();
        int last = 0;
        for (int i = 0; i < 11; i++) {
            last = mvc.perform(post("/api/auth/login").with(fx.csrf()).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"" + w.viewer().email() + "\",\"password\":\"guess-" + i + "\"}"))
                    .andReturn().getResponse().getStatus();
        }
        assertThat(last).isEqualTo(429);
        mvc.perform(post("/api/auth/login").with(fx.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + w.viewer().email() + "\",\"password\":\"" + Fixtures.PASSWORD + "\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
    }

    @Test
    void auditLogDoesNotStorePasswords() throws Exception {
        Fixtures.Ws w = fx.workspace();
        MvcResult csrfResult = mvc.perform(get("/api/auth/csrf")).andReturn();
        Cookie xsrf = xsrf(csrfResult);
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + w.admin().email() + "\",\"password\":\"hunter2-not-it\"}")
                .cookie(xsrf).header("X-XSRF-TOKEN", xsrf.getValue()));
        long leaked = fx.count("SELECT count(*) FROM audit_events WHERE details::text LIKE '%hunter2%'");
        assertThat(leaked).isZero();
        assertThat(fx.count("SELECT count(*) FROM audit_events WHERE action = 'auth.login_failed' AND details::text LIKE ?",
                "%" + w.admin().email() + "%")).isGreaterThanOrEqualTo(1);
    }
}
