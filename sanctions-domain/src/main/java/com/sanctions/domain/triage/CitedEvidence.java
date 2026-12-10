package com.sanctions.domain.triage;

public record CitedEvidence(
        EvidenceAttribute attribute,
        String buyerValue,
        String sanctionValue,
        String toolCallId,
        String sourceJsonPath,
        String exactSourceExcerpt,
        boolean hardExclusion,
        boolean contradictsSanctionMatch
) {}
