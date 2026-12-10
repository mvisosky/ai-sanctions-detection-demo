package com.sanctions.api.auth;

import com.sanctions.connector.shopify.ShopifySessionTokenValidator;
import com.sanctions.connector.shopify.ShopifySessionTokenValidator.InvalidShopifySessionTokenException;
import com.sanctions.connector.shopify.ShopifySessionTokenValidator.ShopifySessionClaims;
import com.sanctions.domain.identity.AuthMethod;
import com.sanctions.domain.identity.AuthenticatedPrincipal;
import com.sanctions.domain.identity.TenantRole;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates Shopify App Bridge v4 HS256 Session Token JWTs presented via {@code Authorization: Bearer <jwt>}.
 */
public class ShopifySessionTokenAuthFilter extends OncePerRequestFilter {

    private final ShopifySessionTokenValidator validator;
    private final AuthStore authStore;

    public ShopifySessionTokenAuthFilter(ShopifySessionTokenValidator validator, AuthStore authStore) {
        this.validator = validator;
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

        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            filterChain.doFilter(request, response);
            return;
        }

        String token = authHeader.substring(7).trim();
        // Only treat 3-segment JWTs as Shopify session tokens; opaque sg_sess_ tokens belong to SessionTokenAuthFilter
        if (token.startsWith("sg_sess_") || token.split("\\.").length != 3) {
            filterChain.doFilter(request, response);
            return;
        }

        try {
            ShopifySessionClaims claims = validator.validate(token);
            UUID merchantId = authStore.findMerchantIdByShopifyDomain(claims.shopDomain())
                    .orElseGet(() -> UUID.nameUUIDFromBytes(claims.shopDomain().getBytes(StandardCharsets.UTF_8)));

            UUID userId = UUID.nameUUIDFromBytes((claims.shopDomain() + ":" + claims.sub()).getBytes(StandardCharsets.UTF_8));
            AuthenticatedPrincipal principal = new AuthenticatedPrincipal(
                    userId,
                    "shopify-user-" + claims.sub() + "@" + claims.shopDomain(),
                    merchantId,
                    Set.of(TenantRole.TENANT_ADMIN),
                    Set.of(),
                    AuthMethod.SHOPIFY_SESSION_TOKEN,
                    claims.jti()
            );

            UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                    principal,
                    null,
                    List.of(
                            new SimpleGrantedAuthority("ROLE_TENANT_ADMIN"),
                            new SimpleGrantedAuthority("ROLE_SHOPIFY_EMBEDDED")
                    )
            );
            SecurityContextHolder.getContext().setAuthentication(authentication);
            TenantContextHolder.set(principal);
        } catch (InvalidShopifySessionTokenException ignored) {
            // Do not authenticate invalid JWT; downstream authorization rules will return 401/403
        }

        try {
            filterChain.doFilter(request, response);
        } finally {
            TenantContextHolder.clear();
        }
    }
}
