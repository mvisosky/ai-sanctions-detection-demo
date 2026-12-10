package com.sanctions.api.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.api.auth.AuthStore;
import com.sanctions.api.auth.SessionTokenService;
import com.sanctions.connector.shopify.ShopifyGdprService;
import com.sanctions.connector.shopify.ShopifyGdprService.GdprComplianceReport;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.persistence.outbox.WebhookOutboxRepository;
import com.sanctions.persistence.security.EnvelopeCryptoService;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Inbound Shopify webhook ingestion controller.
 * HMAC-SHA256 signatures are strictly verified upfront by {@code ShopifyHmacVerificationFilter}.
 * Operational screening webhooks are encrypted and written idempotently to {@code webhook_outbox}
 * and acknowledged with {@code 200 OK} immediately (&lt; 50 ms) to stay well inside Shopify's 5-second timeout.
 */
@RestController
@RequestMapping("/webhooks/shopify")
public class ShopifyWebhookController {

    private static final Logger log = LoggerFactory.getLogger(ShopifyWebhookController.class);

    private final WebhookOutboxRepository outboxRepository;
    private final AuthStore authStore;
    private final ShopifyGdprService gdprService;
    private final EnvelopeCryptoService envelopeCryptoService;
    private final ObjectMapper objectMapper;

    public ShopifyWebhookController(WebhookOutboxRepository outboxRepository,
                                    AuthStore authStore,
                                    ShopifyGdprService gdprService,
                                    ObjectProvider<EnvelopeCryptoService> envelopeCryptoProvider,
                                    ObjectMapper objectMapper) {
        this.outboxRepository = outboxRepository;
        this.authStore = authStore;
        this.gdprService = gdprService;
        this.envelopeCryptoService = envelopeCryptoProvider.getIfAvailable();
        this.objectMapper = objectMapper;
    }

    @PostMapping({"/orders-create", "/orders/create"})
    public ResponseEntity<Map<String, Object>> ordersCreate(
            @RequestBody String rawPayload,
            @RequestHeader(value = "X-Shopify-Shop-Domain", required = false) String shopDomain,
            @RequestHeader(value = "X-Shopify-Webhook-Id", required = false) String webhookId) {
        return enqueueWebhook("orders/create", rawPayload, shopDomain, webhookId);
    }

    @PostMapping({"/customers-create", "/customers/create"})
    public ResponseEntity<Map<String, Object>> customersCreate(
            @RequestBody String rawPayload,
            @RequestHeader(value = "X-Shopify-Shop-Domain", required = false) String shopDomain,
            @RequestHeader(value = "X-Shopify-Webhook-Id", required = false) String webhookId) {
        return enqueueWebhook("customers/create", rawPayload, shopDomain, webhookId);
    }

    @PostMapping({"/customers-data-request", "/customers/data_request"})
    public ResponseEntity<GdprComplianceReport> customersDataRequest(
            @RequestBody String rawPayload,
            @RequestHeader(value = "X-Shopify-Shop-Domain", required = false) String shopDomain,
            @RequestHeader(value = "X-Shopify-Webhook-Id", required = false) String webhookId) {
        enqueueWebhook("customers/data_request", rawPayload, shopDomain, webhookId);
        GdprCustomerContext ctx = parseGdprCustomer(rawPayload, shopDomain);
        UUID merchantId = resolveMerchantId(ctx.shopDomain());
        GdprComplianceReport report = gdprService.handleCustomerDataRequest(
                merchantId, ctx.shopDomain(), ctx.customerId(), ctx.customerEmail());
        return ResponseEntity.ok(report);
    }

