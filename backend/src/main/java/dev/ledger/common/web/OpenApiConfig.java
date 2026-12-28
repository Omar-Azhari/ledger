package dev.ledger.common.web;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Metadata for the generated OpenAPI document served at /v3/api-docs. */
@Configuration
class OpenApiConfig {

    @Bean
    OpenAPI ledgerOpenApi() {
        return new OpenAPI().info(new Info()
                .title("Ledger sandbox API")
                .version("0.1.0")
                .description("""
                        Double-entry transaction engine for a sandbox. All accounts are synthetic and all \
                        amounts are simulated; nothing here moves real money or connects to a bank.

                        Conventions: amounts are decimal-digit strings of minor units (for example "1050" is \
                        10.50 USD). Every request after sign-in uses the session cookie and, for changes, the \
                        X-XSRF-TOKEN header copied from the XSRF-TOKEN cookie (GET /api/auth/csrf issues one). \
                        POST /transfers requires an Idempotency-Key header: the same key and body replay the \
                        original result with Idempotent-Replayed: true; the same key with a different body is \
                        409 IDEMPOTENCY_KEY_REUSED. Errors are RFC 9457 problem details with a stable "code" \
                        and the "requestId" also sent as X-Request-Id. POST /api/auth/logout is handled by the \
                        security filter chain and is not listed below."""));
    }
}
