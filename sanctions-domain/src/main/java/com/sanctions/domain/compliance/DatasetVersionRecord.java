package com.sanctions.domain.compliance;

import java.time.Instant;

public record DatasetVersionRecord(
        String datasetVersionId,
        String indexName,
        String sourceTimestamp,
        long docCount,
        String status,
        Instant createdAt,
        Instant activatedAt
) {}
