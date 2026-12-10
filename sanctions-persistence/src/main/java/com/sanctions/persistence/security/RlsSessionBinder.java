package com.sanctions.persistence.security;

import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Binds PostgreSQL transaction-local RLS session variables ({@code app.current_merchant_id}
 * and {@code app.is_platform_admin}) via {@code set_config(..., true)}.
 *
 * <p>Must be invoked inside an active database transaction (e.g., {@code @Transactional})
 * so {@code SET LOCAL} semantics automatically clear when the connection returns to the pool.
 */
@Component
public class RlsSessionBinder {

    private final JdbcClient jdbcClient;

    public RlsSessionBinder(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    public void bindTenant(UUID merchantId) {
        Objects.requireNonNull(merchantId, "merchantId must not be null");
        jdbcClient.sql("SELECT set_config('app.is_platform_admin', 'false', true) AS is_admin, "
                        + "set_config('app.current_merchant_id', :merchantId, true) AS merchant_id")
                .param("merchantId", merchantId.toString())
                .query()
                .singleRow();
    }

    public void bindPlatformAdmin() {
        jdbcClient.sql("SELECT set_config('app.current_merchant_id', '', true) AS merchant_id, "
                        + "set_config('app.is_platform_admin', 'true', true) AS is_admin")
                .query()
                .singleRow();
    }

    public void clear() {
        jdbcClient.sql("SELECT set_config('app.current_merchant_id', '', true) AS merchant_id, "
                        + "set_config('app.is_platform_admin', 'false', true) AS is_admin")
                .query()
                .singleRow();
    }
}
