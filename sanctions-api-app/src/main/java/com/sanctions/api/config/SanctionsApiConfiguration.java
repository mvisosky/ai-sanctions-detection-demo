package com.sanctions.api.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.connector.b2b.FiftyPercentOwnershipEvaluator;
import com.sanctions.connector.b2b.HubSpotConnectorAdapter;
import com.sanctions.connector.b2b.NetSuiteConnectorAdapter;
import com.sanctions.connector.b2b.SalesforceConnectorAdapter;
import com.sanctions.connector.b2b.TradeDocumentPartyExtractor;
import com.sanctions.connector.shipping.BigCommerceConnectorAdapter;
import com.sanctions.connector.shipping.EasyPostConnectorAdapter;
import com.sanctions.connector.shipping.MakeConnectorAdapter;
import com.sanctions.connector.shipping.ShipStationConnectorAdapter;
import com.sanctions.connector.shipping.ShippingConnectorRegistry;
import com.sanctions.connector.shipping.WebhookScreeningParser;
import com.sanctions.connector.shipping.WooCommerceConnectorAdapter;
import com.sanctions.connector.shipping.ZapierConnectorAdapter;
import com.sanctions.connector.shopify.ShopifyBillingClient;
import com.sanctions.connector.shopify.ShopifyCredentialsProvider;
import com.sanctions.connector.shopify.ShopifyCredentialsProvider.ShopifyShopCredentials;
import com.sanctions.connector.shopify.ShopifyFlowTriggerClient;
import com.sanctions.connector.shopify.ShopifyFulfillmentHoldAdapter;
import com.sanctions.connector.shopify.ShopifyGdprService;
import com.sanctions.connector.shopify.ShopifyGraphQlClient;
import com.sanctions.connector.shopify.ShopifySessionTokenValidator;
import com.sanctions.connector.shopify.ShopifyWebhookPayloadParser;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.spi.FulfillmentHoldPort;
import com.sanctions.domain.spi.IpGeoPort;
import com.sanctions.domain.spi.IpGeoPort.IpGeoLocation;
import com.sanctions.domain.spi.MerchantContextLookupPort;
import com.sanctions.domain.spi.SanctionEntityLookupPort;
import com.sanctions.persistence.audit.ScreeningEventAuditRepository;
import com.sanctions.persistence.audit.TriageAgentRunRepository;
import com.sanctions.persistence.security.EnvelopeCryptoService;
import com.sanctions.persistence.tenant.MerchantTenantRepository;
import com.sanctions.persistence.tenant.MerchantTenantRepository.ConnectorInstallationRecord;
import com.sanctions.triage.graph.TriageAuditPersister;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/**
 * Wires all Phase 1–3 storefront, shipping, and B2B ERP connectors, document/ownership analyzers,
 * and triage/persistence SPI bridge beans.
 */
@Configuration
public class SanctionsApiConfiguration {

    @Bean
    public RestClient sanctionsRestClient() {
        return RestClient.builder().build();
    }

    @Bean
    public ShopifySessionTokenValidator shopifySessionTokenValidator(
            ObjectMapper objectMapper,
            @Value("${sanctions.shopify.api-key:dev-shopify-api-key}") String apiKey,
            @Value("${sanctions.shopify.api-secret:dev-shopify-api-secret}") String apiSecret) {
        return new ShopifySessionTokenValidator(apiKey, apiSecret, objectMapper);
    }

    @Bean
    public ShopifyGraphQlClient shopifyGraphQlClient(
            RestClient sanctionsRestClient,
            ObjectMapper objectMapper,
            @Value("${sanctions.shopify.api-version:2025-01}") String apiVersion) {
        return new ShopifyGraphQlClient(sanctionsRestClient, objectMapper, apiVersion, 4, null);
    }

