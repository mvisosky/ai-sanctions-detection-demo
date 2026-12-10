package com.sanctions.persistence.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.compliance.PcdEnvelope;
import com.sanctions.domain.spi.KeyManagementPort;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Service;

/**
 * AES-256-GCM envelope encryption service for Personal/Customer Data (PCD) payloads
 * and tenant OAuth/OIDC secrets. Generates a fresh 256-bit DEK and 96-bit IV per envelope,
 * binds provider and key version via GCM AAD, and wraps the DEK through {@link KeyManagementPort}.
 */
@Service
public class EnvelopeCryptoService {

    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int DEK_LENGTH_BYTES = 32;
    private static final int GCM_IV_LENGTH_BYTES = 12;
    private static final int GCM_TAG_LENGTH_BITS = 128;

    private final KeyManagementPort keyManagementPort;
    private final ObjectMapper objectMapper;
    private final SecureRandom secureRandom = new SecureRandom();

    public EnvelopeCryptoService(KeyManagementPort keyManagementPort, ObjectMapper objectMapper) {
        this.keyManagementPort = Objects.requireNonNull(keyManagementPort, "keyManagementPort must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public PcdEnvelope encryptToEnvelope(String plaintext) {
        Objects.requireNonNull(plaintext, "plaintext must not be null");
        return encryptBytesToEnvelope(plaintext.getBytes(StandardCharsets.UTF_8));
    }

    public PcdEnvelope encryptBytesToEnvelope(byte[] plaintextBytes) {
        Objects.requireNonNull(plaintextBytes, "plaintextBytes must not be null");

        byte[] dekBytes = new byte[DEK_LENGTH_BYTES];
        byte[] iv = new byte[GCM_IV_LENGTH_BYTES];
        secureRandom.nextBytes(dekBytes);
        secureRandom.nextBytes(iv);

        String provider = keyManagementPort.providerName();
        String keyVersion = keyManagementPort.currentKeyVersion();

        try {
            SecretKeySpec dekSpec = new SecretKeySpec(dekBytes, "AES");
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, dekSpec, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
            cipher.updateAAD(buildAad(provider, keyVersion));
            byte[] ciphertext = cipher.doFinal(plaintextBytes);

            byte[] wrappedDek = keyManagementPort.wrapDek(dekBytes);

            Base64.Encoder encoder = Base64.getEncoder();
            return new PcdEnvelope(
                    provider,
                    keyVersion,
                    encoder.encodeToString(wrappedDek),
                    encoder.encodeToString(iv),
                    encoder.encodeToString(ciphertext)
            );
        } catch (GeneralSecurityException e) {
            throw new CryptoException("Failed to encrypt payload into PCD envelope", e);
        } finally {
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    public String decryptFromEnvelope(PcdEnvelope envelope) {
        return new String(decryptBytesFromEnvelope(envelope), StandardCharsets.UTF_8);
    }

    public byte[] decryptBytesFromEnvelope(PcdEnvelope envelope) {
        Objects.requireNonNull(envelope, "envelope must not be null");
        validateEnvelopeFields(envelope);

        Base64.Decoder decoder = Base64.getDecoder();
        byte[] wrappedDek;
        byte[] iv;
        byte[] ciphertext;
        try {
            wrappedDek = decoder.decode(envelope.wrappedDekBase64());
            iv = decoder.decode(envelope.ivBase64());
            ciphertext = decoder.decode(envelope.ciphertextBase64());
        } catch (IllegalArgumentException e) {
            throw new CryptoException("Malformed Base64 in PCD envelope", e);
        }

        if (iv.length != GCM_IV_LENGTH_BYTES) {
            throw new CryptoException("Invalid GCM IV length in PCD envelope: expected 12 bytes, got " + iv.length);
        }

        byte[] dekBytes = keyManagementPort.unwrapDek(envelope.keyVersion(), wrappedDek);
        try {
            SecretKeySpec dekSpec = new SecretKeySpec(dekBytes, "AES");
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, dekSpec, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
            cipher.updateAAD(buildAad(envelope.kmsProvider(), envelope.keyVersion()));
            return cipher.doFinal(ciphertext);
        } catch (GeneralSecurityException e) {
            throw new CryptoException("PCD envelope decryption failed (tampered ciphertext, IV, or metadata)", e);
        } finally {
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    public String encryptToEnvelopeJson(String plaintext) {
        PcdEnvelope envelope = encryptToEnvelope(plaintext);
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            throw new CryptoException("Failed to serialize PCD envelope to JSON", e);
        }
    }

    public String decryptFromEnvelopeJson(String envelopeJson) {
        Objects.requireNonNull(envelopeJson, "envelopeJson must not be null");
        try {
            PcdEnvelope envelope = objectMapper.readValue(envelopeJson, PcdEnvelope.class);
            return decryptFromEnvelope(envelope);
        } catch (JsonProcessingException e) {
            throw new CryptoException("Failed to deserialize PCD envelope JSON", e);
        }
    }

    private static void validateEnvelopeFields(PcdEnvelope envelope) {
        if (isBlank(envelope.kmsProvider())
                || isBlank(envelope.keyVersion())
                || isBlank(envelope.wrappedDekBase64())
                || isBlank(envelope.ivBase64())
                || isBlank(envelope.ciphertextBase64())) {
            throw new CryptoException("PCD envelope contains missing or blank required fields");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static byte[] buildAad(String provider, String keyVersion) {
        return (provider + ":" + keyVersion).getBytes(StandardCharsets.UTF_8);
    }
}
