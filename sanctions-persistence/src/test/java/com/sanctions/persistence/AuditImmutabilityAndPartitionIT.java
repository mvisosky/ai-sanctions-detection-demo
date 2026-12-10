package com.sanctions.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.billing.PricingTier;
import com.sanctions.domain.compliance.ActorType;
import com.sanctions.domain.compliance.CaseDispositionRecord;
import com.sanctions.domain.compliance.DatasetVersionRecord;
import com.sanctions.domain.compliance.DispositionDecision;
import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.compliance.WhitelistEntry;
import com.sanctions.domain.identity.MerchantTenant;
import com.sanctions.domain.identity.OnboardingSource;
import com.sanctions.domain.identity.PlatformRole;
import com.sanctions.domain.identity.TenantStatus;
import com.sanctions.domain.screening.ScreeningStatus;
import com.sanctions.domain.screening.TransshipmentRiskLevel;
import com.sanctions.domain.triage.PolicyDecision;
import com.sanctions.domain.triage.PolicyRuleId;
import com.sanctions.domain.triage.TriageRunRecord;
import com.sanctions.domain.triage.TriageState;
import com.sanctions.persistence.audit.CaseDispositionRepository;
import com.sanctions.persistence.audit.PlatformAdminAuditEvent;
import com.sanctions.persistence.audit.PlatformAdminAuditRepository;
import com.sanctions.persistence.audit.ScreeningEventAuditRepository;
import com.sanctions.persistence.audit.ScreeningEventRecord;
import com.sanctions.persistence.audit.TriageAgentRunRepository;
import com.sanctions.persistence.outbox.OutboxStatus;
import com.sanctions.persistence.outbox.WebhookOutboxRecord;
import com.sanctions.persistence.outbox.WebhookOutboxRepository;
import com.sanctions.persistence.security.RlsSessionBinder;
import com.sanctions.persistence.tenant.MerchantTenantRepository;
import com.sanctions.persistence.version.DatasetVersionRepository;
import com.sanctions.persistence.version.EntityHashDiffRepository;
import com.sanctions.persistence.version.EntityHashEntry;
import com.sanctions.persistence.version.WhitelistRepository;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class AuditImmutabilityAndPartitionIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("sanctions_test")
            .withUsername("sanctions_admin")
            .withPassword("sanctions_test_password");

    private static HikariDataSource dataSource;
    private static JdbcClient jdbcClient;
    private static JdbcTemplate jdbcTemplate;
    private static ObjectMapper objectMapper;

    private static MerchantTenantRepository merchantRepo;
    private static ScreeningEventAuditRepository screeningRepo;
    private static TriageAgentRunRepository triageRepo;
    private static CaseDispositionRepository dispositionRepo;
    private static PlatformAdminAuditRepository adminAuditRepo;
    private static WebhookOutboxRepository outboxRepo;
    private static DatasetVersionRepository datasetVersionRepo;
    private static EntityHashDiffRepository hashDiffRepo;
    private static WhitelistRepository whitelistRepo;

    private static MigrateResult migrateResult;

    @BeforeAll
    static void setupDatabase() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(POSTGRES.getJdbcUrl());
        config.setUsername(POSTGRES.getUsername());
        config.setPassword(POSTGRES.getPassword());
        config.setMaximumPoolSize(6);
        dataSource = new HikariDataSource(config);

        migrateResult = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcClient = JdbcClient.create(jdbcTemplate);
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

        merchantRepo = new MerchantTenantRepository(jdbcClient, objectMapper);
        screeningRepo = new ScreeningEventAuditRepository(jdbcClient);
        triageRepo = new TriageAgentRunRepository(jdbcClient, objectMapper);
        dispositionRepo = new CaseDispositionRepository(jdbcClient);
        adminAuditRepo = new PlatformAdminAuditRepository(jdbcClient, objectMapper);
        outboxRepo = new WebhookOutboxRepository(jdbcClient);
        datasetVersionRepo = new DatasetVersionRepository(jdbcClient);
        hashDiffRepo = new EntityHashDiffRepository(jdbcClient, jdbcTemplate);
        whitelistRepo = new WhitelistRepository(jdbcClient, objectMapper);
    }

    @AfterAll
    static void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void flywayAppliesAllElevenMigrationsAndCreatesFuturePartitionsIdempotently() {
        assertThat(migrateResult.migrationsExecuted).isEqualTo(11);

        int createdFuture = screeningRepo.ensurePartitions(12);
        assertThat(createdFuture).isGreaterThanOrEqualTo(18); // months 7..12 across 3 partitioned tables

        int createdOnSecondCall = screeningRepo.ensurePartitions(12);
        assertThat(createdOnSecondCall).isZero();
    }

    @Test
    void auditTablesRouteToMonthlyPartitionsAndRejectUpdateAndDeleteWith42501() {
        MerchantTenant merchant = createTestMerchant("immutability-shop");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID eventId = UUID.randomUUID();

        screeningRepo.append(new ScreeningEventRecord(
                eventId,
                now,
                merchant.merchantId(),
                ConnectorType.SHOPIFY,
                "gid://shopify/Order/1001",
                "gid://shopify/FulfillmentOrder/2001",
                "os-2026-12-10-abc123",
                "{\"ciphertextBase64\":\"encrypted\"}",
                0.93,
                "NK-1001",
                "NK-1001",
                ScreeningStatus.HELD_FOR_REVIEW,
                false,
                null,
                TransshipmentRiskLevel.LOW,
                "{\"jaroWinkler\":0.94}",
                12L,
                4L
        ));

        String expectedMonthSuffix = DateTimeFormatter.ofPattern("yyyy_MM")
                .withZone(ZoneOffset.UTC)
                .format(now);
        String actualPartition = jdbcClient.sql("""
                SELECT tableoid::regclass::text
                FROM screening_events
                WHERE screening_event_id = :eventId
                """)
                .param("eventId", eventId)
                .query(String.class)
                .single();
        assertThat(actualPartition).isEqualTo("screening_events_" + expectedMonthSuffix);

        UUID triageRunId = UUID.randomUUID();
        triageRepo.append(new TriageRunRecord(
                triageRunId,
                eventId,
                now,
                merchant.merchantId(),
                "google-gemini",
                "gemini-4-hydrogen",
                "a".repeat(64),
                List.of(),
                null,
                true,
                List.of(),
                MerchantPolicyConfig.safeDefaults(merchant.merchantId()),
                new PolicyDecision(TriageState.HUMAN_REVIEW_FAST_TRACK, List.of(PolicyRuleId.RULE_09), "Suggest-only default"),
                TriageState.HUMAN_REVIEW_FAST_TRACK,
                List.of(PolicyRuleId.RULE_09),
                now
        ));

        UUID dispositionId = UUID.randomUUID();
        dispositionRepo.append(new CaseDispositionRecord(
                dispositionId,
                eventId,
                now,
                triageRunId,
                merchant.merchantId(),
                ActorType.HUMAN,
                "analyst@example.com",
                DispositionDecision.RELEASE_FALSE_POSITIVE,
                "Confirmed DOB mismatch via passport copy (1985 vs 1954).",
                false,
                "gid://shopify/FulfillmentHold/3001",
                now
        ));

        UUID adminAuditId = adminAuditRepo.append(new PlatformAdminAuditEvent(
                null,
                UUID.randomUUID(),
                "admin@platform.local",
                Set.of(PlatformRole.PLATFORM_ADMIN),
                "TENANT_CREATED",
                merchant.merchantId(),
                "MERCHANT",
                merchant.merchantId().toString(),
                "{\"source\":\"test\"}",
                now
        ));

        // Verify read-back round-trip across partitioned audit repositories
        assertThat(screeningRepo.findById(merchant.merchantId(), eventId)).isPresent();
        assertThat(triageRepo.findById(merchant.merchantId(), triageRunId)).get()
                .satisfies(run -> {
                    assertThat(run.targetState()).isEqualTo(TriageState.HUMAN_REVIEW_FAST_TRACK);
                    assertThat(run.triggeredRuleIds()).containsExactly(PolicyRuleId.RULE_09);
                });
        assertThat(dispositionRepo.findByScreeningEventId(merchant.merchantId(), eventId)).hasSize(1);

        // Verify UPDATE and DELETE fail with SQLSTATE 42501 across all 4 append-only tables
        assertRejectsWithSqlState42501(() ->
                jdbcTemplate.update("UPDATE screening_events SET match_score = 0.01 WHERE screening_event_id = ?", eventId));
        assertRejectsWithSqlState42501(() ->
                jdbcTemplate.update("DELETE FROM screening_events WHERE screening_event_id = ?", eventId));

        assertRejectsWithSqlState42501(() ->
                jdbcTemplate.update("UPDATE triage_agent_runs SET target_state = 'AUTO_CLEARED' WHERE triage_run_id = ?", triageRunId));
        assertRejectsWithSqlState42501(() ->
                jdbcTemplate.update("DELETE FROM triage_agent_runs WHERE triage_run_id = ?", triageRunId));

        assertRejectsWithSqlState42501(() ->
                jdbcTemplate.update("UPDATE case_dispositions SET decision = 'AUTO_CLEAR' WHERE disposition_id = ?", dispositionId));
        assertRejectsWithSqlState42501(() ->
                jdbcTemplate.update("DELETE FROM case_dispositions WHERE disposition_id = ?", dispositionId));

        assertRejectsWithSqlState42501(() ->
                jdbcTemplate.update("UPDATE platform_admin_audit_events SET action = 'TAMPERED' WHERE audit_event_id = ?", adminAuditId));
        assertRejectsWithSqlState42501(() ->
                jdbcTemplate.update("DELETE FROM platform_admin_audit_events WHERE audit_event_id = ?", adminAuditId));
    }

    @Test
    void outboxEnforcesIdempotencySkipLockedConcurrencyAndDeadLetter() throws Exception {
        MerchantTenant merchant = createTestMerchant("outbox-shop");

        Optional<UUID> first = outboxRepo.enqueueIdempotent(
                merchant.merchantId(),
                ConnectorType.SHOPIFY,
                "wh-evt-001",
                "orders/create",
                "{\"ciphertext\":\"p1\"}",
                2
        );
        Optional<UUID> duplicate = outboxRepo.enqueueIdempotent(
                merchant.merchantId(),
                ConnectorType.SHOPIFY,
                "wh-evt-001",
                "orders/create",
                "{\"ciphertext\":\"p1-dup\"}",
                2
        );
        Optional<UUID> second = outboxRepo.enqueueIdempotent(
                merchant.merchantId(),
                ConnectorType.SHOPIFY,
                "wh-evt-002",
                "orders/create",
                "{\"ciphertext\":\"p2\"}",
                2
        );

        assertThat(first).isPresent();
        assertThat(duplicate).isEmpty();
        assertThat(second).isPresent();

        // Hold an uncommitted FOR UPDATE row lock on wh-evt-001 to prove SKIP LOCKED skips it cleanly
        try (Connection lockingConn = dataSource.getConnection()) {
            lockingConn.setAutoCommit(false);
            try (PreparedStatement ps = lockingConn.prepareStatement(
                    "SELECT outbox_id FROM webhook_outbox WHERE outbox_id = ? FOR UPDATE")) {
                ps.setObject(1, first.get());
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                }
            }

            List<WebhookOutboxRecord> claimedByWorkerB = outboxRepo.claimBatchForProcessing("worker-b", 10);
            assertThat(claimedByWorkerB)
                    .extracting(WebhookOutboxRecord::outboxId)
                    .containsExactly(second.get());

            lockingConn.rollback();
        }

        // Now worker A claims wh-evt-001 and exercises retry -> DEAD_LETTER lifecycle
        List<WebhookOutboxRecord> claimedByWorkerA = outboxRepo.claimBatchForProcessing("worker-a", 10);
        assertThat(claimedByWorkerA)
                .extracting(WebhookOutboxRecord::outboxId)
                .containsExactly(first.get());

        OutboxStatus afterRetry1 = outboxRepo.markRetryOrDeadLetter(first.get(), "transient timeout", Duration.ZERO);
        assertThat(afterRetry1).isEqualTo(OutboxStatus.PENDING);

        List<WebhookOutboxRecord> reClaimed = outboxRepo.claimBatchForProcessing("worker-a", 10);
        assertThat(reClaimed).extracting(WebhookOutboxRecord::outboxId).containsExactly(first.get());

        OutboxStatus afterRetry2 = outboxRepo.markRetryOrDeadLetter(first.get(), "still failing", Duration.ZERO);
        assertThat(afterRetry2).isEqualTo(OutboxStatus.DEAD_LETTER);

        outboxRepo.markCompleted(second.get());
        assertThat(outboxRepo.findById(second.get())).get()
                .extracting(WebhookOutboxRecord::status)
                .isEqualTo(OutboxStatus.COMPLETED);
    }

    @Test
    void datasetDeltaDiffInvalidatesOnlyAffectedWhitelistEntries() {
        MerchantTenant merchant = createTestMerchant("whitelist-shop");

        datasetVersionRepo.insertStaging(new DatasetVersionRecord(
                "os-v1", "sanctions_entities_os_v1", "2026-12-01T00:00:00Z", 2, "STAGING", Instant.now(), null));
        datasetVersionRepo.activateVersion("os-v1", 2);

        hashDiffRepo.upsertBatch("os-v1", List.of(
                new EntityHashEntry("CANON-A", "1".repeat(64)),
                new EntityHashEntry("CANON-B", "2".repeat(64))
        ));

        String fpA = "a".repeat(64);
        String fpB = "b".repeat(64);
        whitelistRepo.createEntry(merchant.merchantId(), fpA, "CANON-A", "os-v1", UUID.randomUUID());
        whitelistRepo.createEntry(merchant.merchantId(), fpB, "CANON-B", "os-v1", UUID.randomUUID());

        datasetVersionRepo.insertStaging(new DatasetVersionRecord(
                "os-v2", "sanctions_entities_os_v2", "2026-12-10T00:00:00Z", 2, "STAGING", Instant.now(), null));
        hashDiffRepo.upsertBatch("os-v2", List.of(
                new EntityHashEntry("CANON-A", "9".repeat(64)), // changed!
                new EntityHashEntry("CANON-B", "2".repeat(64))  // unchanged
        ));
        datasetVersionRepo.activateVersion("os-v2", 2);

        Set<String> changed = hashDiffRepo.findChangedCanonicalIds("os-v1", "os-v2");
        assertThat(changed).containsExactly("CANON-A");

        int invalidated = whitelistRepo.invalidateByCanonicalIds(changed, "DATASET_DELTA_os-v2");
        assertThat(invalidated).isEqualTo(1);

        assertThat(whitelistRepo.findValidEntry(merchant.merchantId(), fpA, "CANON-A")).isEmpty();
        Optional<WhitelistEntry> stillValid = whitelistRepo.findValidEntry(merchant.merchantId(), fpB, "CANON-B");
        assertThat(stillValid).isPresent();
        assertThat(stillValid.get().isValid()).isTrue();
    }

    @Test
    void rlsIsolatesTenantsUnderAppRuntimeRole() throws Exception {
        MerchantTenant tenantA = createTestMerchant("rls-tenant-a");
        MerchantTenant tenantB = createTestMerchant("rls-tenant-b");

        String fp = "c".repeat(64);
        whitelistRepo.createEntry(tenantA.merchantId(), fp, "CANON-RLS", "os-v1", UUID.randomUUID());
        whitelistRepo.createEntry(tenantB.merchantId(), fp, "CANON-RLS", "os-v1", UUID.randomUUID());

        // Use a dedicated connection transaction with SET LOCAL ROLE app_runtime_role
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            JdbcClient txClient = JdbcClient.create(new org.springframework.jdbc.datasource.SingleConnectionDataSource(conn, true));
            RlsSessionBinder binder = new RlsSessionBinder(txClient);

            txClient.sql("SET LOCAL ROLE app_runtime_role").update();
            binder.bindTenant(tenantA.merchantId());

            List<UUID> visibleForA = txClient.sql("SELECT merchant_id FROM merchant_customer_whitelist WHERE matched_canonical_id = 'CANON-RLS'")
                    .query(UUID.class)
                    .list();
            assertThat(visibleForA).containsExactly(tenantA.merchantId());

            binder.bindPlatformAdmin();
            List<UUID> visibleForAdmin = txClient.sql("SELECT merchant_id FROM merchant_customer_whitelist WHERE matched_canonical_id = 'CANON-RLS'")
                    .query(UUID.class)
                    .list();
            assertThat(visibleForAdmin).containsExactlyInAnyOrder(tenantA.merchantId(), tenantB.merchantId());

            conn.rollback();
        }
    }

    private static MerchantTenant createTestMerchant(String slugPrefix) {
        String slug = slugPrefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        return merchantRepo.create(new MerchantTenant(
                null,
                "Test Merchant " + slug,
                slug,
                OnboardingSource.SELF_SIGNUP,
                TenantStatus.TRIAL_ACTIVE,
                PricingTier.SHOPIFY_STARTER,
                50,
                Instant.now().plus(7, ChronoUnit.DAYS),
                false,
                Instant.now()
        ));
    }

    private static void assertRejectsWithSqlState42501(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(DataAccessException.class)
                .satisfies(ex -> {
                    SQLException sqlEx = findSqlException(ex);
                    org.assertj.core.api.Assertions.assertThatObject(sqlEx).isNotNull();
                    assertThat(sqlEx.getSQLState()).isEqualTo("42501");
                });
    }

    private static SQLException findSqlException(Throwable t) {
        Throwable cursor = t;
        while (cursor != null) {
            if (cursor instanceof SQLException sqlEx) {
                return sqlEx;
            }
            cursor = cursor.getCause();
        }
        return null;
    }
}
