package com.sanctions.api.auth;

import com.sanctions.domain.identity.AuthenticatedPrincipal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/**
 * Issues and verifies cryptographically random opaque session tokens (for Passwordless Magic Links
 * and Self-Signup BFF sessions) and computes SHA-256 digests for magic links &amp; M2M API keys.
 */
@Service
public class SessionTokenService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private final Map<String, ActiveSession> sessions = new ConcurrentHashMap<>();

    public String issueSession(AuthenticatedPrincipal principal, long ttlHours) {
        String token = "sg_sess_" + randomUrlSafeToken(32);
        Instant expiresAt = Instant.now().plus(ttlHours, ChronoUnit.HOURS);
        sessions.put(sha256Hex(token), new ActiveSession(principal, expiresAt));
        return token;
    }

    public Optional<AuthenticatedPrincipal> resolveSession(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        String hash = sha256Hex(rawToken.trim());
        ActiveSession session = sessions.get(hash);
        if (session == null) {
            return Optional.empty();
        }
        if (session.expiresAt().isBefore(Instant.now())) {
            sessions.remove(hash);
            return Optional.empty();
        }
        return Optional.of(session.principal());
    }

    public void revokeSession(String rawToken) {
        if (rawToken != null && !rawToken.isBlank()) {
            sessions.remove(sha256Hex(rawToken.trim()));
        }
    }

    public String generateRandomToken(int byteLength) {
        return randomUrlSafeToken(byteLength);
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String randomUrlSafeToken(int numBytes) {
        byte[] bytes = new byte[numBytes];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private record ActiveSession(AuthenticatedPrincipal principal, Instant expiresAt) {}
}
