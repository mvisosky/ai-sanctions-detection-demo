package com.sanctions.triage.synthesis;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.stereotype.Component;

/**
 * Loads the immutable versioned system prompt from the classpath at startup and computes its
 * 64-character lowercase hex SHA-256 hash for auditability in {@code triage_agent_runs.system_prompt_sha256}.
 */
@Component
public class PromptRegistry {

    public static final String PROMPT_VERSION = "sanctions-triage-v1";
    public static final String PROMPT_RESOURCE_PATH = "/prompts/sanctions-triage-v1.txt";

    private final String systemPromptText;
    private final String systemPromptSha256;

    public PromptRegistry() {
        this(PROMPT_RESOURCE_PATH);
    }

    public PromptRegistry(String resourcePath) {
        this.systemPromptText = loadPromptText(resourcePath);
        this.systemPromptSha256 = computeSha256Hex(this.systemPromptText);
    }

    public String promptVersion() {
        return PROMPT_VERSION;
    }

    public String systemPromptText() {
        return systemPromptText;
    }

    public String systemPromptSha256() {
        return systemPromptSha256;
    }

    private static String loadPromptText(String resourcePath) {
        try (InputStream is = PromptRegistry.class.getResourceAsStream(resourcePath)) {
            if (is == null) {
                throw new IllegalStateException("Required system prompt resource not found on classpath: " + resourcePath);
            }
            String text = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            if (text.isBlank()) {
                throw new IllegalStateException("System prompt resource is blank: " + resourcePath);
            }
            return text;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load system prompt resource: " + resourcePath, e);
        }
    }

    private static String computeSha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable", e);
        }
    }
}
