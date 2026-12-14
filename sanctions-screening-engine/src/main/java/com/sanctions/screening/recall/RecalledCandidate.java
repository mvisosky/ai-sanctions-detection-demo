package com.sanctions.screening.recall;

import com.sanctions.domain.screening.SanctionedEntityDocument;
import java.util.List;
import java.util.Objects;

/**
 * A Stage 1 candidate together with the recall-side signals Stage 2 needs to score it.
 *
 * @param entity               the listed entity as stored in the index
 * @param nameVariants         extra romanizations of the entity's strong names, derived by the ETL
 *                             from the native-script originals (never from weak aliases)
 * @param semanticSimilarity   cosine similarity between the screened organisation name and the
 *                             closest listed name vector, or {@code null} when the candidate was not
 *                             found by the embedding search
 * @param semanticMatchedName  the listed name that vector belongs to
 * @param semanticModelId      identifier of the embedding model that produced the similarity
 */
public record RecalledCandidate(
        SanctionedEntityDocument entity,
        List<String> nameVariants,
        Double semanticSimilarity,
        String semanticMatchedName,
        String semanticModelId
) {
    public RecalledCandidate {
        Objects.requireNonNull(entity, "entity must not be null");
        nameVariants = nameVariants == null ? List.of() : List.copyOf(nameVariants);
    }

    /** A candidate with no recall-side signals, as produced by a plain lexical recall. */
    public static RecalledCandidate of(SanctionedEntityDocument entity) {
        return new RecalledCandidate(entity, List.of(), null, null, null);
    }

    public RecalledCandidate withSemanticSignal(double similarity, String matchedName, String modelId) {
        return new RecalledCandidate(entity, nameVariants, similarity, matchedName, modelId);
    }
}