    @Bean
    public ShopifyCredentialsProvider shopifyCredentialsProvider(
            ObjectProvider<MerchantTenantRepository> tenantRepoProvider,
            ObjectProvider<EnvelopeCryptoService> cryptoProvider,
            ObjectMapper objectMapper) {
        return merchantId -> {
            MerchantTenantRepository repo = tenantRepoProvider.getIfAvailable();
            if (repo == null) {
                return Optional.empty();
            }
            for (ConnectorInstallationRecord inst : repo.findInstallationsByMerchant(merchantId)) {
                if (inst.connectorType() == ConnectorType.SHOPIFY && "ACTIVE".equals(inst.status())) {
                    String accessToken = extractAccessToken(inst.encryptedCredentialsJson(),
                            cryptoProvider.getIfAvailable(), objectMapper);
                    return Optional.of(new ShopifyShopCredentials(
                            merchantId, inst.externalShopDomain(), accessToken));
                }
            }
            return Optional.empty();
        };
    }

    @Bean
    public ShopifyFulfillmentHoldAdapter shopifyFulfillmentHoldAdapter(
            ShopifyCredentialsProvider credentialsProvider,
            ShopifyGraphQlClient graphQlClient) {
        return new ShopifyFulfillmentHoldAdapter(credentialsProvider, graphQlClient);
    }

    @Bean
    public ShopifyFlowTriggerClient shopifyFlowTriggerClient(
            ShopifyCredentialsProvider credentialsProvider,
            ShopifyGraphQlClient graphQlClient) {
        return new ShopifyFlowTriggerClient(credentialsProvider, graphQlClient);
    }

    @Bean
    public ShopifyBillingClient shopifyBillingClient(
            ShopifyCredentialsProvider credentialsProvider,
            ShopifyGraphQlClient graphQlClient) {
        return new ShopifyBillingClient(credentialsProvider, graphQlClient);
    }

    @Bean
    public ShopifyGdprService shopifyGdprService(ObjectProvider<MerchantTenantRepository> tenantRepoProvider) {
        return new ShopifyGdprService(new ShopifyGdprService.OperationalDataPurgeHandler() {
            @Override
            public int exportCustomerOperationalRecords(UUID merchantId, String customerId, String email) {
                return 0;
            }

            @Override
            public int purgeCustomerOperationalData(UUID merchantId, String customerId, String email) {
                return 0;
            }

            @Override
            public int purgeShopOperationalData(UUID merchantId, String shopDomain) {
                MerchantTenantRepository repo = tenantRepoProvider.getIfAvailable();
                if (repo != null && shopDomain != null) {
                    return repo.markConnectorUninstalled(ConnectorType.SHOPIFY, shopDomain) ? 1 : 0;
                }
                return 0;
            }
        });
    }

    @Bean
    public ShopifyWebhookPayloadParser shopifyWebhookPayloadParser(ObjectMapper objectMapper) {
        return new ShopifyWebhookPayloadParser(objectMapper);
    }

    // --- Phase 2 Shipping & E-Commerce Connectors ---

    @Bean
    public ShipStationConnectorAdapter shipStationConnectorAdapter(ObjectMapper objectMapper) {
        return new ShipStationConnectorAdapter(objectMapper);
    }

    @Bean
    public EasyPostConnectorAdapter easyPostConnectorAdapter(ObjectMapper objectMapper) {
        return new EasyPostConnectorAdapter(objectMapper);
    }

    @Bean
    public WooCommerceConnectorAdapter wooCommerceConnectorAdapter(ObjectMapper objectMapper) {
        return new WooCommerceConnectorAdapter(objectMapper);
    }

    @Bean
    public BigCommerceConnectorAdapter bigCommerceConnectorAdapter(ObjectMapper objectMapper) {
        return new BigCommerceConnectorAdapter(objectMapper);
    }

    @Bean
    public ZapierConnectorAdapter zapierConnectorAdapter(ObjectMapper objectMapper) {
        return new ZapierConnectorAdapter(objectMapper);
    }

    @Bean
    public MakeConnectorAdapter makeConnectorAdapter(ObjectMapper objectMapper) {
        return new MakeConnectorAdapter(objectMapper);
    }

    // --- Phase 3 B2B ERP, Ownership & Document Connectors ---