    @PostMapping({"/customers-redact", "/customers/redact"})
    public ResponseEntity<GdprComplianceReport> customersRedact(
            @RequestBody String rawPayload,
            @RequestHeader(value = "X-Shopify-Shop-Domain", required = false) String shopDomain,
            @RequestHeader(value = "X-Shopify-Webhook-Id", required = false) String webhookId) {
        enqueueWebhook("customers/redact", rawPayload, shopDomain, webhookId);
        GdprCustomerContext ctx = parseGdprCustomer(rawPayload, shopDomain);
        UUID merchantId = resolveMerchantId(ctx.shopDomain());
        GdprComplianceReport report = gdprService.handleCustomerRedact(
                merchantId, ctx.shopDomain(), ctx.customerId(), ctx.customerEmail());
        return ResponseEntity.ok(report);
    }

    @PostMapping({"/shop-redact", "/shop/redact"})
    public ResponseEntity<GdprComplianceReport> shopRedact(
            @RequestBody String rawPayload,
            @RequestHeader(value = "X-Shopify-Shop-Domain", required = false) String shopDomain,
            @RequestHeader(value = "X-Shopify-Webhook-Id", required = false) String webhookId) {
        enqueueWebhook("shop/redact", rawPayload, shopDomain, webhookId);
        GdprCustomerContext ctx = parseGdprCustomer(rawPayload, shopDomain);
        UUID merchantId = resolveMerchantId(ctx.shopDomain());
        GdprComplianceReport report = gdprService.handleShopRedact(merchantId, ctx.shopDomain());
        return ResponseEntity.ok(report);
    }

    private ResponseEntity<Map<String, Object>> enqueueWebhook(String topic,
                                                               String rawPayload,
                                                               String shopDomain,
                                                               String webhookId) {
        String effectiveWebhookId = (webhookId != null && !webhookId.isBlank())
                ? webhookId.trim()
                : topic + ":" + SessionTokenService.sha256Hex(rawPayload == null ? "" : rawPayload);
        UUID merchantId = resolveMerchantId(shopDomain);
        String payloadEnvelopeJson = encryptIfAvailable(rawPayload == null ? "{}" : rawPayload);

        Optional<UUID> enqueuedId = outboxRepository.enqueueIdempotent(
                merchantId,
                ConnectorType.SHOPIFY,
                effectiveWebhookId,
                topic,
                payloadEnvelopeJson
        );

        boolean deduplicated = enqueuedId.isEmpty();
        log.info("Shopify webhook accepted topic={}, shop={}, webhookId={}, deduplicated={}",
                topic, shopDomain, effectiveWebhookId, deduplicated);

        return ResponseEntity.ok(Map.of(
                "accepted", true,
                "topic", topic,
                "webhookId", effectiveWebhookId,
                "deduplicated", deduplicated,
                "outboxId", enqueuedId.map(UUID::toString).orElse("duplicate")
        ));
    }

    private UUID resolveMerchantId(String shopDomain) {
        if (shopDomain == null || shopDomain.isBlank()) {
            return null;
        }
        return authStore.findMerchantIdByShopifyDomain(shopDomain).orElse(null);
    }

    private String encryptIfAvailable(String rawPayload) {
        if (envelopeCryptoService != null) {
            return envelopeCryptoService.encryptToEnvelopeJson(rawPayload);
        }
        return rawPayload;
    }

    private GdprCustomerContext parseGdprCustomer(String rawPayload, String headerShopDomain) {
        try {
            JsonNode root = objectMapper.readTree(rawPayload == null ? "{}" : rawPayload);
            String domain = root.path("shop_domain").asText(headerShopDomain == null ? "unknown.myshopify.com" : headerShopDomain);
            String customerId = root.path("customer").path("id").asText(null);
            String customerEmail = root.path("customer").path("email").asText(null);
            return new GdprCustomerContext(domain, customerId, customerEmail);
        } catch (Exception ex) {
            return new GdprCustomerContext(
                    headerShopDomain == null ? "unknown.myshopify.com" : headerShopDomain, null, null);
        }
    }

    private record GdprCustomerContext(String shopDomain, String customerId, String customerEmail) {}
}
