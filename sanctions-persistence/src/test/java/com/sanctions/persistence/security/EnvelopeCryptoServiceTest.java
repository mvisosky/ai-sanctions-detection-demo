package com.sanctions.persistence.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.compliance.PcdEnvelope;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EnvelopeCryptoServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SecureRandom secureRandom = new SecureRandom();

    @Test
    void encryptAndDecryptRoundTripWithDefaultLocalDevKey() {
        LocalDevKeyManagementAdapter kms = new LocalDevKeyManagementAdapter("", "local-v1");
        EnvelopeCryptoService crypto = new EnvelopeCryptoService(kms, objectMapper);

        String payload = """
                {"partyName":"Ivan Petrov","shippingCountry":"DE","email":"ivan@example.com"}
                """;

        PcdEnvelope envelope = crypto.encryptToEnvelope(payload);
        assertThat(envelope.kmsProvider()).isEqualTo("local-dev-kms");
        assertThat(envelope.keyVersion()).isEqualTo("local-v1");
        assertThat(envelope.ciphertextBase64()).doesNotContain("Ivan Petrov");

        String decrypted = crypto.decryptFromEnvelope(envelope);
        assertThat(decrypted).isEqualTo(payload);

        String envelopeJson = crypto.encryptToEnvelopeJson(payload);
        assertThat(envelopeJson).doesNotContain("Ivan Petrov");
        assertThat(crypto.decryptFromEnvelopeJson(envelopeJson)).isEqualTo(payload);
    }

    @Test
    void encryptingIdenticalPlaintextUsesFreshDekAndIv() {
        LocalDevKeyManagementAdapter kms = new LocalDevKeyManagementAdapter("", "local-v1");
        EnvelopeCryptoService crypto = new EnvelopeCryptoService(kms, objectMapper);

        PcdEnvelope first = crypto.encryptToEnvelope("same-sensitive-value");
        PcdEnvelope second = crypto.encryptToEnvelope("same-sensitive-value");

        assertThat(first.ivBase64()).isNotEqualTo(second.ivBase64());
        assertThat(first.wrappedDekBase64()).isNotEqualTo(second.wrappedDekBase64());
        assertThat(first.ciphertextBase64()).isNotEqualTo(second.ciphertextBase64());
        assertThat(crypto.decryptFromEnvelope(first)).isEqualTo("same-sensitive-value");
        assertThat(crypto.decryptFromEnvelope(second)).isEqualTo("same-sensitive-value");
    }

    @Test
    void keyRotationRoundTripDecryptsOldAndNewVersions() {
        byte[] keyV1 = randomKey32();
        byte[] keyV2 = randomKey32();

        LocalDevKeyManagementAdapter kmsV1 = new LocalDevKeyManagementAdapter("local-v1", Map.of("local-v1", keyV1));
        EnvelopeCryptoService cryptoV1 = new EnvelopeCryptoService(kmsV1, objectMapper);
        PcdEnvelope envelopeV1 = cryptoV1.encryptToEnvelope("legacy-customer-record");
        assertThat(envelopeV1.keyVersion()).isEqualTo("local-v1");

        Map<String, byte[]> rotatedRing = new LinkedHashMap<>();
        rotatedRing.put("local-v1", keyV1);
        rotatedRing.put("local-v2", keyV2);
        LocalDevKeyManagementAdapter kmsV2 = new LocalDevKeyManagementAdapter("local-v2", rotatedRing);
        EnvelopeCryptoService cryptoV2 = new EnvelopeCryptoService(kmsV2, objectMapper);

        assertThat(cryptoV2.decryptFromEnvelope(envelopeV1)).isEqualTo("legacy-customer-record");

        PcdEnvelope envelopeV2 = cryptoV2.encryptToEnvelope("new-customer-record");
        assertThat(envelopeV2.keyVersion()).isEqualTo("local-v2");
        assertThat(cryptoV2.decryptFromEnvelope(envelopeV2)).isEqualTo("new-customer-record");
    }

    @Test
    void rejectsTamperedCiphertextIvWrappedDekAndMetadata() {
        byte[] key = randomKey32();
        LocalDevKeyManagementAdapter kms = new LocalDevKeyManagementAdapter(
                Base64.getEncoder().encodeToString(key), "local-v1");
        EnvelopeCryptoService crypto = new EnvelopeCryptoService(kms, objectMapper);

        PcdEnvelope valid = crypto.encryptToEnvelope("top-secret-order-payload");

        PcdEnvelope tamperedCiphertext = new PcdEnvelope(
                valid.kmsProvider(),
                valid.keyVersion(),
                valid.wrappedDekBase64(),
                valid.ivBase64(),
                flipLastByte(valid.ciphertextBase64())
        );
        assertThatThrownBy(() -> crypto.decryptFromEnvelope(tamperedCiphertext))
                .isInstanceOf(CryptoException.class);

        PcdEnvelope tamperedIv = new PcdEnvelope(
                valid.kmsProvider(),
                valid.keyVersion(),
                valid.wrappedDekBase64(),
                flipLastByte(valid.ivBase64()),
                valid.ciphertextBase64()
        );
        assertThatThrownBy(() -> crypto.decryptFromEnvelope(tamperedIv))
                .isInstanceOf(CryptoException.class);

        PcdEnvelope tamperedWrappedDek = new PcdEnvelope(
                valid.kmsProvider(),
                valid.keyVersion(),
                flipLastByte(valid.wrappedDekBase64()),
                valid.ivBase64(),
                valid.ciphertextBase64()
        );
        assertThatThrownBy(() -> crypto.decryptFromEnvelope(tamperedWrappedDek))
                .isInstanceOf(CryptoException.class);

        PcdEnvelope tamperedProviderAad = new PcdEnvelope(
                "forged-kms-provider",
                valid.keyVersion(),
                valid.wrappedDekBase64(),
                valid.ivBase64(),
                valid.ciphertextBase64()
        );
        assertThatThrownBy(() -> crypto.decryptFromEnvelope(tamperedProviderAad))
                .isInstanceOf(CryptoException.class);

        PcdEnvelope unknownVersion = new PcdEnvelope(
                valid.kmsProvider(),
                "local-v999",
                valid.wrappedDekBase64(),
                valid.ivBase64(),
                valid.ciphertextBase64()
        );
        assertThatThrownBy(() -> crypto.decryptFromEnvelope(unknownVersion))
                .isInstanceOf(CryptoException.class)
                .hasMessageContaining("Unknown KEK keyVersion");
    }

    @Test
    void rejectsInvalidMasterKeyLength() {
        String shortKeyBase64 = Base64.getEncoder().encodeToString(new byte[16]);
        assertThatThrownBy(() -> new LocalDevKeyManagementAdapter(shortKeyBase64, "local-v1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32 bytes");
    }

    private byte[] randomKey32() {
        byte[] key = new byte[32];
        secureRandom.nextBytes(key);
        return key;
    }

    private static String flipLastByte(String base64) {
        byte[] bytes = Base64.getDecoder().decode(base64);
        bytes[bytes.length - 1] ^= 0x01;
        return Base64.getEncoder().encodeToString(bytes);
    }
}
