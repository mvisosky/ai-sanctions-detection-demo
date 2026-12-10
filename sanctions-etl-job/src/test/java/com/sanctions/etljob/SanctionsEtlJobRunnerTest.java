package com.sanctions.etljob;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.etl.opensearch.DeltaWhitelistInvalidator;
import com.sanctions.etl.opensearch.OpenSearchClientFactory;
import com.sanctions.etl.opensearch.OpenSearchIndexLifecycleService;
import com.sanctions.etl.opensearch.OpenSearchIndexSchemaFactory;
import com.sanctions.etljob.SanctionsEtlJobRunner.JobExecutionResult;
import com.sanctions.etljob.SanctionsEtlJobRunner.JobParameters;
import com.sanctions.persistence.version.EntityHashEntry;
import com.sanctions.persistence.version.OwnershipEdgeRecord;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

class SanctionsEtlJobRunnerTest {

    @Test
    void dryRunExecutesFullTwoPassPipelineWithoutOpenSearch(@TempDir Path tempDir) throws Exception {
        Path manifestFile = writeManifest(tempDir, "2026-12-10T12:00:00Z", "20261210120000-test");
        Path ftmFile = tempDir.resolve("entities.ftm.json");
        Files.writeString(ftmFile, """
                {"id":"ent-1","caption":"Acme Sanctions LLC","schema":"Company","datasets":["us_ofac_sdn"],"properties":{"name":["Acme Sanctions LLC"],"country":["ru"],"topics":["sanction"]}}
                {"id":"sanc-1","schema":"Sanction","datasets":["us_ofac_sdn"],"properties":{"entity":["ent-1"],"program":["SDGT"]}}
                """);

        SanctionsEtlJobRunner runner = new SanctionsEtlJobRunner(
                new ObjectMapper(), "http://localhost:9200", "", "", 1, 0);

        JobExecutionResult result = runner.run(new JobParameters(
                manifestFile, ftmFile, true, null, 1, 0));

        assertThat(result.dryRun()).isTrue();
        assertThat(result.datasetVersionId()).startsWith("os-2026-12-10T1200Z-");
        assertThat(result.physicalIndexName()).isNull();
        assertThat(result.deltaInvalidationSummary()).isNull();
        assertThat(result.ingestionSummary().documentsEmitted()).isEqualTo(1L);
        assertThat(result.ingestionSummary().sanctionEdgesIndexed()).isEqualTo(1L);
        assertThat(result.ingestionSummary().contentHashesByCanonicalId()).containsKey("ent-1");
    }

    @Test
    void fullRunRegistersStagingPersistsHashesOwnershipAndActivatesDelta(@TempDir Path tempDir) throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        Path manifestFile = writeManifest(tempDir, "2026-12-10T12:00:00Z", "20261210120000-v2");
        Path ftmFile = tempDir.resolve("entities.ftm.json");
        Files.writeString(ftmFile, """
                {"id":"ent-1","caption":"Acme Sanctions LLC","schema":"Company","datasets":["us_ofac_sdn"],"properties":{"name":["Acme Sanctions LLC"],"country":["ru"],"topics":["sanction"]}}
                {"id":"sanc-1","schema":"Sanction","datasets":["us_ofac_sdn"],"properties":{"entity":["ent-1"],"program":["SDGT"]}}
                {"id":"own-1","schema":"Ownership","datasets":["us_ofac_sdn"],"properties":{"owner":["ent-owner"],"asset":["ent-1"],"percentage":["60.0"]}}
                """);

        InMemoryDatasetPersistence fakePersistence = new InMemoryDatasetPersistence("os-2026-12-09T1200Z-prev01");
        SanctionsEtlJobRunner runner = new SanctionsEtlJobRunner(
                objectMapper, "http://localhost:9200", "", "", 1, 0, fakePersistence);

