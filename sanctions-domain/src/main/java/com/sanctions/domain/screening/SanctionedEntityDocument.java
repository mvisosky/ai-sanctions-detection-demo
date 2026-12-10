package com.sanctions.domain.screening;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serializable;
import java.util.List;

/**
 * Canonical OpenSearch document representation stored in sanctions_entities_&lt;dataset_version_id&gt;.
 */
public record SanctionedEntityDocument(
        @JsonProperty("entity_id") String entityId,
        @JsonProperty("canonical_id") String canonicalId,
        @JsonProperty("content_hash") String contentHash,
        @JsonProperty("schema_type") EntitySchemaType schemaType,
        @JsonProperty("program_tier") ProgramTier programTier,
        @JsonProperty("active_sanction") boolean activeSanction,
        @JsonProperty("strong_names") List<String> strongNames,
        @JsonProperty("weak_aliases") List<String> weakAliases,
        @JsonProperty("legal_forms") List<String> legalForms,
        @JsonProperty("countries") List<String> countries,
        @JsonProperty("birth_dates") List<String> birthDates,
        @JsonProperty("birth_years") List<Integer> birthYears,
        @JsonProperty("id_numbers") List<String> idNumbers,
        @JsonProperty("sanction_programs") List<String> sanctionPrograms
) implements Serializable {
    public SanctionedEntityDocument {
        strongNames = strongNames == null ? List.of() : List.copyOf(strongNames);
        weakAliases = weakAliases == null ? List.of() : List.copyOf(weakAliases);
        legalForms = legalForms == null ? List.of() : List.copyOf(legalForms);
        countries = countries == null ? List.of() : List.copyOf(countries);
        birthDates = birthDates == null ? List.of() : List.copyOf(birthDates);
        birthYears = birthYears == null ? List.of() : List.copyOf(birthYears);
        idNumbers = idNumbers == null ? List.of() : List.copyOf(idNumbers);
        sanctionPrograms = sanctionPrograms == null ? List.of() : List.copyOf(sanctionPrograms);
    }
}
