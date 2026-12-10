package com.sanctions.api.merchant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.api.auth.SessionTokenService;
import com.sanctions.api.auth.TenantContextHolder;
import com.sanctions.connector.shipping.ShippingConnectorRegistry;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.compliance.ActorType;
import com.sanctions.domain.compliance.CaseDispositionRecord;
import com.sanctions.domain.compliance.DispositionDecision;
import com.sanctions.domain.identity.AuthenticatedPrincipal;
import com.sanctions.domain.spi.FulfillmentHoldPort;
import com.sanctions.domain.spi.FulfillmentHoldPort.ReleaseHoldCommand;
import com.sanctions.domain.triage.RecommendedAction;
import com.sanctions.domain.triage.TriageRunRecord;
import com.sanctions.persistence.audit.CaseDispositionRepository;
import com.sanctions.persistence.audit.ScreeningEventAuditRepository;
import com.sanctions.persistence.audit.ScreeningEventRecord;
import com.sanctions.persistence.audit.TriageAgentRunRepository;
import com.sanctions.persistence.tenant.AlertWorkQueueRepository;
import com.sanctions.persistence.tenant.AlertWorkQueueRepository.AlertWorkQueueItem;
import com.sanctions.persistence.version.WhitelistRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Merchant compliance alert queue, case dossier inspection, human disposition recording,
 * and regulator-ready audit log export endpoints.
 */
@RestController
@RequestMapping("/api/v1")
public class CaseReviewController {

    private final AlertWorkQueueRepository alertRepository;
    private final ScreeningEventAuditRepository screeningAuditRepository;
    private final TriageAgentRunRepository triageRunRepository;
    private final CaseDispositionRepository dispositionRepository;
    private final WhitelistRepository whitelistRepository;
    private final ShippingConnectorRegistry connectorRegistry;
    private final TenantContextHolder tenantContextHolder;
    private final ObjectMapper objectMapper;

    public CaseReviewController(AlertWorkQueueRepository alertRepository,
                                ScreeningEventAuditRepository screeningAuditRepository,
                                TriageAgentRunRepository triageRunRepository,
                                CaseDispositionRepository dispositionRepository,
                                WhitelistRepository whitelistRepository,
                                ShippingConnectorRegistry connectorRegistry,
                                TenantContextHolder tenantContextHolder,
                                ObjectMapper objectMapper) {
        this.alertRepository = alertRepository;
        this.screeningAuditRepository = screeningAuditRepository;
        this.triageRunRepository = triageRunRepository;
        this.dispositionRepository = dispositionRepository;
        this.whitelistRepository = whitelistRepository;
        this.connectorRegistry = connectorRegistry;
        this.tenantContextHolder = tenantContextHolder;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/cases")
    @Transactional(readOnly = true)
    public List<AlertWorkQueueItem> listCases(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();
        int boundedLimit = Math.min(Math.max(1, limit), 200);
        return alertRepository.findByMerchant(merchantId, status, boundedLimit, Math.max(0, offset));
    }

    @GetMapping("/cases/{id}")
    @Transactional(readOnly = true)
    public CaseDetailResponse getCase(@PathVariable("id") UUID id) {
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();

        AlertWorkQueueItem alert = resolveAlert(merchantId, id);
        ScreeningEventRecord screeningEvent = screeningAuditRepository
                .findById(merchantId, alert.screeningEventId())
                .orElse(null);
        TriageRunRecord latestTriage = triageRunRepository
                .findLatestByScreeningEventId(merchantId, alert.screeningEventId())
                .orElse(null);
        List<CaseDispositionRecord> dispositions = dispositionRepository
                .findByScreeningEventId(merchantId, alert.screeningEventId());

        return new CaseDetailResponse(alert, screeningEvent, latestTriage, dispositions);
    }

    @PostMapping("/cases/{id}/disposition")
    @Transactional
    public DispositionSubmissionResponse submitDisposition(
            @PathVariable("id") UUID id,
            @Valid @RequestBody DispositionRequest request) {
        AuthenticatedPrincipal principal = TenantContextHolder.requirePrincipal();
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();

        String trimmedRationale = request.rationale() == null ? "" : request.rationale().trim();
        if (trimmedRationale.length() < 10) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Mandatory audit rationale must be at least 10 characters."
            );
        }

        AlertWorkQueueItem alert = resolveAlert(merchantId, id);
        ScreeningEventRecord screeningEvent = screeningAuditRepository
                .findById(merchantId, alert.screeningEventId())
                .orElse(null);
        Optional<TriageRunRecord> latestTriageOpt = triageRunRepository
                .findLatestByScreeningEventId(merchantId, alert.screeningEventId());

        boolean overrodeAi = computeAiOverride(latestTriageOpt.orElse(null), request.decision());
        boolean holdReleased = false;

        if ((request.decision() == DispositionDecision.RELEASE_FALSE_POSITIVE
                || request.decision() == DispositionDecision.RELEASE_WHITELIST)
                && alert.fulfillmentHoldId() != null
                && !alert.fulfillmentHoldId().isBlank()) {
            ConnectorType connectorType = screeningEvent != null ? screeningEvent.connectorType() : ConnectorType.SHOPIFY;
            Optional<FulfillmentHoldPort> portOpt = connectorRegistry.findHoldPort(connectorType);
            if (portOpt.isPresent()) {
                var releaseResult = portOpt.get().releaseHold(new ReleaseHoldCommand(
                        merchantId,
                        alert.fulfillmentOrderId(),
                        alert.fulfillmentHoldId(),
                        trimmedRationale
                ));
                holdReleased = releaseResult.success();
            }
        }

