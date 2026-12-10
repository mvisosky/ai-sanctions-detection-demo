package com.sanctions.api.auth;

import com.sanctions.domain.identity.AuthenticatedPrincipal;
import com.sanctions.persistence.security.RlsSessionBinder;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Holds the active {@link AuthenticatedPrincipal} for the current request thread/virtual thread
 * and binds PostgreSQL RLS session context ({@code app.current_merchant_id} / {@code app.is_platform_admin}).
 */
@Component
public class TenantContextHolder {

    private static final ThreadLocal<AuthenticatedPrincipal> CURRENT = new ThreadLocal<>();

    private final RlsSessionBinder rlsSessionBinder;

    public TenantContextHolder(ObjectProvider<RlsSessionBinder> rlsSessionBinderProvider) {
        this.rlsSessionBinder = rlsSessionBinderProvider.getIfAvailable();
    }

    public static void set(AuthenticatedPrincipal principal) {
        if (principal == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(principal);
        }
    }

    public static Optional<AuthenticatedPrincipal> current() {
        AuthenticatedPrincipal local = CURRENT.get();
        if (local != null) {
            return Optional.of(local);
        }
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthenticatedPrincipal principal) {
            return Optional.of(principal);
        }
        return Optional.empty();
    }

    public static UUID requireTenantId() {
        return current()
                .map(AuthenticatedPrincipal::tenantId)
                .orElseThrow(() -> new IllegalStateException("No tenant context bound to current request"));
    }

    public static AuthenticatedPrincipal requirePrincipal() {
        return current()
                .orElseThrow(() -> new IllegalStateException("No authenticated principal in current request"));
    }

    public static void clear() {
        CURRENT.remove();
    }

    /**
     * Binds PostgreSQL transaction-local RLS context matching the current {@link AuthenticatedPrincipal}.
     */
    public void bindCurrentRlsContext() {
        if (rlsSessionBinder == null) {
            return;
        }
        Optional<AuthenticatedPrincipal> principalOpt = current();
        if (principalOpt.isEmpty()) {
            rlsSessionBinder.clear();
            return;
        }
        AuthenticatedPrincipal principal = principalOpt.get();
        if (principal.isPlatformStaff()) {
            rlsSessionBinder.bindPlatformAdmin();
        } else if (principal.tenantId() != null) {
            rlsSessionBinder.bindTenant(principal.tenantId());
        } else {
            rlsSessionBinder.clear();
        }
    }

    public void bindTenantRls(UUID merchantId) {
        if (rlsSessionBinder != null && merchantId != null) {
            rlsSessionBinder.bindTenant(merchantId);
        }
    }

    public void bindPlatformAdminRls() {
        if (rlsSessionBinder != null) {
            rlsSessionBinder.bindPlatformAdmin();
        }
    }
}
