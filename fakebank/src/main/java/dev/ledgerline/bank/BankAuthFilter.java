package dev.ledgerline.bank;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class BankAuthFilter extends OncePerRequestFilter {
    private final String apiKey;
    private final String adminKey;

    BankAuthFilter(@Value("${bank.api-key}") String apiKey, @Value("${bank.admin-key}") String adminKey) {
        if (apiKey.isBlank() || adminKey.isBlank()) {
            throw new IllegalStateException("BANK_API_KEY and BANK_ADMIN_KEY must be set");
        }
        this.apiKey = apiKey;
        this.adminKey = adminKey;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String expected = "Bearer " + (request.getServletPath().startsWith("/admin") ? adminKey : apiKey);
        String actual = String.valueOf(request.getHeader("Authorization"));
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8))) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        chain.doFilter(request, response);
    }
}
