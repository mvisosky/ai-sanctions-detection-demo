package com.sanctions.api.merchant;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.persistence.audit.ScreeningEventAuditRepository;
import com.sanctions.persistence.audit.ScreeningEventRecord;
import com.sanctions.persistence.tenant.BillingMeterRepository;
import com.sanctions.persistence.tenant.MerchantPolicyRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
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

    private final ScreeningEngineGateway screeningGateway;
    private final MerchantPolicyRepository policyRepository;
    private final ScreeningEventAuditRepository auditRepository;
    private final BillingMeterRepository billingMeterRepository;
    private final TradeDocumentPartyExtractor documentExtractor;
    private final FiftyPercentOwnershipEvaluator ownershipEvaluator;
    private final TenantContextHolder tenantContextHolder;
    private final ObjectMapper objectMapper;

    public ManualScreeningController(ScreeningEngineGateway screeningGateway,
                                     MerchantPolicyRepository policyRepository,
                                     ScreeningEventAuditRepository auditRepository,
                                     BillingMeterRepository billingMeterRepository,
                                     TradeDocumentPartyExtractor documentExtractor,
                                     FiftyPercentOwnershipEvaluator ownershipEvaluator,
                                     TenantContextHolder tenantContextHolder,
                                     ObjectMapper objectMapper) {
        this.screeningGateway = screeningGateway;
        this.policyRepository = policyRepository;
        this.auditRepository = auditRepository;
        this.billingMeterRepository = billingMeterRepository;
        this.documentExtractor = documentExtractor;
        this.ownershipEvaluator = ownershipEvaluator;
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
        persistAuditAndMeter(request, result);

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
                persistAuditAndMeter(req, res);
            } catch (Exception ignored) {
                // Keep batch resilient
            }
            outcomes.add(new PartyScreeningOutcome(req.externalOrderId(), req.partyName(), req.entityTypeHint(), res));
        }

        return new DocumentScreenResponse(fileName, extracted, outcomes);
    }

    private void persistAuditAndMeter(ScreeningRequest req, ScreeningResult res) throws Exception {
        var top = res.topCandidate();
        auditRepository.append(new ScreeningEventRecord(
                res.screeningEventId(),
                res.screenedAt() != null ? res.screenedAt() : Instant.now(),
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