        OpenSearchClient dummyClient = OpenSearchClientFactory.create("http://localhost:9200", "", "", objectMapper);
        try (var ignored = dummyClient._transport()) {
            OpenSearchIndexSchemaFactory schemaFactory = new OpenSearchIndexSchemaFactory(objectMapper);
            StubLifecycleService stubLifecycle = new StubLifecycleService(dummyClient, schemaFactory, false);

            JobExecutionResult result = runner.runWithLifecycleService(
                    new JobParameters(manifestFile, ftmFile, false, null, 1, 0),
                    stubLifecycle,
                    schemaFactory
            );

            assertThat(result.dryRun()).isFalse();
            assertThat(result.physicalIndexName()).startsWith("sanctions_entities_os-2026-12-10t1200z-");
            assertThat(result.aliasSwapResult().aliasName()).isEqualTo(OpenSearchIndexLifecycleService.LIVE_ALIAS);
            assertThat(fakePersistence.stagedVersions).containsExactly(result.datasetVersionId());
            assertThat(fakePersistence.failedVersions).isEmpty();
            assertThat(fakePersistence.persistedHashes).containsKey("ent-1");
            assertThat(fakePersistence.persistedOwnershipEdges).hasSize(1);
            assertThat(fakePersistence.persistedOwnershipEdges.getFirst().ownerCanonicalId()).isEqualTo("ent-owner");
            assertThat(fakePersistence.persistedOwnershipEdges.getFirst().assetCanonicalId()).isEqualTo("ent-1");
            assertThat(result.deltaInvalidationSummary()).isNotNull();
            assertThat(result.deltaInvalidationSummary().previousActiveVersionId())
                    .isEqualTo("os-2026-12-09T1200Z-prev01");
            assertThat(result.deltaInvalidationSummary().activatedVersionId())
                    .isEqualTo(result.datasetVersionId());
        }
    }

    @Test
    void canaryFailureMarksDatasetVersionFailedAndAbortsActivation(@TempDir Path tempDir) throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        Path manifestFile = writeManifest(tempDir, "2026-12-10T12:00:00Z", "20261210120000-bad");
        Path ftmFile = tempDir.resolve("entities.ftm.json");
        Files.writeString(ftmFile, """
                {"id":"ent-1","caption":"Acme Sanctions LLC","schema":"Company","datasets":["us_ofac_sdn"],"properties":{"name":["Acme Sanctions LLC"],"country":["ru"],"topics":["sanction"]}}
                {"id":"sanc-1","schema":"Sanction","datasets":["us_ofac_sdn"],"properties":{"entity":["ent-1"],"program":["SDGT"]}}
                """);

        InMemoryDatasetPersistence fakePersistence = new InMemoryDatasetPersistence("os-2026-12-09T1200Z-prev01");
        SanctionsEtlJobRunner runner = new SanctionsEtlJobRunner(
                objectMapper, "http://localhost:9200", "", "", 1, 0, fakePersistence);

        OpenSearchClient dummyClient = OpenSearchClientFactory.create("http://localhost:9200", "", "", objectMapper);
        try (var ignored = dummyClient._transport()) {
            OpenSearchIndexSchemaFactory schemaFactory = new OpenSearchIndexSchemaFactory(objectMapper);
            StubLifecycleService failingCanaryLifecycle = new StubLifecycleService(dummyClient, schemaFactory, true);

            assertThatThrownBy(() -> runner.runWithLifecycleService(
                    new JobParameters(manifestFile, ftmFile, false, null, 1, 0),
                    failingCanaryLifecycle,
                    schemaFactory
            ))
                    .isInstanceOf(OpenSearchIndexLifecycleService.CanaryVerificationException.class)
                    .hasMessageContaining("Simulated canary failure");

            assertThat(fakePersistence.failedVersions).hasSize(1);
            assertThat(fakePersistence.activatedVersionId).isNull();
            assertThat(failingCanaryLifecycle.aliasSwapped).isFalse();
        }
    }

    @Test
    void cliFlagParsingDisablesPersistenceOnlyOnDryRunOrSkipDb() {
        assertThat(SanctionsEtlJobApplication.shouldDisablePersistence(
                new String[]{"--manifest-path=/tmp/index.json", "--ftm-path=/tmp/entities.ftm.json"}))
                .isFalse();
        assertThat(SanctionsEtlJobApplication.shouldDisablePersistence(
                new String[]{"--manifest-path=/tmp/index.json", "--ftm-path=/tmp/entities.ftm.json", "--dry-run"}))
                .isTrue();
        assertThat(SanctionsEtlJobApplication.shouldDisablePersistence(
                new String[]{"--manifest-path=/tmp/index.json", "--ftm-path=/tmp/entities.ftm.json", "--skip-db"}))
                .isTrue();
        assertThat(SanctionsEtlJobApplication.shouldDisablePersistence(
                new String[]{"--dry-run=false", "--skip-db=false"}))
                .isFalse();
    }

    @Test
    void skipDbBootsSpringContextWithoutPostgresOrJdbcClient() {
        String[] args = SanctionsEtlJobApplication.effectiveArgs(new String[]{"--skip-db"});
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(SanctionsEtlJobApplication.class)
                .web(WebApplicationType.NONE)
                .run(args)) {
            assertThat(ctx.getBeansOfType(DatasetPersistencePort.class)).isEmpty();
            assertThat(ctx.getBean(SanctionsEtlJobRunner.class)).isNotNull();
        }
    }

    private static Path writeManifest(Path dir, String lastExport, String version) throws IOException {
        Path manifestFile = dir.resolve("index-" + version + ".json");
        Files.writeString(manifestFile, """
                {
                  "name": "sanctions",
                  "version": "%s",
                  "last_export": "%s",
                  "entity_count": 1
                }
                """.formatted(version, lastExport));
        return manifestFile;
    }

    private static final class StubLifecycleService extends OpenSearchIndexLifecycleService {

        private final OpenSearchIndexSchemaFactory schemaFactory;
        private final boolean failCanaries;
        boolean aliasSwapped = false;

        StubLifecycleService(
                OpenSearchClient client,
                OpenSearchIndexSchemaFactory schemaFactory,
                boolean failCanaries
        ) {
            super(client, schemaFactory, new DeltaWhitelistInvalidator());
            this.schemaFactory = schemaFactory;
            this.failCanaries = failCanaries;
        }

        @Override
        public String createPhysicalIndex(String datasetVersionId, int numberOfShards) {
            return schemaFactory.physicalIndexName(datasetVersionId);
        }

        @Override
        public long bulkIndexDocuments(String physicalIndexName, List<SanctionedEntityDocument> documents) {
            return documents.size();
        }

        @Override
        public void finalizeIndexForServing(String physicalIndexName, int servingReplicas) {
            // no-op in unit test
        }

        @Override
        public CanaryVerificationReport runCanarySmokeQueries(String physicalIndexName, List<CanaryQuery> canaries) {
            if (failCanaries) {
                throw new CanaryVerificationException("Simulated canary failure");
            }
            return new CanaryVerificationReport(physicalIndexName, true, List.of(), Instant.now());
        }

        @Override
        public AliasSwapResult atomicSwapLiveAlias(String newPhysicalIndexName) {
            this.aliasSwapped = true;
            return new AliasSwapResult(LIVE_ALIAS, newPhysicalIndexName, List.of(), Instant.now());
        }
    }

    private static final class InMemoryDatasetPersistence implements DatasetPersistencePort {

        private final String initialActiveVersion;
        final List<String> stagedVersions = new ArrayList<>();
        final List<String> failedVersions = new ArrayList<>();
        final Map<String, String> persistedHashes = new LinkedHashMap<>();
        final List<OwnershipEdgeRecord> persistedOwnershipEdges = new ArrayList<>();
        String activatedVersionId;

        InMemoryDatasetPersistence(String initialActiveVersion) {
            this.initialActiveVersion = initialActiveVersion;
        }

        @Override
        public Optional<String> findActiveDatasetVersionId() {
            return Optional.ofNullable(activatedVersionId != null ? activatedVersionId : initialActiveVersion);
        }

        @Override
        public void registerStagingVersion(String datasetVersionId, String physicalIndexName, String sourceTimestamp) {
            stagedVersions.add(datasetVersionId);
        }

        @Override
        public int persistEntityHashes(String datasetVersionId, List<EntityHashEntry> entries) {
            for (EntityHashEntry entry : entries) {
                persistedHashes.put(entry.canonicalId(), entry.contentHash());
            }
            return entries.size();
        }

        @Override
        public int persistOwnershipEdges(String datasetVersionId, List<OwnershipEdgeRecord> edges) {
            persistedOwnershipEdges.addAll(edges);
            return edges.size();
        }

        @Override
        public DeltaInvalidationSummary activateAndInvalidateDelta(
                String previousActiveVersionId,
                String newDatasetVersionId,
                long docCount
        ) {
            this.activatedVersionId = newDatasetVersionId;
            return new DeltaInvalidationSummary(previousActiveVersionId, newDatasetVersionId, 1, 1);
        }

        @Override
        public void markFailed(String datasetVersionId) {
            failedVersions.add(datasetVersionId);
        }
    }
}