        UUID dispositionId = UUID.randomUUID();
        CaseDispositionRecord record = new CaseDispositionRecord(
                dispositionId,
                alert.screeningEventId(),
                alert.screeningEventCreatedAt(),
                latestTriageOpt.map(TriageRunRecord::triageRunId).orElse(alert.latestTriageRunId()),
                merchantId,
                ActorType.HUMAN,
                principal.email(),
                request.decision(),
                trimmedRationale,
                overrodeAi,
                alert.fulfillmentHoldId(),
                Instant.now()
        );
        dispositionRepository.append(record);

        if (request.decision() == DispositionDecision.RELEASE_WHITELIST
                && alert.matchedCanonicalId() != null
                && !alert.matchedCanonicalId().isBlank()) {
            String datasetVersion = screeningEvent != null ? screeningEvent.datasetVersionId() : "unknown";
            String fingerprint = SessionTokenService.sha256Hex(
                    merchantId + ":" + alert.externalOrderId() + ":" + alert.matchedCanonicalId());
            whitelistRepository.createEntry(
                    merchantId,
                    fingerprint,
                    alert.matchedCanonicalId(),
                    datasetVersion,
                    dispositionId
            );
        }

        String nextQueueStatus = switch (request.decision()) {
            case ESCALATE_L2 -> "ESCALATED_L2";
            case REQUEST_RFI -> "AWAITING_RFI";
            case CONFIRM_BLOCK -> "BLOCKED";
            case RELEASE_WHITELIST -> "WHITELIST_CLEARED";
            case RELEASE_FALSE_POSITIVE, AUTO_CLEAR -> "RESOLVED";
        };
        alertRepository.markResolved(merchantId, alert.alertId(), nextQueueStatus);

        return new DispositionSubmissionResponse(record, nextQueueStatus, holdReleased);
    }

    @GetMapping("/audit/export")
    @Transactional(readOnly = true)
    public ResponseEntity<String> exportAudit(
            @RequestParam(defaultValue = "csv") String format,
            @RequestParam(defaultValue = "500") int limit) throws Exception {
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();

        int boundedLimit = Math.min(Math.max(1, limit), 5000);
        List<ScreeningEventRecord> events = screeningAuditRepository.findRecentByMerchant(merchantId, boundedLimit, 0);
        List<CaseDispositionRecord> dispositions = dispositionRepository.findRecentByMerchant(merchantId, boundedLimit, 0);

        if ("json".equalsIgnoreCase(format)) {
            String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of(
                    "merchantId", merchantId,
                    "exportedAt", Instant.now().toString(),
                    "screeningEventCount", events.size(),
                    "dispositionCount", dispositions.size(),
                    "screeningEvents", events,
                    "caseDispositions", dispositions
            ));
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"sanctions-audit-export.json\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(json);
        }

        StringBuilder csv = new StringBuilder();
        csv.append("screening_event_id,created_at,connector_type,external_order_id,dataset_version_id,match_score,matched_canonical_id,initial_status,sanctioned_territory_hit,transshipment_risk\n");
        for (ScreeningEventRecord e : events) {
            csv.append(csvEscape(e.screeningEventId().toString())).append(',')
                    .append(csvEscape(e.createdAt().toString())).append(',')
                    .append(csvEscape(e.connectorType().name())).append(',')
                    .append(csvEscape(e.externalOrderId())).append(',')
                    .append(csvEscape(e.datasetVersionId())).append(',')
                    .append(String.format("%.4f", e.matchScore())).append(',')
                    .append(csvEscape(e.matchedCanonicalId())).append(',')
                    .append(csvEscape(e.initialStatus().name())).append(',')
                    .append(e.sanctionedTerritoryHit()).append(',')
                    .append(csvEscape(e.transshipmentRiskLevel().name())).append('\n');
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"sanctions-audit-export.csv\"")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(csv.toString());
    }

    private AlertWorkQueueItem resolveAlert(UUID merchantId, UUID id) {
        return alertRepository.findById(merchantId, id)
                .or(() -> alertRepository.findByScreeningEventId(merchantId, id))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Compliance case not found: " + id));
    }

    private static boolean computeAiOverride(TriageRunRecord triage, DispositionDecision humanDecision) {
        if (triage == null || triage.rawDispositionMemo() == null || triage.rawDispositionMemo().recommendedAction() == null) {
            return false;
        }
        RecommendedAction rec = triage.rawDispositionMemo().recommendedAction();
        boolean humanCleared = humanDecision == DispositionDecision.RELEASE_FALSE_POSITIVE
                || humanDecision == DispositionDecision.RELEASE_WHITELIST;
        boolean humanBlockedOrEscalated = humanDecision == DispositionDecision.CONFIRM_BLOCK
                || humanDecision == DispositionDecision.ESCALATE_L2;
        return (rec == RecommendedAction.RECOMMEND_CLEAR && humanBlockedOrEscalated)
                || (rec == RecommendedAction.ESCALATE_L2 && humanCleared);
    }

    private static String csvEscape(String value) {
        if (value == null) {
            return "";
        }
        if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    public record CaseDetailResponse(
            AlertWorkQueueItem alert,
            ScreeningEventRecord screeningEvent,
            TriageRunRecord latestTriageRun,
            List<CaseDispositionRecord> dispositions
    ) {}

    public record DispositionRequest(
            @NotNull DispositionDecision decision,
            @NotBlank String rationale
    ) {}

    public record DispositionSubmissionResponse(
            CaseDispositionRecord disposition,
            String updatedStatus,
            boolean externalHoldReleased
    ) {}
}
