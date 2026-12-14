package com.sanctions.etljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.domain.spi.NameEmbeddingPort;
import com.sanctions.etl.FtMTwoPassIngestionPipeline;
import com.sanctions.etl.FtMTwoPassIngestionPipeline.IngestionSummary;
import com.sanctions.etl.opensearch.DeltaWhitelistInvalidator;
import com.sanctions.etl.opensearch.OpenSearchClientFactory;
import com.sanctions.etl.opensearch.OpenSearchIndexLifecycleService;
import com.sanctions.etl.opensearch.OpenSearchIndexLifecycleService.AliasSwapResult;
import com.sanctions.etl.opensearch.OpenSearchIndexLifecycleService.CanaryVerificationReport;
import com.sanctions.etl.opensearch.OpenSearchIndexSchemaFactory;
import com.sanctions.etl.rocksdb.SideTableRecords;
import com.sanctions.etl.source.OpenSanctionsManifestParser;
import com.sanctions.etl.source.OpenSanctionsManifestParser.OpenSanctionsManifest;
import com.sanctions.etl.transform.EntityNormalizer;
import com.sanctions.etl.transform.IndexableEntity;
import com.sanctions.etl.transform.NameSearchFieldsBuilder;
import com.sanctions.etljob.DatasetPersistencePort.DeltaInvalidationSummary;
import com.sanctions.matching.analysis.NameAnalyzer;
import com.sanctions.matching.semantic.OnnxNameEmbeddingAdapter;
import com.sanctions.persistence.version.EntityHashEntry;
import com.sanctions.persistence.version.OwnershipEdgeRecord;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Executes the end-to-end OpenSanctions two-pass RocksDB ETL, blue/green OpenSearch swap,
 * PostgreSQL dataset version registration, ownership-edge capture, and delta whitelist invalidation.
 */
@Component
public class SanctionsEtlJobRunner {

    private static final Logger log = LoggerFactory.getLogger(SanctionsEtlJobRunner.class);
    private static final BigDecimal MAX_OWNERSHIP_PERCENTAGE = BigDecimal.valueOf(100);

    private final ObjectMapper objectMapper;
    private final String defaultOpenSearchUri;
    private final String openSearchUsername;
    private final String openSearchPassword;
    private final int defaultShards;
    private final int defaultReplicas;
    private final DatasetPersistencePort datasetPersistencePort;
    private final NameEmbeddingPort nameEmbeddingPort;

    @Autowired
    public SanctionsEtlJobRunner(
            ObjectMapper objectMapper,
            @Value("${sanctions.opensearch.uri:http://localhost:9200}") String defaultOpenSearchUri,
            @Value("${sanctions.opensearch.username:}") String openSearchUsername,
            @Value("${sanctions.opensearch.password:}") String openSearchPassword,
            @Value("${sanctions.etl.shards:1}") int defaultShards,
            @Value("${sanctions.etl.replicas:0}") int defaultReplicas,
            ObjectProvider<DatasetPersistencePort> datasetPersistencePortProvider,
            @Value("${sanctions.matching.semantic.embedding.model-path:}") String embeddingModelPath,
            @Value("${sanctions.matching.semantic.embedding.tokenizer-path:}") String embeddingTokenizerPath,
            @Value("${sanctions.matching.semantic.embedding.model-id:}") String embeddingModelId
    ) {
        this(
                objectMapper,
                defaultOpenSearchUri,
                openSearchUsername,
                openSearchPassword,
                defaultShards,
                defaultReplicas,
                datasetPersistencePortProvider.getIfAvailable(() -> DatasetPersistencePort.NO_OP),
                OnnxNameEmbeddingAdapter.loadOrDisabled(embeddingModelPath, embeddingTokenizerPath, embeddingModelId)
        );
    }

    public SanctionsEtlJobRunner(
            ObjectMapper objectMapper,
            String defaultOpenSearchUri,
            String openSearchUsername,
            String openSearchPassword,
            int defaultShards,
            int defaultReplicas
    ) {
        this(
                objectMapper,
                defaultOpenSearchUri,
                openSearchUsername,
                openSearchPassword,
                defaultShards,
                defaultReplicas,
                DatasetPersistencePort.NO_OP
        );
    }

