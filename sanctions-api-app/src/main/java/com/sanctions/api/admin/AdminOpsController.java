package com.sanctions.api.admin;

import com.sanctions.api.auth.TenantContextHolder;
import com.sanctions.domain.compliance.DatasetVersionRecord;
import com.sanctions.persistence.audit.CaseDispositionRepository;
import com.sanctions.persistence.audit.CaseDispositionRepository.OverrideTelemetrySummary;
import com.sanctions.persistence.audit.PlatformAdminAuditEvent;
import com.sanctions.persistence.audit.PlatformAdminAuditRepository;
import com.sanctions.persistence.audit.TriageAgentRunRepository;
import com.sanctions.persistence.audit.TriageAgentRunRepository.CitationTelemetrySummary;
import com.sanctions.persistence.outbox.WebhookOutboxRepository;
import com.sanctions.persistence.outbox.WebhookOutboxRepository.OutboxBacklogStats;
import com.sanctions.persistence.version.DatasetVersionRepository;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Platform Admin Console operational telemetry endpoint: live OpenSanctions dataset version,
 * webhook outbox / DLQ backlog, shadow-mode AI override drift, citation verification health,
 * and recent platform admin audit events.
 */
@RestController
@RequestMapping("/api/v1/admin/ops")
public class AdminOpsController {

    private final DatasetVersionRepository datasetVersionRepository;
    private final WebhookOutboxRepository outboxRepository;
    private final CaseDispositionRepository dispositionRepository;
    private final TriageAgentRunRepository triageRunRepository;
    private final PlatformAdminAuditRepository adminAuditRepository;
    private final TenantContextHolder tenantContextHolder;

    public AdminOpsController(DatasetVersionRepository datasetVersionRepository,
                              WebhookOutboxRepository outboxRepository,
                              CaseDispositionRepository dispositionRepository,
                              TriageAgentRunRepository triageRunRepository,
                              PlatformAdminAuditRepository adminAuditRepository,
                              TenantContextHolder tenantContextHolder) {
        this.datasetVersionRepository = datasetVersionRepository;
        this.outboxRepository = outboxRepository;
        this.dispositionRepository = dispositionRepository;
        this.triageRunRepository = triageRunRepository;
        this.adminAuditRepository = adminAuditRepository;
        this.tenantContextHolder = tenantContextHolder;
    }

    @GetMapping("/overview")
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN','PLATFORM_SUPPORT','PLATFORM_AUDITOR')")
    @Transactional(readOnly = true)
    public PlatformOpsOverview getOverview(@RequestParam(defaultValue = "7") int windowDays) {
        tenantContextHolder.bindCurrentRlsContext();
        int boundedDays = Math.min(Math.max(1, windowDays), 90);
        Instant since = Instant.now().minus(boundedDays, ChronoUnit.DAYS);

        DatasetVersionRecord activeDataset = datasetVersionRepository.findActive().orElse(null);
        List<DatasetVersionRecord> recentDatasets = datasetVersionRepository.findRecent(10);
        OutboxBacklogStats outboxStats = outboxRepository.getBacklogStats();
        OverrideTelemetrySummary overrideTelemetry = dispositionRepository.getOverrideTelemetry(since);
        CitationTelemetrySummary citationTelemetry = triageRunRepository.getCitationTelemetry(since);
        List<PlatformAdminAuditEvent> recentAdminEvents = adminAuditRepository.findRecent(25, 0);

        return new PlatformOpsOverview(
                activeDataset,
                recentDatasets,
                outboxStats,
                overrideTelemetry,
                citationTelemetry,
                recentAdminEvents,
                Instant.now()
        );
    }

    public record PlatformOpsOverview(
            DatasetVersionRecord activeDataset,
            List<DatasetVersionRecord> recentDatasets,
            OutboxBacklogStats outboxBacklog,
            OverrideTelemetrySummary shadowModeOverrideTelemetry,
            CitationTelemetrySummary citationTelemetry,
            List<PlatformAdminAuditEvent> recentAdminAuditEvents,
            Instant generatedAt
    ) {}
}
