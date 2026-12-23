package dev.ledgerline.payments.api;

import dev.ledgerline.payments.ratelimit.RateLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Limits writes by clients. Runs after {@link AuthFilter}, so the client is known. */
@Component
@Order(2)
@ConditionalOnBooleanProperty("ledgerline.roles.api")
class RateLimitFilter extends OncePerRequestFilter {
    private final RateLimiter limiter;
    private final Problems problems;

    RateLimitFilter(RateLimiter limiter, Problems problems) {
        this.limiter = limiter;
        this.problems = problems;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod()) || "admin".equals(request.getAttribute(AuthFilter.CLIENT_ID));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Duration wait = limiter.acquire((String) request.getAttribute(AuthFilter.CLIENT_ID));
        if (wait.isPositive()) {
            response.setHeader("Retry-After", String.valueOf(Math.ceilDiv(wait.toMillis(), 1000)));
            problems.write(response, HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Too many requests, slow down");
            return;
        }
        chain.doFilter(request, response);
    }
}
