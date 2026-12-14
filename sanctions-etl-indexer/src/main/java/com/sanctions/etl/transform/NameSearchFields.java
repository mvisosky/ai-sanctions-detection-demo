package com.sanctions.etl.transform;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Search-only fields derived from an entity's strong names and indexed next to the
 * {@code SanctionedEntityDocument}. They exist to make Stage 1 recall find spelling variants,
 * nicknames, business synonyms and sound-alikes.
 *
 * <p>They are deliberately not part of the domain document: they are excluded from
 * {@code content_hash} (so adding or changing them never invalidates whitelist entries) and are
 * never returned to the triage agent.
 *
 * @param nameVariants     extra romanizations of strong names (for example BGN for Cyrillic)
 * @param nameKeys         spelling, stem, lexicon-class, concept and skeleton keys
 * @param namePhoneticKeys phonetic codes
 * @param nameRuleset      version of the name-matching rules that produced the keys
 * @param nameVectors      embeddings of organisation names; empty when no model is configured
 */
public record NameSearchFields(
        @JsonProperty("name_variants") List<String> nameVariants,
        @JsonProperty("name_keys") List<String> nameKeys,
        @JsonProperty("name_phonetic_keys") List<String> namePhoneticKeys,
        @JsonProperty("name_ruleset") String nameRuleset,
        @JsonProperty("name_vectors") @JsonInclude(JsonInclude.Include.NON_EMPTY) List<NameVector> nameVectors
) {
    public NameSearchFields {
        nameVariants = nameVariants == null ? List.of() : List.copyOf(nameVariants);
        nameKeys = nameKeys == null ? List.of() : List.copyOf(nameKeys);
        namePhoneticKeys = namePhoneticKeys == null ? List.of() : List.copyOf(namePhoneticKeys);
        nameVectors = nameVectors == null ? List.of() : List.copyOf(nameVectors);
    }

    /** One listed name, in its original script, with its embedding. */
    public record NameVector(
            @JsonProperty("name") String name,
            @JsonProperty("vector") float[] vector
    ) {}
}
