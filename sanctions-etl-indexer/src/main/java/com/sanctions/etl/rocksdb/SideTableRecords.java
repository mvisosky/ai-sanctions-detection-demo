package com.sanctions.etl.rocksdb;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;
import java.util.List;

/**
 * Value records stored in RocksDB side-table column families during Pass 1
 * and joined during Pass 2 streaming entity emission.
 */
public final class SideTableRecords {

    private SideTableRecords() {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SanctionSideRecord(
            String edgeId,
            String targetEntityId,
            List<String> programs,
            String authority,
            String status,
            String startDate,
            String endDate,
            List<String> datasets
    ) {
        public SanctionSideRecord {
            programs = programs == null ? List.of() : List.copyOf(programs);
            datasets = datasets == null ? List.of() : List.copyOf(datasets);
        }

        public boolean isActive() {
            if (endDate != null && !endDate.isBlank()) {
                return false;
            }
            if (status != null) {
                String normalized = status.trim().toLowerCase();
                if (normalized.contains("delist")
                        || normalized.contains("removed")
                        || normalized.contains("expired")
                        || normalized.contains("revoked")
                        || normalized.contains("inactive")) {
                    return false;
                }
            }
            return true;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record IdentificationSideRecord(
            String edgeId,
            String holderEntityId,
            String type,
            String number,
            String country
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record OwnershipEdgeRecord(
            String edgeId,
            String ownerEntityId,
            String assetEntityId,
            BigDecimal percentage,
            String role,
            String startDate,
            String endDate
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DirectorshipSideRecord(
            String edgeId,
            String directorEntityId,
            String organizationEntityId,
            String role,
            String startDate,
            String endDate
    ) {}
}