    public SanctionsEtlJobRunner(
            ObjectMapper objectMapper,
            String defaultOpenSearchUri,
            String openSearchUsername,
            String openSearchPassword,
            int defaultShards,
            int defaultReplicas,
            DatasetPersistencePort datasetPersistencePort
    ) {
        this(
                objectMapper,
                defaultOpenSearchUri,
                openSearchUsername,
                openSearchPassword,
                defaultShards,
                defaultReplicas,
                datasetPersistencePort,
                NameEmbeddingPort.DISABLED
        );
    }

    public SanctionsEtlJobRunner(
            ObjectMapper objectMapper,
            String defaultOpenSearchUri,
            String openSearchUsername,
            String openSearchPassword,
            int defaultShards,
            int defaultReplicas,
            DatasetPersistencePort datasetPersistencePort,
            NameEmbeddingPort nameEmbeddingPort
    ) {
        this.nameEmbeddingPort = nameEmbeddingPort == null ? NameEmbeddingPort.DISABLED : nameEmbeddingPort;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.defaultOpenSearchUri = defaultOpenSearchUri;
        this.openSearchUsername = openSearchUsername;
        this.openSearchPassword = openSearchPassword;
        this.defaultShards = defaultShards;
        this.defaultReplicas = defaultReplicas;
        this.datasetPersistencePort = datasetPersistencePort == null
                ? DatasetPersistencePort.NO_OP
                : datasetPersistencePort;
        log.info("Initialized SanctionsEtlJobRunner with datasetPersistencePort={}, nameEmbeddingModel={}",
                this.datasetPersistencePort == DatasetPersistencePort.NO_OP
                        ? "NO_OP"
                        : this.datasetPersistencePort.getClass().getSimpleName(),
                this.nameEmbeddingPort.isEnabled() ? this.nameEmbeddingPort.modelId() : "disabled");
    }

    private NameSearchFieldsBuilder newSearchFieldsBuilder() {
        return new NameSearchFieldsBuilder(new NameAnalyzer(), nameEmbeddingPort);
    }

    private OpenSearchIndexSchemaFactory newSchemaFactory() {
        return nameEmbeddingPort.isEnabled()
                ? new OpenSearchIndexSchemaFactory(objectMapper, nameEmbeddingPort.dimension())
                : new OpenSearchIndexSchemaFactory(objectMapper);
    }

    public JobExecutionResult run(JobParameters params) throws IOException {
        Objects.requireNonNull(params, "params must not be null");
        if (params.dryRun()) {
            return runDry(params);
        }

        String opensearchUri = (params.openSearchUri() == null || params.openSearchUri().isBlank())
                ? defaultOpenSearchUri
                : params.openSearchUri();
        OpenSearchClient client = OpenSearchClientFactory.create(
                opensearchUri, openSearchUsername, openSearchPassword, objectMapper);
        try (var ignoredTransport = client._transport()) {
            OpenSearchIndexSchemaFactory schemaFactory = newSchemaFactory();
            DeltaWhitelistInvalidator invalidator = new DeltaWhitelistInvalidator();
            OpenSearchIndexLifecycleService lifecycleService = new OpenSearchIndexLifecycleService(
                    client, schemaFactory, invalidator);
            return runWithLifecycleService(params, lifecycleService, schemaFactory);
        }
    }

    private JobExecutionResult runDry(JobParameters params) throws IOException {
        validateInputFile(params.manifestPath(), "manifest-path");
        validateInputFile(params.ftmPath(), "ftm-path");

        OpenSanctionsManifestParser manifestParser = new OpenSanctionsManifestParser(objectMapper);
        OpenSanctionsManifest manifest = manifestParser.parse(params.manifestPath());
        log.info("Parsed OpenSanctions manifest: datasetVersionId={}, sourceTimestamp={}, entityCount={}",
                manifest.datasetVersionId(), manifest.sourceTimestamp(), manifest.entityCount());

        EntityNormalizer normalizer = new EntityNormalizer();
        FtMTwoPassIngestionPipeline pipeline = new FtMTwoPassIngestionPipeline(
                objectMapper, normalizer, OpenSearchIndexLifecycleService.BULK_BATCH_SIZE,
                newSearchFieldsBuilder());

        AtomicLong dryRunDocs = new AtomicLong();
        AtomicLong dryRunOwnership = new AtomicLong();
        IngestionSummary summary = pipeline.execute(
                params.ftmPath(),
                batch -> dryRunDocs.addAndGet(batch.size()),
                edgeBatch -> dryRunOwnership.addAndGet(edgeBatch.size())
        );
        log.info("[DRY-RUN] ETL completed cleanly: datasetVersionId={}, docs={}, ownershipEdges={}, "
                        + "pass1Ms={}, pass2Ms={}",
                manifest.datasetVersionId(), dryRunDocs.get(), dryRunOwnership.get(),
                summary.pass1ElapsedMs(), summary.pass2ElapsedMs());
        return new JobExecutionResult(
                manifest.datasetVersionId(),
                null,
                true,
                summary,
                null,
                null,
                null
        );
    }

