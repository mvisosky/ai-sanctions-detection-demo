package com.sanctions.domain.spi;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns an organisation name into a dense vector for multilingual semantic matching.
 *
 * <p>Implementations must run locally: screened names are personal or commercial data and must not
 * be sent to an external service to be embedded.
 */
public interface NameEmbeddingPort {

    /** Whether a model is loaded. When {@code false} callers skip the semantic vector channel. */
    boolean isEnabled();

    /** Stable identifier of the model, recorded with every semantic match for audit. */
    String modelId();

    /** Length of the vectors returned by {@link #embed(String)}. */
    int dimension();

    /** Returns an L2-normalized vector for {@code name}. */
    float[] embed(String name);

    default List<float[]> embedAll(List<String> names) {
        List<float[]> vectors = new ArrayList<>(names.size());
        for (String name : names) {
            vectors.add(embed(name));
        }
        return vectors;
    }

    /** Port used when no embedding model is configured. */
    NameEmbeddingPort DISABLED = new NameEmbeddingPort() {
        @Override
        public boolean isEnabled() {
            return false;
        }

        @Override
        public String modelId() {
            return "none";
        }

        @Override
        public int dimension() {
            return 0;
        }

        @Override
        public float[] embed(String name) {
            throw new IllegalStateException("No name embedding model is configured");
        }
    };
}
