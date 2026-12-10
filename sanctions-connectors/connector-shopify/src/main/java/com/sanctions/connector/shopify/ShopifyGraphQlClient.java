package com.sanctions.connector.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.connector.shopify.ShopifyCredentialsProvider.ShopifyShopCredentials;
import java.time.Duration;
import java.util.Map;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * Shared Shopify Admin GraphQL client implementing leaky-bucket cost/throttle awareness
 * with automatic exponential/cost-aware retry backoff when HTTP 429 or GraphQL {@code THROTTLED} occurs.
 */
public class ShopifyGraphQlClient {

    private static final Logger log = LoggerFactory.getLogger(ShopifyGraphQlClient.class);
    public static final String DEFAULT_API_VERSION = "2025-01";
    private static final double LOW_BUCKET_THRESHOLD = 100.0;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String apiVersion;
    private final int maxAttempts;
    private final Consumer<Duration> backoffSleeper;

    public ShopifyGraphQlClient(RestClient restClient, ObjectMapper objectMapper) {
        this(restClient, objectMapper, DEFAULT_API_VERSION, 4, ShopifyGraphQlClient::defaultSleep);
    }

    public ShopifyGraphQlClient(RestClient restClient,
                                ObjectMapper objectMapper,
                                String apiVersion,
                                int maxAttempts,
                                Consumer<Duration> backoffSleeper) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.apiVersion = (apiVersion == null || apiVersion.isBlank()) ? DEFAULT_API_VERSION : apiVersion;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.backoffSleeper = backoffSleeper == null ? ShopifyGraphQlClient::defaultSleep : backoffSleeper;
    }

    public JsonNode execute(ShopifyShopCredentials credentials, String query, Map<String, Object> variables) {
        String endpoint = credentials.graphqlEndpoint(apiVersion);
        Map<String, Object> body = Map.of(
                "query", query,
                "variables", variables == null ? Map.of() : variables
        );

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                String rawResponse = restClient.post()
                        .uri(endpoint)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Shopify-Access-Token", credentials.accessToken())
                        .body(body)
                        .retrieve()
                        .body(String.class);

                JsonNode root = objectMapper.readTree(rawResponse == null ? "{}" : rawResponse);
                if (isThrottledGraphQlError(root)) {
                    if (attempt == maxAttempts) {
                        throw new ShopifyGraphQlException("Shopify GraphQL request throttled after " + attempt + " attempts");
                    }
                    Duration wait = computeThrottleBackoff(root, attempt);
                    log.warn("Shopify GraphQL THROTTLED for shop={}, attempt={}/{}, backing off {}ms",
                            credentials.shopDomain(), attempt, maxAttempts, wait.toMillis());
                    backoffSleeper.accept(wait);
                    continue;
                }

                maybePreemptivelyPace(root, credentials.shopDomain());
                return root;
            } catch (HttpClientErrorException.TooManyRequests ex) {
                if (attempt == maxAttempts) {
                    throw new ShopifyGraphQlException("Shopify HTTP 429 rate limited after " + attempt + " attempts", ex);
                }
                Duration wait = Duration.ofMillis(500L * (1L << (attempt - 1)));
                log.warn("Shopify HTTP 429 for shop={}, attempt={}/{}, backing off {}ms",
                        credentials.shopDomain(), attempt, maxAttempts, wait.toMillis());
                backoffSleeper.accept(wait);
            } catch (ShopifyGraphQlException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new ShopifyGraphQlException("Shopify GraphQL call failed for shop=" + credentials.shopDomain(), ex);
            }
        }
        throw new ShopifyGraphQlException("Exhausted Shopify GraphQL retry attempts");
    }

    private boolean isThrottledGraphQlError(JsonNode root) {
        JsonNode errors = root.path("errors");
        if (!errors.isArray()) {
            return false;
        }
        for (JsonNode err : errors) {
            String code = err.path("extensions").path("code").asText("");
            String msg = err.path("message").asText("");
            if ("THROTTLED".equalsIgnoreCase(code) || msg.toLowerCase().contains("throttled")) {
                return true;
            }
        }
        return false;
    }

    private Duration computeThrottleBackoff(JsonNode root, int attempt) {
        JsonNode throttle = root.path("extensions").path("cost").path("throttleStatus");
        double requestedCost = root.path("extensions").path("cost").path("requestedQueryCost").asDouble(50.0);
        double available = throttle.path("currentlyAvailable").asDouble(0.0);
        double restoreRate = throttle.path("restoreRate").asDouble(50.0);
        if (restoreRate > 0.0 && requestedCost > available) {
            long ms = (long) Math.ceil(((requestedCost - available) / restoreRate) * 1000.0) + 100L;
            return Duration.ofMillis(Math.min(ms, 10_000L));
        }
        return Duration.ofMillis(500L * (1L << (attempt - 1)));
    }

    private void maybePreemptivelyPace(JsonNode root, String shopDomain) {
        JsonNode throttle = root.path("extensions").path("cost").path("throttleStatus");
        if (throttle.isMissingNode()) {
            return;
        }
        double available = throttle.path("currentlyAvailable").asDouble(Double.MAX_VALUE);
        double restoreRate = throttle.path("restoreRate").asDouble(50.0);
        if (available < LOW_BUCKET_THRESHOLD && restoreRate > 0.0) {
            long ms = (long) Math.ceil(((LOW_BUCKET_THRESHOLD - available) / restoreRate) * 1000.0);
            if (ms > 0) {
                log.debug("Preemptively pacing Shopify GraphQL bucket for shop={}, available={}, sleep={}ms",
                        shopDomain, available, ms);
                backoffSleeper.accept(Duration.ofMillis(Math.min(ms, 3_000L)));
            }
        }
    }

    private static void defaultSleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static class ShopifyGraphQlException extends RuntimeException {
        public ShopifyGraphQlException(String message) {
            super(message);
        }

        public ShopifyGraphQlException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
