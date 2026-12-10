package com.sanctions.triage.synthesis;

import com.sanctions.domain.triage.CitedEvidence;
import com.sanctions.domain.triage.DispositionMemo;
import com.sanctions.domain.triage.EvidenceAttribute;
import com.sanctions.domain.triage.RecommendedAction;
import dev.langchain4j.model.output.structured.Description;
import java.util.List;

/**
 * LangChain4j JSON Schema Structured Outputs models annotated with {@link Description}
 * for Gemini constrained decoding. Mapped deterministically to {@link DispositionMemo}.
 */
public final class TriageMemoSchema {

    private TriageMemoSchema() {}

    @Description("Structured L1 sanctions compliance triage disposition memo grounded exclusively in OK tool ledger outputs.")
    public record DispositionMemoPayload(
            @Description("Recommended triage action: RECOMMEND_CLEAR, REQUEST_RFI, or ESCALATE_L2.")
            RecommendedAction recommendedAction,

            @Description("Finite confidence score strictly between 0.0 and 1.0 inclusive.")
            double confidenceScore,

            @Description("Concise compliance analyst rationale summarizing verified evidence without fabricating unavailable facts.")
            String summaryRationale,

            @Description("List of grounded evidence items citing OK toolCallIds, exact Jayway sourceJsonPaths, and verbatim substrings.")
            List<CitedEvidencePayload> citedEvidence,

            @Description("List of missing disambiguating buyer identifiers (e.g. date_of_birth, corporate_registration_number) when REQUEST_RFI or inconclusive.")
            List<String> missingIdentifiers
    ) {
        public DispositionMemo toDomain() {
            List<CitedEvidence> domainEvidence = citedEvidence == null
                    ? List.of()
                    : citedEvidence.stream()
                    .filter(item -> item != null)
                    .map(CitedEvidencePayload::toDomain)
                    .toList();
            return new DispositionMemo(
                    recommendedAction,
                    confidenceScore,
                    summaryRationale == null ? "" : summaryRationale,
                    domainEvidence,
                    missingIdentifiers == null ? List.of() : List.copyOf(missingIdentifiers)
            );
        }
    }

    @Description("A single verified piece of evidence grounded in a tool ledger JSON payload.")
    public record CitedEvidencePayload(
            @Description("Evidence category: DATE_OF_BIRTH, CORPORATE_REGISTRY, ENTITY_TYPE, GEOGRAPHY, NAME_SIMILARITY, ORDER_HISTORY, EMAIL_DOMAIN, IDENTIFICATION, or OTHER.")
            EvidenceAttribute attribute,

            @Description("Observed buyer value from sanitized buyer data or merchant context.")
            String buyerValue,

            @Description("Sanctioned entity or authoritative registry value being compared.")
            String sanctionValue,

            @Description("Exact toolCallId from a Tool Ledger entry whose status is OK.")
            String toolCallId,

            @Description("Exact Jayway JsonPath expression starting with '$' resolving to a non-null node in that tool's payloadJson.")
            String sourceJsonPath,

            @Description("Non-empty verbatim substring copied character-for-character from the resolved JSON node value. Never paraphrase.")
            String exactSourceExcerpt,

            @Description("Set to true ONLY if attribute is DATE_OF_BIRTH, CORPORATE_REGISTRY, or ENTITY_TYPE and objectively rules out the match. Forbidden for all other attributes.")
            boolean hardExclusion,

            @Description("True if this verified evidence objectively contradicts the candidate sanction match.")
            boolean contradictsSanctionMatch
    ) {
        public CitedEvidence toDomain() {
            return new CitedEvidence(
                    attribute,
                    buyerValue,
                    sanctionValue,
                    toolCallId,
                    sourceJsonPath,
                    exactSourceExcerpt,
                    hardExclusion,
                    contradictsSanctionMatch
            );
        }
    }
}
