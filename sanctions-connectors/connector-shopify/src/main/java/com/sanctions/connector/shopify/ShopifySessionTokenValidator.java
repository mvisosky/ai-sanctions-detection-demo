package com.sanctions.connector.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Validates Shopify App Bridge v4 HS256 Session Token JWTs ({@code dest}, {@code aud}, {@code exp}, {@code nbf})
 * using constant-time HMAC-SHA256 verification and extracts the canonical shop domain.
 */
public class ShopifySessionTokenValidator {

    private static final long DEFAULT_CLOCK_SKEW_SECONDS = 30L;

    private final String apiKey;
    private final String apiSecret;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final long clockSkewSeconds;

    public ShopifySessionTokenValidator(String apiKey, String apiSecret, ObjectMapper objectMapper) {
        this(apiKey, apiSecret, objectMapper, Clock.systemUTC(), DEFAULT_CLOCK_SKEW_SECONDS);
    }

    public ShopifySessionTokenValidator(String apiKey,
                                        String apiSecret,
                                        ObjectMapper objectMapper,
                                        Clock clock,
                                        long clockSkewSeconds) {
        this.apiKey = apiKey == null ? "" : apiKey;
        this.apiSecret = apiSecret == null ? "" : apiSecret;
        this.objectMapper = objectMapper;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.clockSkewSeconds = Math.max(0L, clockSkewSeconds);
    }

    public ShopifySessionClaims validate(String jwt) {
        if (jwt == null || jwt.isBlank()) {
            throw new InvalidShopifySessionTokenException("Session token is missing");
        }
        String token = jwt.startsWith("Bearer ") ? jwt.substring(7).trim() : jwt.trim();
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            throw new InvalidShopifySessionTokenException("Malformed JWT: expected 3 segments");
        }

        try {
            byte[] headerBytes = Base64.getUrlDecoder().decode(parts[0]);
            byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
            byte[] providedSig = Base64.getUrlDecoder().decode(parts[2]);

            JsonNode header = objectMapper.readTree(headerBytes);
            String alg = header.path("alg").asText("");
            if (!"HS256".equals(alg)) {
                throw new InvalidShopifySessionTokenException("Unsupported JWT alg: " + alg);
            }

            if (apiSecret.isBlank()) {
                throw new InvalidShopifySessionTokenException("Shopify API secret is not configured");
            }

            String signingInput = parts[0] + "." + parts[1];
            byte[] expectedSig = computeHs256(signingInput, apiSecret);
            if (!MessageDigest.isEqual(expectedSig, providedSig)) {
                throw new InvalidShopifySessionTokenException("Invalid JWT signature");
            }

            JsonNode claims = objectMapper.readTree(payloadBytes);
            long nowEpoch = Instant.now(clock).getEpochSecond();

            if (!claims.hasNonNull("exp")) {
                throw new InvalidShopifySessionTokenException("Missing exp claim");
            }
            long exp = claims.get("exp").asLong();
            if (exp + clockSkewSeconds <= nowEpoch) {
                throw new InvalidShopifySessionTokenException("Session token has expired");
            }

            if (claims.hasNonNull("nbf")) {
                long nbf = claims.get("nbf").asLong();
                if (nbf - clockSkewSeconds > nowEpoch) {
                    throw new InvalidShopifySessionTokenException("Session token is not yet valid");
                }
            }

            String aud = claims.path("aud").asText("");
            if (aud.isBlank() || (!apiKey.isBlank() && !MessageDigest.isEqual(
                    apiKey.getBytes(StandardCharsets.UTF_8), aud.getBytes(StandardCharsets.UTF_8)))) {
                throw new InvalidShopifySessionTokenException("Invalid aud claim");
            }

            String dest = claims.path("dest").asText("");
            String shopDomain = extractShopDomain(dest);

            String iss = claims.path("iss").asText("");
            if (!iss.isBlank() && !iss.startsWith(dest)) {
                throw new InvalidShopifySessionTokenException("iss claim does not match dest shop");
            }

            return new ShopifySessionClaims(
                    shopDomain,
                    dest,
                    iss,
                    claims.path("sub").asText(""),
                    aud,
                    claims.path("jti").asText(""),
                    Instant.ofEpochSecond(exp),
                    claims.hasNonNull("iat") ? Instant.ofEpochSecond(claims.get("iat").asLong()) : null
            );
        } catch (InvalidShopifySessionTokenException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidShopifySessionTokenException("Failed to validate Shopify session token", e);
        }
    }

    public static String extractShopDomain(String dest) {
        if (dest == null || dest.isBlank()) {
            throw new InvalidShopifySessionTokenException("Missing dest claim");
        }
        URI uri = URI.create(dest.trim());
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new InvalidShopifySessionTokenException("Invalid dest URI: " + dest);
        }
        String normalized = host.toLowerCase();
        if (!normalized.endsWith(".myshopify.com") && !normalized.contains(".")) {
            throw new InvalidShopifySessionTokenException("Invalid shop domain in dest: " + dest);
        }
        return normalized;
    }

    public static byte[] computeHs256(String signingInput, String secret) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
    }

    public record ShopifySessionClaims(
            String shopDomain,
            String dest,
            String iss,
            String sub,
            String aud,
            String jti,
            Instant expiresAt,
            Instant issuedAt
    ) {}

    public static class InvalidShopifySessionTokenException extends RuntimeException {
        public InvalidShopifySessionTokenException(String message) {
            super(message);
        }

        public InvalidShopifySessionTokenException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
