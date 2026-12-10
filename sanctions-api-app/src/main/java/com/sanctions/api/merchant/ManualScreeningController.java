package com.sanctions.api.merchant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.api.auth.SessionTokenService;
import com.sanctions.api.auth.TenantContextHolder;
import com.sanctions.api.integration.ScreeningEngineGateway;
import com.sanctions.connector.b2b.FiftyPercentOwnershipEvaluator;
import com.sanctions.connector.b2b.FiftyPercentOwnershipEvaluator.OwnershipEdge;
import com.sanctions.connector.b2b.FiftyPercentOwnershipEvaluator.OwnershipEvaluation;
import com.sanctions.connector.b2b.TradeDocumentPartyExtractor;
import com.sanctions.connector.b2b.TradeDocumentPartyExtractor.ExtractedTradeDocument;
import com.sanctions.connector.b2b.VesselImoValidator;
import com.sanctions.connector.b2b.VesselImoValidator.ImoValidationResult;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.screening.ScreeningStatus;
import com.sanctions.domain.triage.TriageRunRecord;
import com.sanctions.persistence.audit.ScreeningEventAuditRepository;
import com.sanctions.persistence.audit.ScreeningEventRecord;
import com.sanctions.persistence.tenant.AlertWorkQueueRepository;
import com.sanctions.persistence.tenant.AlertWorkQueueRepository.AlertWorkQueueItem;
import com.sanctions.persistence.tenant.BillingMeterRepository;
import com.sanctions.persistence.tenant.MerchantPolicyRepository;
import com.sanctions.triage.graph.SanctionsTriageGraph;
import com.sanctions.triage.graph.TriageAlertContext;
import jakarta.annotation.PreDestroy;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Ad-hoc B2B counterparty/vessel screening ({@code POST /api/v1/screen}) and
 * PDF Commercial Invoice / Bill of Lading party extraction &amp; batch screening
 * ({@code POST /api/v1/screen/document}).
 */
@RestController
@RequestMapping("/api/v1/screen")
public class ManualScreeningController {

    private static final Logger log = LoggerFactory.getLogger(ManualScreeningController.class);

    private final ScreeningEngineGateway screeningGateway;
    private final MerchantPolicyRepository policyRepository;
    private final ScreeningEventAuditRepository auditRepository;
    private final AlertWorkQueueRepository alertWorkQueueRepository;
    private final BillingMeterRepository billingMeterRepository;
    private final TradeDocumentPartyExtractor documentExtractor;
    private final FiftyPercentOwnershipEvaluator ownershipEvaluator;
    private final SanctionsTriageGraph triageGraph;
    private final TenantContextHolder tenantContextHolder;
    private final ObjectMapper objectMapper;
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public ManualScreeningController(ScreeningEngineGateway screeningGateway,
                                     MerchantPolicyRepository policyRepository,
                                     ScreeningEventAuditRepository auditRepository,
                                     AlertWorkQueueRepository alertWorkQueueRepository,
                                     BillingMeterRepository billingMeterRepository,
                                     TradeDocumentPartyExtractor documentExtractor,
                                     FiftyPercentOwnershipEvaluator ownershipEvaluator,
                                     ObjectProvider<SanctionsTriageGraph> triageGraphProvider,
                                     TenantContextHolder tenantContextHolder,
                                     ObjectMapper objectMapper) {
        this.screeningGateway = screeningGateway;
        this.policyRepository = policyRepository;
        this.auditRepository = auditRepository;
        this.alertWorkQueueRepository = alertWorkQueueRepository;
        this.billingMeterRepository = billingMeterRepository;
        this.documentExtractor = documentExtractor;
        this.ownershipEvaluator = ownershipEvaluator;
        this.triageGraph = triageGraphProvider.getIfAvailable();
        this.tenantContextHolder = tenantContextHolder;
        this.objectMapper = objectMapper;
    }

