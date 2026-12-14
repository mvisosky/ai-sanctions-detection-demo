package com.sanctions.matching.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanctions.domain.spi.NameEmbeddingPort;
import com.sanctions.matching.score.NameMatchingSettings;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * Runs the real multilingual embedding model. Skipped unless a model path is given, because the
 * model files are downloaded separately ({@code scripts/fetch-embedding-model.sh}):
 *
 * <pre>
 * mvn test -pl sanctions-name-matching -am -Dtest=OnnxNameEmbeddingModelTest \
 *     -Dsanctions.embedding.model-path=/workspace/models/paraphrase-multilingual-MiniLM-L12-v2/model.onnx
 * </pre>
 *
 * <p>Besides checking that the model loads and is deterministic, this test is the calibration record
 * for the cosine thresholds in {@link NameMatchingSettings}: the pairs below are what the floor and
 * the "full" level were chosen against. Re-run it when changing the model or the thresholds.
 */
@EnabledIfSystemProperty(named = "sanctions.embedding.model-path", matches = ".+")
class OnnxNameEmbeddingModelTest {

    /** Same organisation under a synonym or in another language. */
    private static final List<String[]> SAME_ORGANISATION = List.of(
            new String[] {"Eagle Pharmaceuticals", "Eagle Drugs"},
            new String[] {"Eagles Pharma Inc", "Eagle Drugs Co."},
            new String[] {"Red Star Shipping", "Red Star Maritime"},
            new String[] {"Iran Air", "Iran Airlines"},
            new String[] {"Volga Bank", "Волга Банк"},
            new String[] {"Bank of Russia", "Банк России"},
            new String[] {"Bank of Russia", "Banque de Russie"},
            new String[] {"Golden Dragon Trading", "金龙贸易"},
            new String[] {"Northern Lights Oil Company", "Нефтяная компания Северное сияние"},
            new String[] {"Eagle Medicines", "Aigle Médicaments"});

    /** Different organisations, some sharing a word or a line of business. */
    private static final List<String[]> DIFFERENT_ORGANISATION = List.of(
            new String[] {"Eagle Pharma", "Falcon Drugs"},
            new String[] {"Eagle Pharma", "Eagle Construction"},
            new String[] {"Red Star Shipping", "Blue Moon Shipping"},
            new String[] {"Bank of China", "Bank of India"},
            new String[] {"Volga Bank", "Danube Bank"},
            new String[] {"Alpha Trading LLC", "Omega Trading LLC"},
            new String[] {"Sunrise Electronics", "Sunset Foods"},
            new String[] {"Acme Steel", "Zenith Insurance"});

    private static NameEmbeddingPort model;

    @BeforeAll
    static void loadModel() {
        model = OnnxNameEmbeddingAdapter.loadOrDisabled(
                System.getProperty("sanctions.embedding.model-path"),
                System.getProperty("sanctions.embedding.tokenizer-path", ""),
                "calibration");
        assertThat(model.isEnabled()).as("embedding model must load from the given path").isTrue();
    }

    @Test
    void modelLoadsWithTheExpectedDimensionAndIsDeterministic() {
        assertThat(model.dimension()).isEqualTo(384);

        float[] first = model.embed("Eagle Drugs Co.");
        float[] second = model.embed("Eagle Drugs Co.");
        assertThat(first).hasSize(384).containsExactly(second);
        assertThat(cosine(first, first)).isCloseTo(1.0, org.assertj.core.api.Assertions.within(1e-5));

        List<float[]> batch = model.embedAll(List.of("Eagle Drugs Co.", "Волга Банк"));
        assertThat(cosine(batch.get(0), first)).isGreaterThan(0.9999);
    }

    @Test
    void cosineThresholdsSeparateSameFromDifferentOrganisations() {
        NameMatchingSettings settings = NameMatchingSettings.defaults();
        StringBuilder report = new StringBuilder("\nEmbedding calibration (cosine):\n");

        double lowestSame = 1.0;
        int sameAboveFloor = 0;
        for (String[] pair : SAME_ORGANISATION) {
            double cos = cosine(model.embed(pair[0]), model.embed(pair[1]));
            lowestSame = Math.min(lowestSame, cos);
            if (cos >= settings.embeddingCosineFloor()) {
                sameAboveFloor++;
            }
            report.append(String.format(Locale.ROOT, "  same       %.3f  %s  ~  %s%n", cos, pair[0], pair[1]));
        }
        double highestDifferent = -1.0;
        for (String[] pair : DIFFERENT_ORGANISATION) {
            double cos = cosine(model.embed(pair[0]), model.embed(pair[1]));
            highestDifferent = Math.max(highestDifferent, cos);
            report.append(String.format(Locale.ROOT, "  different  %.3f  %s  ~  %s%n", cos, pair[0], pair[1]));
        }
        report.append(String.format(Locale.ROOT, "  floor=%.2f full=%.2f lowestSame=%.3f highestDifferent=%.3f%n",
                settings.embeddingCosineFloor(), settings.embeddingCosineFull(), lowestSame, highestDifferent));
        System.out.println(report);

        // No different-organisation pair may count as an embedding match at all.
        assertThat(highestDifferent)
                .as("highest cosine among different organisations%s", report)
                .isLessThan(settings.embeddingCosineFloor());
        // The floor must still let most genuine synonym and translation pairs through. It is not
        // expected to catch all of them: the model does not reliably translate a distinctive word
        // ("Eagle" / "Aigle"), which is why the dictionary channel exists alongside it.
        assertThat(sameAboveFloor)
                .as("same-organisation pairs at or above the floor%s", report)
                .isGreaterThanOrEqualTo(6);
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
        }
        return dot;
    }
}
