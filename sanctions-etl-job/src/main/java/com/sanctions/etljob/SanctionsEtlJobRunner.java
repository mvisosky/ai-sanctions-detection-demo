package com.sanctions.etljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.etl.FtMTwoPassIngestionPipeline;
import com.sanctions.etl.FtMTwoPassIngestionPipeline.IngestionSummary;
import com.sanctions.etl.opensearch.DeltaWhitelistInvalidator;
import com.sanctions.etl.opensearch.OpenSearchClientFactory;
import com.sanctions.etl.opensearch.OpenSearchIndexLifecycleService;
import com.sanctions.etl.opensearch.OpenSearchIndexLifecycleService.AliasSwapResult;
import com.sanctions.etl.opensearch.OpenSearchIndexLifecycleService.CanaryVerificationReport;
import com.sanctions.etl.opensearch.OpenSearchIndexSchemaFactory;
import com.sanctions.etl.source.OpenSanctionsManifestParser;
import com.sanctions.etl.source.OpenSanctionsManifestParser.OpenSanctionsManifest;
import com.sanctions.etl.transform.EntityNormalizer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Executes the end-to-end OpenSanctions two-pass RocksDB ETL and blue/green OpenSearch swap.
 */
@Component
public class SanctionsEtlJobRunner {

    private static final Logger log = LoggerFactory.getLogger(SanctionsEtlJobRunner.class);

    private final ObjectMapper objectMapper;
    private final String defaultOpenSearchUri;
    private final String openSearchUsername;
    private final String openSearchPassword;
    private final int defaultShards;
    private final int defaultReplicas;

    public SanctionsEtlJobRunner(
            ObjectMapper objectMapper,
            @Value("${sanctions.opensearch.uri:http://localhost:9200}") String defaultOpenSearchUri,
            @Value("${sanctions.opensearch.username:}") String openSearchUsername,
            @Value("${sanctions.opensearch.password:}") String openSearchPassword,
            @Value("${sanctions.etl.shards:1}") int defaultShards,
            @Value("${sanctions.etl.replicas:0}") int defaultReplicas
    ) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.defaultOpenSearchUri = defaultOpenSearchUri;
        this.openSearchUsername = openSearchUsername;
        this.openSearchPassword = openSearchPassword;
        this.defaultShards = defaultShards;
        this.defaultReplicas = defaultReplicas;
    }

    public JobExecutionResult run(JobParameters params) throws IOException {
        Objects.requireNonNull(params, "params must not be null");
        validateInputFile(params.manifestPath(), "manifest-path");
        validateInputFile(params.ftmPath(), "ftm-path");

        OpenSanctionsManifestParser manifestParser = new OpenSanctionsManifestParser(objectMapper);
        OpenSanctionsManifest manifest = manifestParser.parse(params.manifestPath());
        log.info("Parsed OpenSanctions manifest: datasetVersionId={}, sourceTimestamp={}, entityCount={}",
                manifest.datasetVersionId(), manifest.sourceTimestamp(), manifest.entityCount());

        EntityNormalizer normalizer = new EntityNormalizer();
        FtMTwoPassIngestionPipeline pipeline = new FtMTwoPassIngestionPipeline(
                objectMapper, normalizer, OpenSearchIndexLifecycleService.BULK_BATCH_SIZE);

        if (params.dryRun()) {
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
                    null
            );
        }

        String opensearchUri = (params.openSearchUri() == null || params.openSearchUri().isBlank())
                ? defaultOpenSearchUri
                : params.openSearchUri();
        int shards = params.shards() > 0 ? params.shards() : defaultShards;
        int replicas = params.replicas() >= 0 ? params.replicas() : defaultReplicas;

        OpenSearchClient client = OpenSearchClientFactory.create(
                opensearchUri, openSearchUsername, openSearchPassword, objectMapper);
        try (var ignoredTransport = client._transport()) {
            OpenSearchIndexSchemaFactory schemaFactory = new OpenSearchIndexSchemaFactory(objectMapper);
            DeltaWhitelistInvalidator invalidator = new DeltaWhitelistInvalidator();
            OpenSearchIndexLifecycleService lifecycleService = new OpenSearchIndexLifecycleService(
                    client, schemaFactory, invalidator);

            String physicalIndex = lifecycleService.createPhysicalIndex(manifest.datasetVersionId(), shards);

            AtomicLong indexedDocs = new AtomicLong();
            IngestionSummary summary = pipeline.execute(
                    params.ftmPath(),
                    batch -> {
                        try {
                            long count = lifecycleService.bulkIndexDocuments(physicalIndex, batch);
                            indexedDocs.addAndGet(count);
                        } catch (IOException e) {
                            throw new IllegalStateException("Bulk indexing failed for " + physicalIndex, e);
                        }
                    },
                    edgeBatch -> log.debug("Captured {} ownership edges during Pass 2", edgeBatch.size())
            );

            log.info("Bulk indexed {} documents into {}", indexedDocs.get(), physicalIndex);
            lifecycleService.finalizeIndexForServing(physicalIndex, replicas);

            CanaryVerificationReport canaryReport = lifecycleService.runCanarySmokeQueries(
                    physicalIndex, OpenSearchIndexLifecycleService.defaultCanarySuite());

            AliasSwapResult swapResult = lifecycleService.atomicSwapLiveAlias(physicalIndex);
            log.info("ETL job succeeded: alias={} now points to {} (datasetVersionId={}, docs={})",
                    swapResult.aliasName(), swapResult.activeIndexName(),
                    manifest.datasetVersionId(), summary.documentsEmitted());

            return new JobExecutionResult(
                    manifest.datasetVersionId(),
                    physicalIndex,
                    false,
                    summary,
                    canaryReport,
                    swapResult
            );
        }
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
            AliasSwapResult aliasSwapResult
    ) {}
}
