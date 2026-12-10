package com.sanctions.domain.triage;

import java.io.Serializable;

public record CitedEvidence(
        EvidenceAttribute attribute,
        String buyerValue,
        String sanctionValue,
        String toolCallId,
        String sourceJsonPath,
        String exactSourceExcerpt,
        boolean hardExclusion,
        boolean contradictsSanctionMatch
) implements Serializable {}