    @PostMapping
    @Transactional
    public ManualScreenResponse screenParty(@Valid @RequestBody ManualScreenRequest body) throws Exception {
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();

        MerchantPolicyConfig policy = policyRepository.findOrDefault(merchantId);

        ImoValidationResult imoValidation = null;
        List<String> ids = new ArrayList<>(body.idNumbers() == null ? List.of() : body.idNumbers());
        if (body.vesselImo() != null && !body.vesselImo().isBlank()) {
            imoValidation = VesselImoValidator.validate(body.vesselImo());
            if (imoValidation.valid()) {
                ids.add(imoValidation.normalizedImo().replace("IMO ", ""));
            }
        }

        EntitySchemaType schemaType = body.entityType() != null
                ? body.entityType()
                : (body.companyName() != null && !body.companyName().isBlank()
                        ? EntitySchemaType.COMPANY
                        : EntitySchemaType.PERSON);

        ScreeningRequest request = new ScreeningRequest(
                merchantId,
                ConnectorType.DIRECT_API,
                body.referenceId() != null ? body.referenceId() : "MANUAL-" + UUID.randomUUID().toString().substring(0, 8),
                null,
                body.partyName().trim(),
                body.companyName(),
                schemaType,
                body.countryCode(),
                body.region(),
                body.city(),
                body.postalCode(),
                body.countryCode(),
                body.ipAddress(),
                body.email(),
                body.birthDate(),
                body.birthYear(),
                ids,
                body.transactionValueUsd() != null ? body.transactionValueUsd() : BigDecimal.ZERO,
                body.notes(),
                List.of()
        );

        ScreeningResult result = screeningGateway.screen(request, policy);
        persistAuditAndMeter(request, result, policy);

        OwnershipEvaluation ownershipEval = null;
        if (body.ownershipEdges() != null && !body.ownershipEdges().isEmpty()) {
            ownershipEval = ownershipEvaluator.evaluate(
                    body.partyName().trim(),
                    body.ownershipEdges(),
                    body.sanctionedOwnerIds() == null ? Set.of() : body.sanctionedOwnerIds()
            );
        }

        return new ManualScreenResponse(result, imoValidation, ownershipEval);
    }

