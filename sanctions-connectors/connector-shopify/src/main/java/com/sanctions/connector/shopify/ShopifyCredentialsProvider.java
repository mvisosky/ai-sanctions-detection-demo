package com.sanctions.connector.shopify;

import java.util.Optional;
import java.util.UUID;

/**
 * Resolves Shopify shop credentials and GraphQL Admin API endpoint for a tenant.
 */
@FunctionalInterface
public interface ShopifyCredentialsProvider {

    Optional<ShopifyShopCredentials> findCredentials(UUID merchantId);

    record ShopifyShopCredentials(
            UUID merchantId,
            String shopDomain,
            String accessToken,
            String apiBaseUrlOverride
    ) {
        public ShopifyShopCredentials(UUID merchantId, String shopDomain, String accessToken) {
            this(merchantId, shopDomain, accessToken, null);
        }

        public String graphqlEndpoint(String apiVersion) {
            String version = (apiVersion == null || apiVersion.isBlank()) ? "2025-01" : apiVersion;
            if (apiBaseUrlOverride != null && !apiBaseUrlOverride.isBlank()) {
                String trimmed = apiBaseUrlOverride.endsWith("/")
                        ? apiBaseUrlOverride.substring(0, apiBaseUrlOverride.length() - 1)
                        : apiBaseUrlOverride;
                return trimmed + "/admin/api/" + version + "/graphql.json";
            }
            return "https://" + shopDomain + "/admin/api/" + version + "/graphql.json";
        }
    }
}