    JobExecutionResult runWithLifecycleService(
            JobParameters params,
            OpenSearchIndexLifecycleService lifecycleService,
            OpenSearchIndexSchemaFactory schemaFactory
    ) throws IOException {
        validateInputFile(params.manifestPath(), "manifest-path");
        validateInputFile(params.ftmPath(), "ftm-path");

        OpenSanctionsManifestParser manifestParser = new OpenSanctionsManifestParser(objectMapper);
        OpenSanctionsManifest manifest = manifestParser.parse(params.manifestPath());
        String datasetVersionId = manifest.datasetVersionId();
        log.info("Parsed OpenSanctions manifest: datasetVersionId={}, sourceTimestamp={}, entityCount={}",
                datasetVersionId, manifest.sourceTimestamp(), manifest.entityCount());

        int shards = params.shards() > 0 ? params.shards() : defaultShards;
        int replicas = params.replicas() >= 0 ? params.replicas() : defaultReplicas;

        String previousActiveVersionId = datasetPersistencePort.findActiveDatasetVersionId().orElse(null);
        String expectedPhysicalIndex = schemaFactory.physicalIndexName(datasetVersionId);
        datasetPersistencePort.registerStagingVersion(
                datasetVersionId, expectedPhysicalIndex, manifest.sourceTimestamp());

        try {
            String physicalIndex = lifecycleService.createPhysicalIndex(datasetVersionId, shards);

            EntityNormalizer normalizer = new EntityNormalizer();
            FtMTwoPassIngestionPipeline pipeline = new FtMTwoPassIngestionPipeline(
                    objectMapper, normalizer, OpenSearchIndexLifecycleService.BULK_BATCH_SIZE,
                    newSearchFieldsBuilder());

            AtomicLong indexedDocs = new AtomicLong();
            AtomicLong persistedHashes = new AtomicLong();
            AtomicLong persistedOwnershipEdges = new AtomicLong();
            IngestionSummary summary = pipeline.execute(
                    params.ftmPath(),
                    batch -> {
                        try {
                            long count = lifecycleService.bulkIndexDocuments(physicalIndex, batch);
                            indexedDocs.addAndGet(count);
                            List<EntityHashEntry> hashEntries = toEntityHashEntries(batch);
                            persistedHashes.addAndGet(
                                    datasetPersistencePort.persistEntityHashes(datasetVersionId, hashEntries));
                        } catch (IOException e) {
                            throw new IllegalStateException("Bulk indexing failed for " + physicalIndex, e);
                        }
                    },
                    edgeBatch -> {
                        List<OwnershipEdgeRecord> mapped = toPersistenceOwnershipEdges(datasetVersionId, edgeBatch);
                        int inserted = datasetPersistencePort.persistOwnershipEdges(datasetVersionId, mapped);
                        persistedOwnershipEdges.addAndGet(inserted);
                    }
            );

            log.info("Bulk indexed {} documents into {} (persistedHashes={}, persistedOwnershipEdges={})",
                    indexedDocs.get(), physicalIndex, persistedHashes.get(), persistedOwnershipEdges.get());
            lifecycleService.finalizeIndexForServing(physicalIndex, replicas);

            CanaryVerificationReport canaryReport = lifecycleService.runCanarySmokeQueries(
                    physicalIndex, OpenSearchIndexLifecycleService.defaultCanarySuite());

            AliasSwapResult swapResult = lifecycleService.atomicSwapLiveAlias(physicalIndex);

            DeltaInvalidationSummary deltaSummary = datasetPersistencePort.activateAndInvalidateDelta(
                    previousActiveVersionId, datasetVersionId, summary.documentsEmitted());

            log.info("ETL job succeeded: alias={} now points to {} (datasetVersionId={}, docs={}, "
                            + "changedCanonicalIds={}, invalidatedWhitelists={})",
                    swapResult.aliasName(), swapResult.activeIndexName(),
                    datasetVersionId, summary.documentsEmitted(),
                    deltaSummary.changedCanonicalIdsCount(), deltaSummary.invalidatedWhitelistEntries());

            return new JobExecutionResult(
                    datasetVersionId,
                    physicalIndex,
                    false,
                    summary,
                    canaryReport,
                    swapResult,
                    deltaSummary
            );
        } catch (IOException | RuntimeException ex) {
            try {
                datasetPersistencePort.markFailed(datasetVersionId);
            } catch (RuntimeException markEx) {
                log.error("Failed to mark datasetVersionId={} as FAILED after ETL error", datasetVersionId, markEx);
            }
            throw ex;
        }
    }

