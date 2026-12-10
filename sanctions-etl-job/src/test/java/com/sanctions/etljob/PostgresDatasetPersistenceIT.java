package com.sanctions.etljob;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.billing.PricingTier;
import com.sanctions.domain.compliance.DatasetVersionRecord;
import com.sanctions.domain.identity.MerchantTenant;
import com.sanctions.domain.identity.OnboardingSource;
import com.sanctions.domain.identity.TenantStatus;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.etl.opensearch.DeltaWhitelistInvalidator;
import com.sanctions.etl.opensearch.OpenSearchClientFactory;
import com.sanctions.etl.opensearch.OpenSearchIndexLifecycleService;
import com.sanctions.etl.opensearch.OpenSearchIndexSchemaFactory;
import com.sanctions.etljob.SanctionsEtlJobRunner.JobExecutionResult;
import com.sanctions.etljob.SanctionsEtlJobRunner.JobParameters;
import com.sanctions.persistence.security.RlsSessionBinder;
import com.sanctions.persistence.tenant.MerchantTenantRepository;
import com.sanctions.persistence.version.DatasetVersionRepository;
import com.sanctions.persistence.version.EntityHashDiffRepository;
import com.sanctions.persistence.version.WhitelistRepository;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Verifies end-to-end PostgreSQL 17 persistence for {@link SanctionsEtlJobRunner}:
 * dataset version lifecycle (STAGING -> ACTIVE -> RETIRED), entity content hashes,
 * ownership edges, and RLS-bound delta invalidation of {@code merchant_customer_whitelist}.
 */
