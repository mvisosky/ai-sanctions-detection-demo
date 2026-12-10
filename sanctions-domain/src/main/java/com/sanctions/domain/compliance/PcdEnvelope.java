package com.sanctions.domain.compliance;

public record PcdEnvelope(
        String kmsProvider,
        String keyVersion,
        String wrappedDekBase64,
        String ivBase64,
        String ciphertextBase64
) {}
