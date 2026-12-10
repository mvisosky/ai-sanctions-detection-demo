package com.sanctions.domain.spi;

/**
 * Pluggable KMS SPI for envelope encryption (AES-256-GCM DEK wrapping).
 * Swap LocalDevKeyManagementAdapter with AWS KMS / Azure Key Vault / GCP KMS via Spring profile.
 */
public interface KeyManagementPort {
    String providerName();
    String currentKeyVersion();
    byte[] wrapDek(byte[] plainDek);
    byte[] unwrapDek(String keyVersion, byte[] wrappedDek);
}