@Testcontainers
class PostgresDatasetPersistenceIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("sanctions_etl_test")
            .withUsername("sanctions_admin")
            .withPassword("sanctions_test_password");

    private static HikariDataSource dataSource;
    private static ObjectMapper objectMapper;
    private static DatasetVersionRepository datasetVersionRepository;
    private static EntityHashDiffRepository entityHashDiffRepository;
    private static WhitelistRepository whitelistRepository;
    private static MerchantTenantRepository merchantTenantRepository;
    private static RlsSessionBinder rlsSessionBinder;
    private static TransactionTemplate transactionTemplate;
    private static PostgresDatasetPersistenceAdapter persistenceAdapter;

    @BeforeAll
    static void initDatabase() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(POSTGRES.getJdbcUrl());
        config.setUsername(POSTGRES.getUsername());
        config.setPassword(POSTGRES.getPassword());
        dataSource = new HikariDataSource(config);

        objectMapper = new ObjectMapper();
        JdbcClient jdbcClient = JdbcClient.create(dataSource);
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(dataSource);
        transactionTemplate = new TransactionTemplate(txManager);

        datasetVersionRepository = new DatasetVersionRepository(jdbcClient);
        entityHashDiffRepository = new EntityHashDiffRepository(jdbcClient, jdbcTemplate);
        whitelistRepository = new WhitelistRepository(jdbcClient, objectMapper);
        merchantTenantRepository = new MerchantTenantRepository(jdbcClient, objectMapper);
        rlsSessionBinder = new RlsSessionBinder(jdbcClient);
        persistenceAdapter = new PostgresDatasetPersistenceAdapter(
                datasetVersionRepository,
                entityHashDiffRepository,
                whitelistRepository,
                rlsSessionBinder,
                transactionTemplate
        );
    }

    @AfterAll
    static void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void springBootContextWiresPostgresDatasetPersistenceAdapterByDefault() {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(SanctionsEtlJobApplication.class)
                .web(WebApplicationType.NONE)
                .run(
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword(),
                        "--spring.flyway.enabled=true"
                )) {
            DatasetPersistencePort port = ctx.getBean(DatasetPersistencePort.class);
            assertThat(port).isInstanceOf(PostgresDatasetPersistenceAdapter.class);
        }
    }

    @Test
    void sequentialRunsActivateVersionsPersistOwnershipAndInvalidateChangedWhitelists(@TempDir Path tempDir)
            throws Exception {
        // 1. Seed a merchant tenant
        UUID merchantId = UUID.randomUUID();
        merchantTenantRepository.create(new MerchantTenant(
                merchantId,
                "Delta Test Merchant",
                "delta-merchant",
                OnboardingSource.SELF_SIGNUP,
                TenantStatus.ACTIVE,
                PricingTier.SHOPIFY_GROWTH,
                50,
                null,
                false,
                Instant.now()
        ));

        // 2. Run ETL v1 with two sanctioned entities + one ownership edge
        Path manifestV1 = tempDir.resolve("index-v1.json");
        Files.writeString(manifestV1, """
                {"name":"sanctions","version":"20261209120000-v1","last_export":"2026-12-09T12:00:00Z","entity_count":2}
                """);
        Path ftmV1 = tempDir.resolve("entities-v1.ftm.json");
        Files.writeString(ftmV1, """
                {"id":"ent-unchanged","caption":"Static Shipping Ltd","schema":"Company","datasets":["us_ofac_sdn"],"properties":{"name":["Static Shipping Ltd"],"country":["ir"],"topics":["sanction"]}}
                {"id":"sanc-u","schema":"Sanction","datasets":["us_ofac_sdn"],"properties":{"entity":["ent-unchanged"],"program":["SDGT"]}}
                {"id":"ent-modified","caption":"Alpha Exports LLC","schema":"Company","datasets":["us_ofac_sdn"],"properties":{"name":["Alpha Exports LLC"],"country":["ru"],"topics":["sanction"]}}
                {"id":"sanc-m","schema":"Sanction","datasets":["us_ofac_sdn"],"properties":{"entity":["ent-modified"],"program":["RUSSIA-EO14024"]}}
                {"id":"own-1","schema":"Ownership","datasets":["us_ofac_sdn"],"properties":{"owner":["ent-owner-1"],"asset":["ent-modified"],"percentage":["55.5"]}}
                """);

        SanctionsEtlJobRunner runner = new SanctionsEtlJobRunner(
                objectMapper, "http://localhost:9200", "", "", 1, 0, persistenceAdapter);

        OpenSearchClient dummyClient = OpenSearchClientFactory.create("http://localhost:9200", "", "", objectMapper);
        try (var ignored = dummyClient._transport()) {
            OpenSearchIndexSchemaFactory schemaFactory = new OpenSearchIndexSchemaFactory(objectMapper);
            NoOpOpenSearchLifecycle lifecycle = new NoOpOpenSearchLifecycle(dummyClient, schemaFactory);

            JobExecutionResult v1Result = runner.runWithLifecycleService(
                    new JobParameters(manifestV1, ftmV1, false, null, 1, 0),
                    lifecycle,
                    schemaFactory
            );

            assertThat(datasetVersionRepository.findActive())
                    .map(DatasetVersionRecord::datasetVersionId)
                    .contains(v1Result.datasetVersionId());
            assertThat(entityHashDiffRepository.findAllOwnershipEdges(v1Result.datasetVersionId())).hasSize(1);

            // 3. Create merchant whitelist entries for both entities under v1
            String fpUnchanged = "a".repeat(64);
            String fpModified = "b".repeat(64);
            transactionTemplate.executeWithoutResult(status -> {
                rlsSessionBinder.bindTenant(merchantId);
                whitelistRepository.createEntry(
                        merchantId, fpUnchanged, "ent-unchanged", v1Result.datasetVersionId(), UUID.randomUUID());
                whitelistRepository.createEntry(
                        merchantId, fpModified, "ent-modified", v1Result.datasetVersionId(), UUID.randomUUID());
            });

            // 4. Run ETL v2 where ent-modified gains a new alias (changing its content_hash) while ent-unchanged stays identical
            Path manifestV2 = tempDir.resolve("index-v2.json");
            Files.writeString(manifestV2, """
                    {"name":"sanctions","version":"20261210120000-v2","last_export":"2026-12-10T12:00:00Z","entity_count":2}
                    """);
            Path ftmV2 = tempDir.resolve("entities-v2.ftm.json");
            Files.writeString(ftmV2, """
                    {"id":"ent-unchanged","caption":"Static Shipping Ltd","schema":"Company","datasets":["us_ofac_sdn"],"properties":{"name":["Static Shipping Ltd"],"country":["ir"],"topics":["sanction"]}}
                    {"id":"sanc-u","schema":"Sanction","datasets":["us_ofac_sdn"],"properties":{"entity":["ent-unchanged"],"program":["SDGT"]}}
                    {"id":"ent-modified","caption":"Alpha Exports LLC","schema":"Company","datasets":["us_ofac_sdn"],"properties":{"name":["Alpha Exports LLC"],"alias":["Alpha Defense Exports"],"country":["ru"],"topics":["sanction"]}}
                    {"id":"sanc-m","schema":"Sanction","datasets":["us_ofac_sdn"],"properties":{"entity":["ent-modified"],"program":["RUSSIA-EO14024"]}}
                    """);

            JobExecutionResult v2Result = runner.runWithLifecycleService(
                    new JobParameters(manifestV2, ftmV2, false, null, 1, 0),
                    lifecycle,
                    schemaFactory
            );

            // Verify v2 is ACTIVE and v1 is RETIRED
            assertThat(datasetVersionRepository.findActive())
                    .map(DatasetVersionRecord::datasetVersionId)
                    .contains(v2Result.datasetVersionId());
            assertThat(datasetVersionRepository.findById(v1Result.datasetVersionId()))
                    .map(DatasetVersionRecord::status)
                    .contains("RETIRED");

            // Verify delta invalidation invalidated ONLY ent-modified's whitelist entry
            assertThat(v2Result.deltaInvalidationSummary()).isNotNull();
            assertThat(v2Result.deltaInvalidationSummary().changedCanonicalIdsCount()).isEqualTo(1);
            assertThat(v2Result.deltaInvalidationSummary().invalidatedWhitelistEntries()).isEqualTo(1);

            transactionTemplate.executeWithoutResult(status -> {
                rlsSessionBinder.bindTenant(merchantId);
                assertThat(whitelistRepository.findValidEntry(merchantId, fpUnchanged, "ent-unchanged")).isPresent();
                assertThat(whitelistRepository.findValidEntry(merchantId, fpModified, "ent-modified")).isEmpty();
            });
        }
    }

    private static final class NoOpOpenSearchLifecycle extends OpenSearchIndexLifecycleService {

        private final OpenSearchIndexSchemaFactory schemaFactory;

        NoOpOpenSearchLifecycle(OpenSearchClient client, OpenSearchIndexSchemaFactory schemaFactory) {
            super(client, schemaFactory, new DeltaWhitelistInvalidator());
            this.schemaFactory = schemaFactory;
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
            // no-op
        }

        @Override
        public CanaryVerificationReport runCanarySmokeQueries(String physicalIndexName, List<CanaryQuery> canaries) {
            return new CanaryVerificationReport(physicalIndexName, true, List.of(), Instant.now());
        }

        @Override
        public AliasSwapResult atomicSwapLiveAlias(String newPhysicalIndexName) {
            return new AliasSwapResult(LIVE_ALIAS, newPhysicalIndexName, List.of(), Instant.now());
        }
    }
}
