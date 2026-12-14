package com.sanctions.screening;

import com.sanctions.domain.spi.NameEmbeddingPort;
import com.sanctions.matching.NameMatcher;
import com.sanctions.matching.score.NameMatchingSettings;
import com.sanctions.matching.semantic.OnnxNameEmbeddingAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the shared name-matching library into the screening engine.
 *
 * <p>Every matching channel can be switched off under {@code sanctions.matching.channels.*}; all are
 * on by default. The embedding model is optional: with no
 * {@code sanctions.matching.semantic.embedding.model-path}, or if the model cannot be loaded, the
 * embedding port is disabled and dictionary-based semantic matching still applies.
 */
@Configuration
public class NameMatchingConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public NameMatchingSettings nameMatchingSettings(
            @Value("${sanctions.matching.channels.transliteration:true}") boolean transliteration,
            @Value("${sanctions.matching.channels.nickname:true}") boolean nickname,
            @Value("${sanctions.matching.channels.semantic:true}") boolean semantic,
            @Value("${sanctions.matching.channels.phonetic:true}") boolean phonetic,
            @Value("${sanctions.matching.channels.fuzzy:true}") boolean fuzzy,
            @Value("${sanctions.matching.soft-only-cap:0.84}") double softOnlyCap,
            @Value("${sanctions.matching.semantic.embedding.cosine-floor:0.80}") double cosineFloor,
            @Value("${sanctions.matching.semantic.embedding.cosine-full:0.92}") double cosineFull,
            @Value("${sanctions.matching.semantic.embedding.anchored-cap:0.90}") double anchoredCap
    ) {
        return new NameMatchingSettings(
                transliteration, nickname, semantic, phonetic, fuzzy,
                softOnlyCap, cosineFloor, cosineFull, anchoredCap);
    }

    @Bean
    @ConditionalOnMissingBean
    public NameMatcher nameMatcher(NameMatchingSettings settings) {
        return new NameMatcher(settings);
    }

    @Bean
    @ConditionalOnMissingBean
    public NameEmbeddingPort nameEmbeddingPort(
            @Value("${sanctions.matching.semantic.embedding.model-path:}") String modelPath,
            @Value("${sanctions.matching.semantic.embedding.tokenizer-path:}") String tokenizerPath,
            @Value("${sanctions.matching.semantic.embedding.model-id:}") String modelId
    ) {
        return OnnxNameEmbeddingAdapter.loadOrDisabled(modelPath, tokenizerPath, modelId);
    }
}
