package com.sanctions.api.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.api.auth.SessionTokenService;
import com.sanctions.api.integration.ScreeningEngineGateway;
import com.sanctions.connector.shipping.ShippingConnectorRegistry;
import com.sanctions.connector.shopify.ShopifyFlowTriggerClient;
import com.sanctions.connector.shopify.ShopifyFlowTriggerClient.OrderFlaggedFlowEvent;
import com.sanctions.connector.shopify.ShopifyWebhookPayloadParser;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.screening.CandidateMatch;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.screening.ScreeningStatus;
import com.sanctions.domain.spi.FulfillmentHoldPort;
import com.sanctions.domain.spi.FulfillmentHoldPort.HoldCommand;
import com.sanctions.domain.spi.FulfillmentHoldPort.HoldResult;
import com.sanctions.domain.triage.TriageRunRecord;
import com.sanctions.persistence.audit.ScreeningEventAuditRepository;
import com.sanctions.persistence.audit.ScreeningEventRecord;
import com.sanctions.persistence.outbox.WebhookOutboxRecord;
import com.sanctions.persistence.outbox.WebhookOutboxRepository;
import com.sanctions.persistence.security.EnvelopeCryptoService;
import com.sanctions.persistence.tenant.AlertWorkQueueRepository;
import com.sanctions.persistence.tenant.AlertWorkQueueRepository.AlertWorkQueueItem;
import com.sanctions.persistence.tenant.BillingMeterRepository;
import com.sanctions.persistence.tenant.MerchantPolicyRepository;
import com.sanctions.triage.graph.SanctionsTriageGraph;
import com.sanctions.triage.graph.TriageAlertContext;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Polls {@code webhook_outbox} via {@code FOR UPDATE SKIP LOCKED} and processes each event
 * on Java 25 Virtual Threads:
 * <ol>
 *   <li>Decrypts payload envelope &amp; parses canonical {@link ScreeningRequest}</li>
 *   <li>Executes {@link ScreeningEngineGateway} (Stage 0 + Stage 1 + Stage 2)</li>
 *   <li>Persists immutable {@code screening_events} audit record &amp; idempotent billing meter</li>
 *   <li>Applies connector Fulfillment Hold + Shopify Flow trigger on sanctions hit</li>
 *   <li>Triggers async {@link SanctionsTriageGraph} and updates {@code alert_work_queue}</li>
 * </ol>
 */
