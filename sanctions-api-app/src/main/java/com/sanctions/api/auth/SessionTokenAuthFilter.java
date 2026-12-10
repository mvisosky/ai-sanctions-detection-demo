package com.sanctions.api.auth;

import com.sanctions.domain.identity.AuthenticatedPrincipal;
import com.sanctions.domain.identity.PlatformRole;
import com.sanctions.domain.identity.TenantRole;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates opaque BFF session tokens issued by Passwordless Magic Link or Self-Signup
 * (accepted via {@code Authorization: Bearer sg_sess_...} or {@code SANCTIONS_SESSION} cookie).
 */
public class SessionTokenAuthFilter extends OncePerRequestFilter {

    public static final String SESSION_COOKIE_NAME = "SANCTIONS_SESSION";

    private final SessionTokenService sessionTokenService;

    public SessionTokenAuthFilter(SessionTokenService sessionTokenService) {
        this.sessionTokenService = sessionTokenService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() != null) {
            filterChain.doFilter(request, response);
            return;
        }

        String token = extractSessionToken(request);
        if (token != null) {
            Optional<AuthenticatedPrincipal> principalOpt = sessionTokenService.resolveSession(token);
            if (principalOpt.isPresent()) {
                AuthenticatedPrincipal principal = principalOpt.get();
                List<GrantedAuthority> authorities = buildAuthorities(principal);
                UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                        principal, null, authorities);
                SecurityContextHolder.getContext().setAuthentication(auth);
                TenantContextHolder.set(principal);
            }
        }

        try {
            filterChain.doFilter(request, response);
        } finally {
            TenantContextHolder.clear();
        }
    }

    private String extractSessionToken(HttpServletRequest request) {
        String authHeader = request.getHeader("Authorization");
        if (authHeader != null && authHeader.startsWith("Bearer sg_sess_")) {
            return authHeader.substring(7).trim();
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (SESSION_COOKIE_NAME.equals(cookie.getName()) && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                    return cookie.getValue().trim();
                }
            }
        }
        return null;
    }

    public static List<GrantedAuthority> buildAuthorities(AuthenticatedPrincipal principal) {
        List<GrantedAuthority> authorities = new ArrayList<>();
        for (TenantRole role : principal.tenantRoles()) {
            authorities.add(new SimpleGrantedAuthority("ROLE_" + role.name()));
        }
        for (PlatformRole role : principal.platformRoles()) {
            authorities.add(new SimpleGrantedAuthority("ROLE_" + role.name()));
        }
        return authorities;
    }
}
