package dev.ledgerline.payments.api;

import dev.ledgerline.payments.config.LedgerlineProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Bearer keys: client keys open the payment API, only the admin key opens /admin. */
@Component
@Order(1)
@ConditionalOnBooleanProperty("ledgerline.roles.api")
class AuthFilter extends OncePerRequestFilter {
    static final String CLIENT_ID = "ledgerline.clientId";

    private final LedgerlineProperties properties;
    private final Problems problems;

    AuthFilter(LedgerlineProperties properties, Problems problems) {
        if (properties.adminKey() == null || properties.adminKey().isBlank()
                || properties.clientKeys() == null || properties.clientKeys().isEmpty()
                || properties.clientKeys().values().stream().anyMatch(String::isBlank)) {
            throw new IllegalStateException("ledgerline.admin-key and ledgerline.client-keys must be set and not blank");
        }
        this.properties = properties;
        this.problems = problems;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getServletPath().startsWith("/v3/api-docs");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : "";
        String path = request.getServletPath();
        String client = path.equals("/admin") || path.startsWith("/admin/")
                ? (same(token, properties.adminKey()) ? "admin" : null)
                : clientFor(token);
        if (client == null) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            problems.write(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "A valid API key is required");
            return;
        }
        request.setAttribute(CLIENT_ID, client);
        chain.doFilter(request, response);
    }

    private String clientFor(String token) {
        String found = null;
        for (Map.Entry<String, String> e : properties.clientKeys().entrySet()) {
            if (same(token, e.getValue())) found = e.getKey();
        }
        return found;
    }

    /** Constant-time, so response timing does not reveal how much of a key was right. */
    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