@Component
public class OutboxScreeningWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboxScreeningWorker.class);

    private final WebhookOutboxRepository outboxRepository;
    private final ScreeningEngineGateway screeningGateway;
    private final MerchantPolicyRepository policyRepository;
    private final ScreeningEventAuditRepository screeningAuditRepository;
    private final AlertWorkQueueRepository alertWorkQueueRepository;
    private final BillingMeterRepository billingMeterRepository;
    private final ShippingConnectorRegistry connectorRegistry;
    private final ShopifyWebhookPayloadParser shopifyPayloadParser;
    private final ShopifyFlowTriggerClient shopifyFlowTriggerClient;
    private final SanctionsTriageGraph triageGraph;
    private final EnvelopeCryptoService envelopeCryptoService;
    private final ObjectMapper objectMapper;
    private final boolean pollEnabled;
    private final int batchSize;
    private final String workerId;
    private final String uiBaseUrl;
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public OutboxScreeningWorker(
            WebhookOutboxRepository outboxRepository,
            ScreeningEngineGateway screeningGateway,
            MerchantPolicyRepository policyRepository,
            ScreeningEventAuditRepository screeningAuditRepository,
            AlertWorkQueueRepository alertWorkQueueRepository,
            BillingMeterRepository billingMeterRepository,
            ShippingConnectorRegistry connectorRegistry,
            ShopifyWebhookPayloadParser shopifyPayloadParser,
            ShopifyFlowTriggerClient shopifyFlowTriggerClient,
            ObjectProvider<SanctionsTriageGraph> triageGraphProvider,
            ObjectProvider<EnvelopeCryptoService> cryptoProvider,
            ObjectMapper objectMapper,
            @Value("${sanctions.outbox.poll-enabled:true}") boolean pollEnabled,
            @Value("${sanctions.outbox.batch-size:20}") int batchSize,
            @Value("${sanctions.outbox.worker-id:sanctions-api-worker-1}") String workerId,
            @Value("${sanctions.app.ui-base-url:http://localhost:5173}") String uiBaseUrl) {
        this.outboxRepository = outboxRepository;
        this.screeningGateway = screeningGateway;
        this.policyRepository = policyRepository;
        this.screeningAuditRepository = screeningAuditRepository;
        this.alertWorkQueueRepository = alertWorkQueueRepository;
        this.billingMeterRepository = billingMeterRepository;
        this.connectorRegistry = connectorRegistry;
        this.shopifyPayloadParser = shopifyPayloadParser;
        this.shopifyFlowTriggerClient = shopifyFlowTriggerClient;
        this.triageGraph = triageGraphProvider.getIfAvailable();
        this.envelopeCryptoService = cryptoProvider.getIfAvailable();
        this.objectMapper = objectMapper;
        this.pollEnabled = pollEnabled;
        this.batchSize = Math.max(1, batchSize);
        this.workerId = workerId;
        this.uiBaseUrl = uiBaseUrl;
    }

    @Scheduled(fixedDelayString = "${sanctions.outbox.poll-interval-ms:2000}")
    public void pollAndDispatch() {
        if (!pollEnabled) {
            return;
        }
        List<WebhookOutboxRecord> claimed = outboxRepository.claimBatchForProcessing(workerId, batchSize);
        for (WebhookOutboxRecord record : claimed) {
            virtualExecutor.submit(() -> processRecord(record));
        }
    }

    public void processRecord(WebhookOutboxRecord record) {
        try {
            // GDPR compliance topics are already handled inline by ShopifyGdprService
            if (record.topic() != null && (record.topic().contains("redact") || record.topic().contains("data_request"))) {
                outboxRepository.markCompleted(record.outboxId());
                return;
            }

            String rawJson = decryptPayload(record.payloadEnvelopeJson());
            ScreeningRequest request = parseRequest(record, rawJson);
            MerchantPolicyConfig policy = record.merchantId() != null
                    ? policyRepository.findOrDefault(record.merchantId())
                    : MerchantPolicyConfig.safeDefaults(UUID.randomUUID());

            ScreeningResult result = screeningGateway.screen(request, policy);

            CandidateMatch top = result.topCandidate();
            String breakdownJson = objectMapper.writeValueAsString(result);
            Instant screenedAt = result.screenedAt() != null ? result.screenedAt() : Instant.now();

            screeningAuditRepository.append(new ScreeningEventRecord(
                    result.screeningEventId(),
                    screenedAt,
                    request.merchantId(),
                    request.connectorType(),
                    request.externalOrderId(),
                    request.fulfillmentOrderId(),
                    result.datasetVersionId(),
                    record.payloadEnvelopeJson(),
                    result.topScore(),
                    top != null && top.entity() != null ? top.entity().entityId() : null,
                    top != null && top.entity() != null ? top.entity().canonicalId() : null,
                    result.status(),
                    result.sanctionedTerritoryHit(),
                    result.sanctionedTerritoryReason(),
                    result.transshipmentRiskLevel(),
                    breakdownJson,
                    result.stage1LatencyMs(),
                    result.stage2LatencyMs()
            ));

            if (request.merchantId() != null) {
                billingMeterRepository.recordUsageIdempotent(
                        request.merchantId(), result.screeningEventId(), request.connectorType(), 1);
            }

            if (result.status() == ScreeningStatus.HELD_FOR_REVIEW
                    || result.status() == ScreeningStatus.HELD_SANCTIONED_TERRITORY) {
                handleSanctionsHit(request, result, policy, screenedAt);
            }

            outboxRepository.markCompleted(record.outboxId());
        } catch (Exception ex) {
            long backoffSeconds = Math.min(300L, 10L * (1L << Math.min(5, record.retryCount())));
            log.warn("Outbox processing failed for outboxId={}, retry={}: {}",
                    record.outboxId(), record.retryCount(), ex.getMessage());
            outboxRepository.markRetryOrDeadLetter(record.outboxId(), ex.getMessage(), Duration.ofSeconds(backoffSeconds));
        }
    }

    private void handleSanctionsHit(ScreeningRequest request,
                                    ScreeningResult result,
                                    MerchantPolicyConfig policy,
                                    Instant screenedAt) {
        String reviewDeepLink = uiBaseUrl + "/cases/" + result.screeningEventId();
        String externalHoldId = null;

        Optional<FulfillmentHoldPort> holdPort = connectorRegistry.findHoldPort(request.connectorType());
        if (holdPort.isPresent() && request.fulfillmentOrderId() != null) {
            HoldResult holdResult = holdPort.get().applyHold(new HoldCommand(
                    request.merchantId(),
                    request.externalOrderId(),
                    request.fulfillmentOrderId(),
                    "sanctions-check-v1",
                    "Order held pending sanctions & denied-party compliance review (score="
                            + String.format("%.2f", result.topScore()) + ").",
                    reviewDeepLink
            ));
            if (holdResult.success()) {
                externalHoldId = holdResult.externalHoldId();
            } else {
                log.warn("Failed to apply fulfillment hold for order {}: {}",
                        request.externalOrderId(), holdResult.errorMessage());
            }
        }

        CandidateMatch top = result.topCandidate();
        if (request.connectorType() == ConnectorType.SHOPIFY && shopifyFlowTriggerClient != null) {
            shopifyFlowTriggerClient.fireOrderFlaggedTrigger(new OrderFlaggedFlowEvent(
                    request.merchantId(),
                    request.externalOrderId(),
                    result.screeningEventId(),
                    result.topScore(),
                    top != null && top.entity() != null ? top.entity().programTier() : null,
                    top != null ? top.matchedAlias() : "Sanctioned Territory Hit",
                    reviewDeepLink
            ));
        }

        String priority = result.sanctionedTerritoryHit() ? "CRITICAL" : "HIGH";
        if (request.merchantId() != null) {
            alertWorkQueueRepository.upsertAlert(new AlertWorkQueueItem(
                    UUID.randomUUID(),
                    request.merchantId(),
                    result.screeningEventId(),
                    screenedAt,
                    null,
                    request.externalOrderId(),
                    request.fulfillmentOrderId(),
                    externalHoldId,
                    top != null && top.entity() != null ? top.entity().canonicalId() : null,
                    result.topScore(),
                    "OPEN",
                    priority,
                    null,
                    null,
                    null,
                    "{}",
                    Instant.now(),
                    Instant.now(),
                    null
            ));
        }

        if (triageGraph != null) {
            final String holdIdCopy = externalHoldId;
            virtualExecutor.submit(() -> runAsyncTriage(request, result, policy, holdIdCopy));
        }
    }

    private void runAsyncTriage(ScreeningRequest request,
                                ScreeningResult result,
                                MerchantPolicyConfig policy,
                                String externalHoldId) {
        try {
            String fingerprint = SessionTokenService.sha256Hex(
                    (request.partyName() + "|" + request.shippingCountry() + "|" + request.email()).toLowerCase());
            TriageAlertContext alertContext = new TriageAlertContext(
                    UUID.randomUUID(),
                    request,
                    result,
                    fingerprint,
                    0,
                    externalHoldId,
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
            log.error("Async SanctionsTriageGraph execution failed for screeningEventId={}",
                    result.screeningEventId(), ex);
        }
    }

    private ScreeningRequest parseRequest(WebhookOutboxRecord record, String rawJson) {
        if (record.connectorType() == ConnectorType.SHOPIFY) {
            if ("customers/create".equalsIgnoreCase(record.topic())) {
                return shopifyPayloadParser.parseCustomerWebhook(record.merchantId(), rawJson);
            }
            return shopifyPayloadParser.parseOrderWebhook(record.merchantId(), rawJson);
        }
        return connectorRegistry.findParser(record.connectorType())
                .orElseThrow(() -> new IllegalStateException("No parser for connector " + record.connectorType()))
                .parse(record.merchantId(), rawJson);
    }

    private String decryptPayload(String payloadEnvelopeJson) {
        if (envelopeCryptoService != null && payloadEnvelopeJson != null
                && payloadEnvelopeJson.contains("wrappedDekBase64")) {
            return envelopeCryptoService.decryptFromEnvelopeJson(payloadEnvelopeJson);
        }
        return payloadEnvelopeJson;
    }

    @PreDestroy
    public void shutdown() {
        virtualExecutor.shutdown();
    }
}