    @PostMapping(value = "/document", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Transactional
    public DocumentScreenResponse screenTradeDocument(@RequestPart("file") MultipartFile file) throws IOException {
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();

        String fileName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "trade-document.pdf";
        ExtractedTradeDocument extracted = documentExtractor.extractFromPdf(file.getBytes());
        List<ScreeningRequest> partyRequests = documentExtractor.toScreeningRequests(merchantId, fileName, extracted);

        MerchantPolicyConfig policy = policyRepository.findOrDefault(merchantId);
        List<PartyScreeningOutcome> outcomes = new ArrayList<>();
        for (ScreeningRequest req : partyRequests) {
            ScreeningResult res = screeningGateway.screen(req, policy);
            try {
                persistAuditAndMeter(req, res, policy);
            } catch (Exception ignored) {
                // Keep batch resilient
            }
            outcomes.add(new PartyScreeningOutcome(req.externalOrderId(), req.partyName(), req.entityTypeHint(), res));
        }

        return new DocumentScreenResponse(fileName, extracted, outcomes);
    }

    private void persistAuditAndMeter(ScreeningRequest req, ScreeningResult res, MerchantPolicyConfig policy) throws Exception {
        CandidateMatch top = res.topCandidate();
        Instant screenedAt = res.screenedAt() != null ? res.screenedAt() : Instant.now();
        auditRepository.append(new ScreeningEventRecord(
                res.screeningEventId(),
                screenedAt,
                req.merchantId(),
                req.connectorType(),
                req.externalOrderId(),
                req.fulfillmentOrderId(),
                res.datasetVersionId(),
                objectMapper.writeValueAsString(req),
                res.topScore(),
                top != null && top.entity() != null ? top.entity().entityId() : null,
                top != null && top.entity() != null ? top.entity().canonicalId() : null,
                res.status(),
                res.sanctionedTerritoryHit(),
                res.sanctionedTerritoryReason(),
                res.transshipmentRiskLevel(),
                objectMapper.writeValueAsString(res),
                res.stage1LatencyMs(),
                res.stage2LatencyMs()
        ));
        billingMeterRepository.recordUsageIdempotent(req.merchantId(), res.screeningEventId(), req.connectorType(), 1);

        if (res.status() == ScreeningStatus.HELD_FOR_REVIEW
                || res.status() == ScreeningStatus.HELD_SANCTIONED_TERRITORY) {
            String priority = res.sanctionedTerritoryHit() ? "CRITICAL" : "HIGH";
            String summaryJson = buildAlertSummaryJson(req, res, policy);
            alertWorkQueueRepository.upsertAlert(new AlertWorkQueueItem(
                    UUID.randomUUID(),
                    req.merchantId(),
                    res.screeningEventId(),
                    screenedAt,
                    null,
                    req.externalOrderId(),
                    req.fulfillmentOrderId(),
                    null,
                    top != null && top.entity() != null ? top.entity().canonicalId() : null,
                    res.topScore(),
                    "OPEN",
                    priority,
                    null,
                    null,
                    null,
                    summaryJson,
                    Instant.now(),
                    Instant.now(),
                    null
            ));
            scheduleAsyncTriage(req, res, policy);
        }
    }

    private String buildAlertSummaryJson(ScreeningRequest req, ScreeningResult res, MerchantPolicyConfig policy) {
        try {
            CandidateMatch top = res.topCandidate();
            var entity = top != null ? top.entity() : null;
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("connectorType", req.connectorType() != null ? req.connectorType().name() : "DIRECT_API");
            summary.put("datasetVersionId", res.datasetVersionId());
            summary.put("orderValueUsd", req.orderValueUsd() != null ? req.orderValueUsd() : BigDecimal.ZERO);
            summary.put("shadowMode", policy != null && policy.shadowModeEnabled());
            summary.put("buyerName", req.partyName());
            summary.put("buyerEntityType", req.entityTypeHint() != null ? req.entityTypeHint().name() : "PERSON");
            summary.put("buyerCountry", req.shippingCountry() != null ? req.shippingCountry() : "");
            summary.put("buyerCity", req.shippingCity() != null ? req.shippingCity() : "");
            summary.put("transshipmentRisk", res.transshipmentRiskLevel() != null ? res.transshipmentRiskLevel().name() : "LOW");
            summary.put("sanctionedTerritoryHit", res.sanctionedTerritoryHit());
            if (res.sanctionedTerritoryReason() != null) {
                summary.put("sanctionedTerritoryReason", res.sanctionedTerritoryReason());
            }
            if (entity != null) {
                summary.put("matchedCaption", entity.strongNames().isEmpty() ? entity.canonicalId() : entity.strongNames().getFirst());
                summary.put("programTier", entity.programTier() != null ? entity.programTier().name() : "TIER_2_STANDARD");
                summary.put("sanctionPrograms", entity.sanctionPrograms());
                summary.put("entityCountries", entity.countries());
            } else if (res.sanctionedTerritoryHit()) {
                summary.put("matchedCaption", res.sanctionedTerritoryReason() != null
                        ? res.sanctionedTerritoryReason() : "Sanctioned Territory Block");
                summary.put("programTier", "TIER_1_STRICT");
                summary.put("sanctionPrograms", List.of("SANCTIONED_TERRITORY"));
            }
            return objectMapper.writeValueAsString(summary);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private void scheduleAsyncTriage(ScreeningRequest request, ScreeningResult result, MerchantPolicyConfig policy) {
        if (triageGraph == null) {
            return;
        }
        Runnable task = () -> virtualExecutor.submit(() -> runAsyncTriage(request, result, policy));
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            task.run();
                        }
                    }
            );
        } else {
            task.run();
        }
    }

    private void runAsyncTriage(ScreeningRequest request, ScreeningResult result, MerchantPolicyConfig policy) {
        try {
            String fingerprint = SessionTokenService.sha256Hex(
                    (request.partyName() + "|" + request.shippingCountry() + "|" + request.email()).toLowerCase());
            TriageAlertContext alertContext = new TriageAlertContext(
                    UUID.randomUUID(),
                    request,
                    result,
                    fingerprint,
                    0,
                    null,
                    Instant.now()
            );
            TriageRunRecord runRecord = triageGraph.run(alertContext, policy);
            if (request.merchantId() != null) {
                String recommended = runRecord.rawDispositionMemo() != null
                        && runRecord.rawDispositionMemo().recommendedAction() != null
                        ? runRecord.rawDispositionMemo().recommendedAction().name()
                        : null;
                Double confidence = runRecord.rawDispositionMemo() != null
                        ? runRecord.rawDispositionMemo().confidenceScore()
                        : null;
                alertWorkQueueRepository.updateTriageOutcome(
                        request.merchantId(),
                        result.screeningEventId(),
                        runRecord.triageRunId(),
                        runRecord.targetState().name(),
                        recommended,
                        confidence,
                        null
                );
            }
        } catch (Exception ex) {
            log.error("Async SanctionsTriageGraph execution failed for manual screeningEventId={}",
                    result.screeningEventId(), ex);
        }
    }

    @PreDestroy
    public void shutdown() {
        virtualExecutor.shutdown();
    }

    public record ManualScreenRequest(
            @NotBlank String partyName,
            String companyName,
            EntitySchemaType entityType,
            String countryCode,
            String region,
            String city,
            String postalCode,
            String email,
            String ipAddress,
            String birthDate,
            Integer birthYear,
            String vesselImo,
            List<String> idNumbers,
            BigDecimal transactionValueUsd,
            String referenceId,
            String notes,
            List<OwnershipEdge> ownershipEdges,
            Set<String> sanctionedOwnerIds
    ) {}

    public record ManualScreenResponse(
            ScreeningResult screeningResult,
            ImoValidationResult imoValidation,
            OwnershipEvaluation fiftyPercentOwnershipEvaluation
    ) {}

    public record PartyScreeningOutcome(
            String partyRoleReference,
            String partyName,
            EntitySchemaType schemaType,
            ScreeningResult screeningResult
    ) {}

    public record DocumentScreenResponse(
            String fileName,
            ExtractedTradeDocument extractedDocument,
            List<PartyScreeningOutcome> partyResults
    ) {}
}
