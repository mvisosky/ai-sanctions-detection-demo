package com.sanctions.triage.graph;

import com.sanctions.domain.compliance.WhitelistEntry;
import java.io.Serializable;

/**
 * Outcome of the deterministic precheck node prior to LLM enrichment.
 */
public record DeterministicPrecheckResult(
        boolean whitelisted,
        WhitelistEntry whitelistEntry,
        boolean hardIdMatch,
        String detail
) implements Serializable {
    public static DeterministicPrecheckResult whitelisted(WhitelistEntry entry) {
        return new DeterministicPrecheckResult(
                true,
                entry,
                false,
                "Matched active whitelist entry " + entry.whitelistId()
                        + " (dataset=" + entry.datasetVersionId() + ")"
        );
    }

    public static DeterministicPrecheckResult proceedToEnrichment(boolean hardIdMatch, String detail) {
        return new DeterministicPrecheckResult(false, null, hardIdMatch, detail);
    }
}
