package com.sanctions.persistence.security;

import com.sanctions.domain.spi.KeyManagementPort;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Local development and test implementation of {@link KeyManagementPort} using AES-256-GCM
 * key wrapping with an in-process master key ring.
 *
 * <p>Deactivated automatically when the {@code cloud-kms} Spring profile is enabled so
 * AWS KMS, Azure Key Vault, or GCP Cloud KMS adapters can take over seamlessly.
 */
@Component
@Profile("!cloud-kms")
public class LocalDevKeyManagementAdapter implements KeyManagementPort {

    private static final Logger log = LoggerFactory.getLogger(LocalDevKeyManagementAdapter.class);
    private static final String PROVIDER_NAME = "local-dev-kms";
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_IV_LENGTH_BYTES = 12;
    private static final int GCM_TAG_LENGTH_BITS = 128;
    private static final int AES_256_KEY_BYTES = 32;
    private static final String DEFAULT_DEV_SEED = "sanctions-platform-local-dev-kek-v1-do-not-use-in-prod";

    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, SecretKey> keyRing;
    private final String currentKeyVersion;

    @Autowired
    public LocalDevKeyManagementAdapter(
            @Value("${sanctions.crypto.local-master-key-base64:}") String masterKeyBase64,
            @Value("${sanctions.crypto.local-key-version:local-v1}") String currentKeyVersion
    ) {
        if (currentKeyVersion == null || currentKeyVersion.isBlank()) {
            throw new IllegalArgumentException("local-key-version must not be blank");
        }
        SecretKey masterKey = resolveMasterKey(masterKeyBase64);
        this.currentKeyVersion = currentKeyVersion.trim();
        this.keyRing = Map.of(this.currentKeyVersion, masterKey);
    }

    /**
     * Programmatic constructor supporting multi-version key rings (e.g., key rotation tests).
     */
    public LocalDevKeyManagementAdapter(String currentKeyVersion, Map<String, byte[]> rawKeyRing) {
        Objects.requireNonNull(currentKeyVersion, "currentKeyVersion must not be null");
        Objects.requireNonNull(rawKeyRing, "rawKeyRing must not be null");
        if (!rawKeyRing.containsKey(currentKeyVersion)) {
            throw new IllegalArgumentException("rawKeyRing must contain currentKeyVersion: " + currentKeyVersion);
        }
        Map<String, SecretKey> built = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : rawKeyRing.entrySet()) {
            byte[] keyBytes = entry.getValue();
            if (keyBytes == null || keyBytes.length != AES_256_KEY_BYTES) {
                throw new IllegalArgumentException(
                        "Master key for version '" + entry.getKey() + "' must be exactly 32 bytes (AES-256)");
            }
            built.put(entry.getKey(), new SecretKeySpec(keyBytes.clone(), "AES"));
        }
        this.currentKeyVersion = currentKeyVersion;
        this.keyRing = Collections.unmodifiableMap(built);
    }

    @Override
    public String providerName() {
        return PROVIDER_NAME;
    }

    @Override
    public String currentKeyVersion() {
        return currentKeyVersion;
    }

    @Override
    public byte[] wrapDek(byte[] plainDek) {
        if (plainDek == null || plainDek.length == 0) {
            throw new CryptoException("Plaintext DEK must not be null or empty");
        }
        SecretKey kek = keyRing.get(currentKeyVersion);
        if (kek == null) {
            throw new CryptoException("Active KEK version not found: " + currentKeyVersion);
        }
        try {
            byte[] iv = new byte[GCM_IV_LENGTH_BYTES];
            secureRandom.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, kek, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
            cipher.updateAAD(currentKeyVersion.getBytes(StandardCharsets.UTF_8));
            byte[] encryptedDek = cipher.doFinal(plainDek);

            return ByteBuffer.allocate(iv.length + encryptedDek.length)
                    .put(iv)
                    .put(encryptedDek)
                    .array();
        } catch (GeneralSecurityException e) {
            throw new CryptoException("Failed to wrap DEK with local dev KEK version " + currentKeyVersion, e);
        }
    }

    @Override
    public byte[] unwrapDek(String keyVersion, byte[] wrappedDek) {
        if (keyVersion == null || keyVersion.isBlank()) {
            throw new CryptoException("keyVersion must not be blank");
        }
        if (wrappedDek == null || wrappedDek.length <= GCM_IV_LENGTH_BYTES + (GCM_TAG_LENGTH_BITS / 8)) {
            throw new CryptoException("Wrapped DEK payload is truncated or malformed");
        }
        SecretKey kek = keyRing.get(keyVersion);
        if (kek == null) {
            throw new CryptoException("Unknown KEK keyVersion: " + keyVersion);
        }
        try {
            ByteBuffer buffer = ByteBuffer.wrap(wrappedDek);
            byte[] iv = new byte[GCM_IV_LENGTH_BYTES];
            buffer.get(iv);
            byte[] ciphertext = new byte[buffer.remaining()];
            buffer.get(ciphertext);

            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, kek, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
            cipher.updateAAD(keyVersion.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(ciphertext);
        } catch (GeneralSecurityException e) {
            throw new CryptoException("Failed to unwrap DEK (tampered ciphertext or wrong key version: " + keyVersion + ")", e);
        }
    }

    private SecretKey resolveMasterKey(String masterKeyBase64) {
        if (masterKeyBase64 == null || masterKeyBase64.isBlank()) {
            log.warn("Using deterministic local-dev KMS master key. Configure sanctions.crypto.local-master-key-base64 or enable cloud-kms profile for production.");
            try {
                byte[] derived = MessageDigest.getInstance("SHA-256")
                        .digest(DEFAULT_DEV_SEED.getBytes(StandardCharsets.UTF_8));
                return new SecretKeySpec(derived, "AES");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
        }
        byte[] decoded = Base64.getDecoder().decode(masterKeyBase64.trim());
        if (decoded.length != AES_256_KEY_BYTES) {
            throw new IllegalArgumentException(
                    "sanctions.crypto.local-master-key-base64 must decode to 32 bytes (AES-256), got " + decoded.length);
        }
        return new SecretKeySpec(decoded, "AES");
    }
}
