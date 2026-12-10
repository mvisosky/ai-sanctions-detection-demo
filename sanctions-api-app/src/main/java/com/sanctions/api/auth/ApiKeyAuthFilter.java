package com.sanctions.api.auth;

import com.sanctions.api.auth.AuthStore.ApiKeyPrincipalMatch;
import com.sanctions.domain.identity.AuthMethod;
import com.sanctions.domain.identity.AuthenticatedPrincipal;
import com.sanctions.domain.identity.TenantRole;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates scoped M2M API Keys via {@code X-API-Key} header using SHA-256 lookup
 * against {@code tenant_api_keys}.
 */
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    public static final String API_KEY_HEADER = "X-API-Key";

    private final AuthStore authStore;

    public ApiKeyAuthFilter(AuthStore authStore) {
        this.authStore = authStore;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() != null) {
            filterChain.doFilter(request, response);
            return;
        }

        String rawApiKey = request.getHeader(API_KEY_HEADER);
        if (rawApiKey == null || rawApiKey.isBlank()) {
            filterChain.doFilter(request, response);
            return;
        }

        String sha256 = SessionTokenService.sha256Hex(rawApiKey.trim());
        Optional<ApiKeyPrincipalMatch> matchOpt = authStore.findActiveApiKeyBySha256(sha256);
        if (matchOpt.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":\"invalid_api_key\",\"message\":\"API key is invalid or revoked\"}");
            return;
        }

        ApiKeyPrincipalMatch match = matchOpt.get();
        authStore.touchApiKeyLastUsed(match.apiKeyId(), Instant.now());

        AuthenticatedPrincipal principal = new AuthenticatedPrincipal(
                match.apiKeyId(),
                "apikey:" + match.name(),
                match.merchantId(),
                Set.of(TenantRole.L1_ANALYST),
                Set.of(),
                AuthMethod.API_KEY,
                match.apiKeyId().toString()
        );

        List<GrantedAuthority> authorities = new ArrayList<>();
        authorities.add(new SimpleGrantedAuthority("ROLE_API_CLIENT"));
        authorities.add(new SimpleGrantedAuthority("ROLE_L1_ANALYST"));
        for (String scope : match.scopes()) {
            authorities.add(new SimpleGrantedAuthority("SCOPE_" + scope));
        }

        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                principal, null, authorities);
        SecurityContextHolder.getContext().setAuthentication(auth);
        TenantContextHolder.set(principal);

        try {
            filterChain.doFilter(request, response);
        } finally {
            TenantContextHolder.clear();
        }
    }
}