    @Bean
    public NetSuiteConnectorAdapter netSuiteConnectorAdapter(ObjectMapper objectMapper) {
        return new NetSuiteConnectorAdapter(objectMapper);
    }

    @Bean
    public SalesforceConnectorAdapter salesforceConnectorAdapter(ObjectMapper objectMapper) {
        return new SalesforceConnectorAdapter(objectMapper);
    }

    @Bean
    public HubSpotConnectorAdapter hubSpotConnectorAdapter(ObjectMapper objectMapper) {
        return new HubSpotConnectorAdapter(objectMapper);
    }

    @Bean
    public TradeDocumentPartyExtractor tradeDocumentPartyExtractor() {
        return new TradeDocumentPartyExtractor();
    }

    @Bean
    public FiftyPercentOwnershipEvaluator fiftyPercentOwnershipEvaluator() {
        return new FiftyPercentOwnershipEvaluator();
    }

    @Bean
    public ShippingConnectorRegistry shippingConnectorRegistry(
            List<FulfillmentHoldPort> holdPorts,
            List<WebhookScreeningParser> parsers) {
        return new ShippingConnectorRegistry(holdPorts, parsers);
    }

    // --- Triage & Enrichment SPI Bridges ---

    @Bean
    public TriageAuditPersister triageAuditPersister(ObjectProvider<TriageAgentRunRepository> repoProvider) {
        return record -> {
            TriageAgentRunRepository repo = repoProvider.getIfAvailable();
            if (repo != null) {
                repo.append(record);
            }
        };
    }

    @Bean
    @ConditionalOnMissingBean(MerchantContextLookupPort.class)
    public MerchantContextLookupPort merchantContextLookupPort(
            ObjectProvider<ScreeningEventAuditRepository> auditRepoProvider,
            ObjectProvider<IpGeoPort> ipGeoPortProvider) {
        return (merchantId, externalOrderId, email, checkoutIp) -> {
            int priorOrders = 0;
            ScreeningEventAuditRepository auditRepo = auditRepoProvider.getIfAvailable();
            if (auditRepo != null && merchantId != null) {
                priorOrders = auditRepo.findRecentByMerchant(merchantId, 50, 0).size();
            }
            IpGeoLocation geo = ipGeoPortProvider.getIfAvailable() != null
                    ? ipGeoPortProvider.getIfAvailable().resolveIp(checkoutIp).orElse(null)
                    : null;
            String emailDomain = (email != null && email.contains("@"))
                    ? email.substring(email.indexOf('@') + 1).toLowerCase()
                    : null;
            return new MerchantContextLookupPort.MerchantOrderContext(
                    merchantId,
                    externalOrderId,
                    priorOrders,
                    priorOrders > 0 ? 90 : 1,
                    geo != null ? geo.countryIsoCode() : null,
                    geo != null ? geo.regionName() : null,
                    emailDomain,
                    365,
                    0
            );
        };
    }

    @Bean
    @ConditionalOnMissingBean(SanctionEntityLookupPort.class)
    public SanctionEntityLookupPort fallbackSanctionEntityLookupPort() {
        return entityId -> Optional.empty();
    }

    private static String extractAccessToken(String encryptedJson,
                                             EnvelopeCryptoService cryptoService,
                                             ObjectMapper objectMapper) {
        if (encryptedJson == null || encryptedJson.isBlank()) {
            return "";
        }
        try {
            String plaintext = (cryptoService != null && encryptedJson.contains("wrappedDekBase64"))
                    ? cryptoService.decryptFromEnvelopeJson(encryptedJson)
                    : encryptedJson;
            if (plaintext.trim().startsWith("{")) {
                JsonNode node = objectMapper.readTree(plaintext);
                if (node.hasNonNull("accessToken")) {
                    return node.get("accessToken").asText();
                }
                if (node.hasNonNull("access_token")) {
                    return node.get("access_token").asText();
                }
            }
            return plaintext;
        } catch (Exception ex) {
            return "";
        }
    }
}
