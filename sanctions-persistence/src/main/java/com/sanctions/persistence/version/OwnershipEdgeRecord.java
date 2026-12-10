package com.sanctions.persistence.version;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Corporate ownership edge stored in {@code sanction_ownership_edges} for OFAC 50% Rule evaluation.
 */
public record OwnershipEdgeRecord(
        UUID edgeId,
        String datasetVersionId,
        String ownerCanonicalId,
        String assetCanonicalId,
        BigDecimal ownershipPercentage,
        String relationshipType,
        String sourceDataset
) {}
