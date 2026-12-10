package com.sanctions.connector.shopify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.connector.shopify.ShopifySessionTokenValidator.InvalidShopifySessionTokenException;
import com.sanctions.connector.shopify.ShopifySessionTokenValidator.ShopifySessionClaims;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ShopifySessionTokenValidatorTest {

    private static final String API_KEY = "shopify_app_client_id_123";
    private static final String API_SECRET = "shopify_app_client_secret_xyz";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant FIXED_NOW = Instant.parse("2026-12-10T12:00:00Z");

    private final ShopifySessionTokenValidator validator = new ShopifySessionTokenValidator(
            API_KEY, API_SECRET, MAPPER, Clock.fixed(FIXED_NOW, ZoneOffset.UTC), 30L);

    @Test
    void validatesValidAppBridgeHs256TokenAndExtractsShopDomain() throws Exception {
        String token = buildJwt(Map.of(
                "iss", "https://acme-store.myshopify.com/admin",
                "dest", "https://acme-store.myshopify.com",
                "aud", API_KEY,
                "sub", "42",
                "exp", FIXED_NOW.plusSeconds(60).getEpochSecond(),
                "nbf", FIXED_NOW.minusSeconds(5).getEpochSecond(),
                "iat", FIXED_NOW.minusSeconds(5).getEpochSecond(),
                "jti", "jwt-id-1"
        ), API_SECRET);

        ShopifySessionClaims claims = validator.validate("Bearer " + token);

        assertThat(claims.shopDomain()).isEqualTo("acme-store.myshopify.com");
        assertThat(claims.aud()).isEqualTo(API_KEY);
        assertThat(claims.sub()).isEqualTo("42");
    }

    @Test
    void rejectsExpiredToken() throws Exception {
        String token = buildJwt(Map.of(
                "dest", "https://acme-store.myshopify.com",
                "aud", API_KEY,
                "exp", FIXED_NOW.minusSeconds(120).getEpochSecond()
        ), API_SECRET);

        assertThatThrownBy(() -> validator.validate(token))
                .isInstanceOf(InvalidShopifySessionTokenException.class)
                .hasMessageContaining("expired");
    }

    @Test
    void rejectsWrongSignature() throws Exception {
        String token = buildJwt(Map.of(
                "dest", "https://acme-store.myshopify.com",
                "aud", API_KEY,
                "exp", FIXED_NOW.plusSeconds(60).getEpochSecond()
        ), "wrong_secret");

        assertThatThrownBy(() -> validator.validate(token))
                .isInstanceOf(InvalidShopifySessionTokenException.class)
                .hasMessageContaining("signature");
    }

    @Test
    void rejectsMismatchedAudience() throws Exception {
        String token = buildJwt(Map.of(
                "dest", "https://acme-store.myshopify.com",
                "aud", "other_app_key",
                "exp", FIXED_NOW.plusSeconds(60).getEpochSecond()
        ), API_SECRET);

        assertThatThrownBy(() -> validator.validate(token))
                .isInstanceOf(InvalidShopifySessionTokenException.class)
                .hasMessageContaining("aud");
    }

    private static String buildJwt(Map<String, Object> payload, String secret) throws Exception {
        String headerJson = MAPPER.writeValueAsString(Map.of("alg", "HS256", "typ", "JWT"));
        String payloadJson = MAPPER.writeValueAsString(payload);
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        String signingInput = enc.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8))
                + "."
                + enc.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        byte[] sig = ShopifySessionTokenValidator.computeHs256(signingInput, secret);
        return signingInput + "." + enc.encodeToString(sig);
    }
}
