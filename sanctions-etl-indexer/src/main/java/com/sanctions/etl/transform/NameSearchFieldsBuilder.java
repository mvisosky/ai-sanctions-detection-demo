package com.sanctions.etl.transform;

import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.spi.NameEmbeddingPort;
import com.sanctions.etl.source.FtMEntityRecord;
import com.sanctions.etl.transform.NameSearchFields.NameVector;
import com.sanctions.matching.NameKind;
import com.sanctions.matching.NameMatchingRuleset;
import com.sanctions.matching.analysis.NameAnalyzer;
import com.sanctions.matching.keys.NameSearchKeys;
import com.sanctions.matching.keys.NameSearchKeys.IndexKeys;
import com.sanctions.matching.text.ScriptAwareRomanizer.Romanization;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Derives {@link NameSearchFields} for an entity from its raw FollowTheMoney record.
 *
 * <p>Only strong-name sources are read ({@link EntityNormalizer#rawStrongNames}). {@code weakAlias}
 * values never contribute a variant, a key or a vector, so an uncorroborated weak alias still cannot
 * be recalled or scored through any derived field.
 */
public class NameSearchFieldsBuilder {

    /** Upper bound on embedded names per entity, to keep index size and ETL time predictable. */
    public static final int MAX_VECTORS_PER_ENTITY = 8;

    private final NameAnalyzer analyzer;
    private final NameSearchKeys searchKeys;
    private final NameEmbeddingPort embeddingPort;

    public NameSearchFieldsBuilder() {
        this(new NameAnalyzer(), NameEmbeddingPort.DISABLED);
    }

    public NameSearchFieldsBuilder(NameAnalyzer analyzer, NameEmbeddingPort embeddingPort) {
        this.analyzer = Objects.requireNonNull(analyzer, "analyzer must not be null");
        this.searchKeys = new NameSearchKeys(analyzer);
        this.embeddingPort = embeddingPort == null ? NameEmbeddingPort.DISABLED : embeddingPort;
    }

    public NameSearchFields build(FtMEntityRecord entity, SanctionedEntityDocument document) {
        Objects.requireNonNull(entity, "entity must not be null");
        Objects.requireNonNull(document, "document must not be null");

        List<String> rawStrongNames = distinctNonBlank(EntityNormalizer.rawStrongNames(entity));
        NameKind kind = NameKind.of(document.schemaType());

        IndexKeys keys = searchKeys.forIndex(rawStrongNames, kind);
        return new NameSearchFields(
                romanizationVariants(rawStrongNames, document),
                List.copyOf(keys.nameKeys()),
                List.copyOf(keys.phoneticKeys()),
                NameMatchingRuleset.VERSION,
                nameVectors(rawStrongNames, document));
    }

    /** Romanizations beyond the generic one already stored in {@code strong_names}. */
    private List<String> romanizationVariants(List<String> rawStrongNames, SanctionedEntityDocument document) {
        Set<String> known = new LinkedHashSet<>();
        for (String strongName : document.strongNames()) {
            known.add(strongName.toLowerCase(Locale.ROOT));
        }
        Set<String> variants = new LinkedHashSet<>();
        for (String raw : rawStrongNames) {
            List<Romanization> romanizations = analyzer.romanizer().romanize(raw);
            for (int i = 1; i < romanizations.size(); i++) {
                String text = romanizations.get(i).text();
                if (known.add(text.toLowerCase(Locale.ROOT))) {
                    variants.add(text);
                }
            }
        }
        return List.copyOf(variants);
    }

    /**
     * Embeds organisation names in their original script; multilingual embedding models are trained
     * on native text, not on romanizations. Only actively sanctioned organisations are embedded.
     */
    private List<NameVector> nameVectors(List<String> rawStrongNames, SanctionedEntityDocument document) {
        if (!embeddingPort.isEnabled() || !document.activeSanction()
                || document.schemaType() == null || !document.schemaType().isCorporate()) {
            return List.of();
        }
        List<String> names = rawStrongNames.size() > MAX_VECTORS_PER_ENTITY
                ? rawStrongNames.subList(0, MAX_VECTORS_PER_ENTITY)
                : rawStrongNames;
        if (names.isEmpty()) {
            return List.of();
        }
        List<float[]> vectors = embeddingPort.embedAll(names);
        List<NameVector> out = new ArrayList<>(names.size());
        for (int i = 0; i < names.size(); i++) {
            out.add(new NameVector(names.get(i), vectors.get(i)));
        }
        return out;
    }

    private static List<String> distinctNonBlank(List<String> values) {
        Set<String> distinct = new LinkedHashSet<>();
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                distinct.add(value.trim());
            }
        }
        return List.copyOf(distinct);
    }
}
