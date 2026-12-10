package com.sanctions.persistence.version;

/**
 * Canonical sanctions entity content hash pair stored in {@code sanction_entity_hashes}.
 */
public record EntityHashEntry(
        String canonicalId,
        String contentHash
) {}
