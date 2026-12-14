package com.sanctions.matching.semantic;

import com.sanctions.domain.spi.NameEmbeddingPort;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.onnx.OnnxEmbeddingModel;
import dev.langchain4j.model.embedding.onnx.PoolingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link NameEmbeddingPort} backed by a multilingual sentence-embedding model run in-process with
 * ONNX Runtime through LangChain4j. Nothing is sent over the network.
 *
 * <p>The model files are not part of the repository. {@code scripts/fetch-embedding-model.sh}
 * downloads them; see the README. Use {@link #loadOrDisabled} so a missing or unreadable model
 * switches the semantic vector channel off instead of failing start-up.
 */
public final class OnnxNameEmbeddingAdapter implements NameEmbeddingPort {

    private static final Logger log = LoggerFactory.getLogger(OnnxNameEmbeddingAdapter.class);

    private final OnnxEmbeddingModel model;
    private final String modelId;
    private final int dimension;

    private OnnxNameEmbeddingAdapter(OnnxEmbeddingModel model, String modelId, int dimension) {
        this.model = model;
        this.modelId = modelId;
        this.dimension = dimension;
    }

    /**
     * Loads the model, or returns {@link NameEmbeddingPort#DISABLED} when no path is configured, a
     * file is missing, or the model cannot be initialised.
     *
     * @param modelPath     path to the {@code .onnx} file; blank disables the channel
     * @param tokenizerPath path to the Hugging Face {@code tokenizer.json}
     * @param modelId       identifier recorded with each semantic match, e.g. the model name and revision
     */
    public static NameEmbeddingPort loadOrDisabled(String modelPath, String tokenizerPath, String modelId) {
        if (modelPath == null || modelPath.isBlank()) {
            return NameEmbeddingPort.DISABLED;
        }
        Path model = Path.of(modelPath.trim());
        Path tokenizer = tokenizerPath == null || tokenizerPath.isBlank()
                ? model.resolveSibling("tokenizer.json")
                : Path.of(tokenizerPath.trim());
        if (!Files.isRegularFile(model) || !Files.isRegularFile(tokenizer)) {
            log.warn("Name embedding model not found (model={}, tokenizer={}); semantic vector matching is disabled. "
                    + "Run scripts/fetch-embedding-model.sh to download it.", model, tokenizer);
            return NameEmbeddingPort.DISABLED;
        }
        try {
            OnnxEmbeddingModel onnx = new OnnxEmbeddingModel(model, tokenizer, PoolingMode.MEAN);
            float[] probe = onnx.embed("probe").content().vector();
            String id = modelId == null || modelId.isBlank() ? model.getFileName().toString() : modelId.trim();
            log.info("Loaded name embedding model {} ({} dimensions) from {}", id, probe.length, model);
            return new OnnxNameEmbeddingAdapter(onnx, id, probe.length);
        } catch (RuntimeException | LinkageError ex) {
            log.warn("Failed to load name embedding model from {}; semantic vector matching is disabled: {}",
                    model, ex.toString());
            return NameEmbeddingPort.DISABLED;
        }
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public String modelId() {
        return modelId;
    }

    @Override
    public int dimension() {
        return dimension;
    }

    @Override
    public float[] embed(String name) {
        Objects.requireNonNull(name, "name must not be null");
        return normalize(model.embed(name).content().vector());
    }

    @Override
    public List<float[]> embedAll(List<String> names) {
        if (names.isEmpty()) {
            return List.of();
        }
        List<TextSegment> segments = new ArrayList<>(names.size());
        for (String name : names) {
            segments.add(TextSegment.from(name));
        }
        List<Embedding> embeddings = model.embedAll(segments).content();
        List<float[]> vectors = new ArrayList<>(embeddings.size());
        for (Embedding embedding : embeddings) {
            vectors.add(normalize(embedding.vector()));
        }
        return vectors;
    }

    private static float[] normalize(float[] vector) {
        double sumSquares = 0.0;
        for (float v : vector) {
            sumSquares += (double) v * v;
        }
        if (sumSquares == 0.0) {
            return vector;
        }
        float norm = (float) Math.sqrt(sumSquares);
        float[] out = new float[vector.length];
        for (int i = 0; i < vector.length; i++) {
            out[i] = vector[i] / norm;
        }
        return out;
    }
}