    private static List<EntityHashEntry> toEntityHashEntries(List<IndexableEntity> batch) {
        Map<String, String> deduped = new LinkedHashMap<>(batch.size());
        for (IndexableEntity entity : batch) {
            SanctionedEntityDocument doc = entity.document();
            if (doc.canonicalId() != null && !doc.canonicalId().isBlank()
                    && doc.contentHash() != null && !doc.contentHash().isBlank()) {
                deduped.put(doc.canonicalId(), doc.contentHash());
            }
        }
        List<EntityHashEntry> entries = new ArrayList<>(deduped.size());
        for (Map.Entry<String, String> e : deduped.entrySet()) {
            entries.add(new EntityHashEntry(e.getKey(), e.getValue()));
        }
        return entries;
    }

    private static List<OwnershipEdgeRecord> toPersistenceOwnershipEdges(
            String datasetVersionId,
            List<SideTableRecords.OwnershipEdgeRecord> edgeBatch
    ) {
        if (edgeBatch == null || edgeBatch.isEmpty()) {
            return List.of();
        }
        List<OwnershipEdgeRecord> mapped = new ArrayList<>(edgeBatch.size());
        for (SideTableRecords.OwnershipEdgeRecord edge : edgeBatch) {
            if (edge.ownerEntityId() == null || edge.ownerEntityId().isBlank()
                    || edge.assetEntityId() == null || edge.assetEntityId().isBlank()) {
                continue;
            }
            BigDecimal pct = sanitizeOwnershipPercentage(edge.percentage(), edge.edgeId());
            String relationshipType = (edge.role() == null || edge.role().isBlank())
                    ? "OWNERSHIP"
                    : edge.role().trim();
            mapped.add(new OwnershipEdgeRecord(
                    UUID.randomUUID(),
                    datasetVersionId,
                    edge.ownerEntityId(),
                    edge.assetEntityId(),
                    pct,
                    relationshipType,
                    "opensanctions"
            ));
        }
        return mapped;
    }

    private static BigDecimal sanitizeOwnershipPercentage(BigDecimal raw, String edgeId) {
        if (raw == null) {
            return null;
        }
        if (raw.compareTo(BigDecimal.ZERO) < 0 || raw.compareTo(MAX_OWNERSHIP_PERCENTAGE) > 0) {
            log.debug("Ignoring out-of-range ownership percentage {} on edge {}", raw, edgeId);
            return null;
        }
        return raw;
    }

    private static void validateInputFile(Path path, String optionName) throws IOException {
        if (path == null) {
            throw new IllegalArgumentException("Missing required CLI option --" + optionName);
        }
        if (!Files.isRegularFile(path)) {
            throw new IOException("File does not exist for --" + optionName + ": " + path.toAbsolutePath());
        }
    }

    public record JobParameters(
            Path manifestPath,
            Path ftmPath,
            boolean dryRun,
            String openSearchUri,
            int shards,
            int replicas
    ) {}

    public record JobExecutionResult(
            String datasetVersionId,
            String physicalIndexName,
            boolean dryRun,
            IngestionSummary ingestionSummary,
            CanaryVerificationReport canaryReport,
            AliasSwapResult aliasSwapResult,
            DeltaInvalidationSummary deltaInvalidationSummary
    ) {}
}
