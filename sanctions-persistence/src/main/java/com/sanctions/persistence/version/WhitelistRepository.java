package com.sanctions.persistence.version;

import static com.sanctions.persistence.support.PgJdbcSupport.getInstant;
import static com.sanctions.persistence.support.PgJdbcSupport.getUuid;
import static com.sanctions.persistence.support.PgJdbcSupport.toJsonArray;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.compliance.WhitelistEntry;
import com.sanctions.domain.spi.WhitelistPort;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Repository for {@code merchant_customer_whitelist}, implementing {@link WhitelistPort}
 * and providing batch delta invalidation by changed {@code canonical_id} sets.
 */
@Repository
public class WhitelistRepository implements WhitelistPort {

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    public WhitelistRepository(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @Override
    public Optional<WhitelistEntry> findValidEntry(
            UUID merchantId,
            String partyFingerprintHash,
            String matchedCanonicalId
    ) {
        return jdbcClient.sql("""
                SELECT * FROM merchant_customer_whitelist
                WHERE merchant_id = :merchantId
                  AND party_fingerprint_hash = :partyFingerprintHash
                  AND matched_canonical_id = :matchedCanonicalId
                  AND invalidated_at IS NULL
                LIMIT 1
                """)
                .param("merchantId", merchantId)
                .param("partyFingerprintHash", partyFingerprintHash)
                .param("matchedCanonicalId", matchedCanonicalId)
                .query(this::mapRow)
                .optional();
    }

    public WhitelistEntry createEntry(
            UUID merchantId,
            String partyFingerprintHash,
            String matchedCanonicalId,
            String datasetVersionId,
            UUID approvedDispositionId
    ) {
        Objects.requireNonNull(merchantId, "merchantId must not be null");
        Objects.requireNonNull(partyFingerprintHash, "partyFingerprintHash must not be null");
        Objects.requireNonNull(matchedCanonicalId, "matchedCanonicalId must not be null");
        Objects.requireNonNull(datasetVersionId, "datasetVersionId must not be null");
        Objects.requireNonNull(approvedDispositionId, "approvedDispositionId must not be null");

        return jdbcClient.sql("""
                INSERT INTO merchant_customer_whitelist (
                    merchant_id,
                    party_fingerprint_hash,
                    matched_canonical_id,
                    dataset_version_id,
                    approved_disposition_id
                ) VALUES (
                    :merchantId,
                    :partyFingerprintHash,
                    :matchedCanonicalId,
                    :datasetVersionId,
                    :approvedDispositionId
                )
                RETURNING *
                """)
                .param("merchantId", merchantId)
                .param("partyFingerprintHash", partyFingerprintHash)
                .param("matchedCanonicalId", matchedCanonicalId)
                .param("datasetVersionId", datasetVersionId)
                .param("approvedDispositionId", approvedDispositionId)
                .query(this::mapRow)
                .single();
    }

    /**
     * Batch-invalidates all currently active whitelist entries matching any {@code canonical_id}
     * in {@code changedCanonicalIds} when a sanctions list delta is published.
     *
     * @return number of whitelist entries invalidated
     */
    public int invalidateByCanonicalIds(Set<String> changedCanonicalIds, String reason) {
        if (changedCanonicalIds == null || changedCanonicalIds.isEmpty()) {
            return 0;
        }
        String effectiveReason = (reason == null || reason.isBlank())
                ? "SANCTIONS_DATASET_DELTA"
                : reason;

        return jdbcClient.sql("""
                UPDATE merchant_customer_whitelist
                SET invalidated_at = now(),
                    invalidation_reason = :reason
                WHERE invalidated_at IS NULL
                  AND matched_canonical_id = ANY(
                      ARRAY(SELECT jsonb_array_elements_text(CAST(:canonicalIdsJson AS jsonb)))
                  )
                """)
                .param("reason", effectiveReason)
                .param("canonicalIdsJson", toJsonArray(objectMapper, changedCanonicalIds))
                .update();
    }

    public boolean invalidateById(UUID merchantId, UUID whitelistId, String reason) {
        String effectiveReason = (reason == null || reason.isBlank()) ? "MANUAL_REVOCATION" : reason;
        int updated = jdbcClient.sql("""
                UPDATE merchant_customer_whitelist
                SET invalidated_at = now(),
                    invalidation_reason = :reason
                WHERE merchant_id = :merchantId
                  AND whitelist_id = :whitelistId
                  AND invalidated_at IS NULL
                """)
                .param("merchantId", merchantId)
                .param("whitelistId", whitelistId)
                .param("reason", effectiveReason)
                .update();
        return updated > 0;
    }

    public List<WhitelistEntry> findActiveByMerchant(UUID merchantId) {
        return jdbcClient.sql("""
                SELECT * FROM merchant_customer_whitelist
                WHERE merchant_id = :merchantId
                  AND invalidated_at IS NULL
                ORDER BY created_at DESC
                """)
                .param("merchantId", merchantId)
                .query(this::mapRow)
                .list();
    }

    public List<WhitelistEntry> findAllByMerchant(UUID merchantId, int limit) {
        return jdbcClient.sql("""
                SELECT * FROM merchant_customer_whitelist
                WHERE merchant_id = :merchantId
                ORDER BY created_at DESC
                LIMIT :limit
                """)
                .param("merchantId", merchantId)
                .param("limit", limit)
                .query(this::mapRow)
                .list();
    }

    private WhitelistEntry mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new WhitelistEntry(
                getUuid(rs, "whitelist_id"),
                getUuid(rs, "merchant_id"),
                rs.getString("party_fingerprint_hash"),
                rs.getString("matched_canonical_id"),
                rs.getString("dataset_version_id"),
                getUuid(rs, "approved_disposition_id"),
                getInstant(rs, "created_at"),
                getInstant(rs, "invalidated_at"),
                rs.getString("invalidation_reason")
        );
    }
}
