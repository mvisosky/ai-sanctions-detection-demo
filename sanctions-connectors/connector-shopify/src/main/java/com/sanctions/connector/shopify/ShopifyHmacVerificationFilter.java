package com.sanctions.connector.shopify;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Verifies Shopify webhook HMAC-SHA256 signatures over the exact raw request body bytes
 * using constant-time {@link MessageDigest#isEqual(byte[], byte[])} comparison.
 */
public class ShopifyHmacVerificationFilter extends OncePerRequestFilter {

    public static final String SHOPIFY_HMAC_HEADER = "X-Shopify-Hmac-Sha256";
    public static final String DEFAULT_WEBHOOK_PATH_PREFIX = "/webhooks/shopify/";

    private final String appSecret;
    private final String webhookPathPrefix;

    public ShopifyHmacVerificationFilter(String appSecret) {
        this(appSecret, DEFAULT_WEBHOOK_PATH_PREFIX);
    }

    public ShopifyHmacVerificationFilter(String appSecret, String webhookPathPrefix) {
        this.appSecret = appSecret == null ? "" : appSecret;
        this.webhookPathPrefix = (webhookPathPrefix == null || webhookPathPrefix.isBlank())
                ? DEFAULT_WEBHOOK_PATH_PREFIX
                : webhookPathPrefix;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path == null || !path.startsWith(webhookPathPrefix);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        CachedBodyHttpServletRequest wrapped = new CachedBodyHttpServletRequest(request);
        String providedHeader = wrapped.getHeader(SHOPIFY_HMAC_HEADER);

        if (providedHeader == null || providedHeader.isBlank() || appSecret.isBlank()) {
            rejectUnauthorized(response, "Missing Shopify HMAC signature or server secret");
            return;
        }

        byte[] rawBody = wrapped.getCachedBody();
        if (!verifyHmac(rawBody, providedHeader.trim(), appSecret)) {
            rejectUnauthorized(response, "Invalid Shopify HMAC-SHA256 signature");
            return;
        }

        filterChain.doFilter(wrapped, response);
    }

    public static boolean verifyHmac(byte[] rawBody, String providedBase64Hmac, String secret) {
        if (rawBody == null || providedBase64Hmac == null || providedBase64Hmac.isBlank()
                || secret == null || secret.isBlank()) {
            return false;
        }
        try {
            byte[] expectedDigest = computeHmacBytes(rawBody, secret);
            byte[] providedDigest = Base64.getDecoder().decode(providedBase64Hmac.trim());
            return MessageDigest.isEqual(expectedDigest, providedDigest);
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            return false;
        }
    }

    public static String computeBase64Hmac(byte[] rawBody, String secret) {
        try {
            return Base64.getEncoder().encodeToString(computeHmacBytes(rawBody, secret));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", e);
        }
    }

    private static byte[] computeHmacBytes(byte[] rawBody, String secret) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(rawBody);
    }

    private void rejectUnauthorized(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"error\":\"unauthorized\",\"message\":\"" + message + "\"}");
    }
}
