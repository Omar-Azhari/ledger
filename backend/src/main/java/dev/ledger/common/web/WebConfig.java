package dev.ledger.common.web;

import dev.ledger.common.LedgerProperties;
import dev.ledger.identity.LedgerPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.time.Clock;
import java.util.Set;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private static final Set<String> MUTATING = Set.of("POST", "PUT", "PATCH", "DELETE");

    private final LedgerProperties props;
    private final RateLimiter rateLimiter;

    public WebConfig(LedgerProperties props, RateLimiter rateLimiter) {
        this.props = props;
        this.rateLimiter = rateLimiter;
    }

    @Bean
    static Clock clock() {
        return Clock.systemUTC();
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
                if (!props.roles().api()) {
                    ProblemWriter.write(response, request, 503, "API_ROLE_DISABLED",
                            "This instance runs background roles only and does not serve the API.");
                    return false;
                }
                if (MUTATING.contains(request.getMethod())
                        && SecurityContextHolder.getContext().getAuthentication() != null
                        && SecurityContextHolder.getContext().getAuthentication().getPrincipal() instanceof LedgerPrincipal p) {
                    long retry = rateLimiter.hit("mutate:" + p.userId(), props.security().mutationsPerMinute());
                    if (retry > 0) {
                        response.setHeader("Retry-After", Long.toString(retry));
                        ProblemWriter.write(response, request, 429, "RATE_LIMITED",
                                "Too many changes in a short time. Wait " + retry + " seconds.");
                        return false;
                    }
                }
                return true;
            }
        }).addPathPatterns("/api/**").excludePathPatterns("/api/auth/**");
    }
}
