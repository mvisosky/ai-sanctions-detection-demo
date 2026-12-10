package com.sanctions.persistence.security;

/**
 * Unchecked exception thrown when envelope encryption, decryption, DEK wrapping,
 * or tamper-verification fails.
 */
public class CryptoException extends RuntimeException {

    public CryptoException(String message) {
        super(message);
    }

    public CryptoException(String message, Throwable cause) {
        super(message, cause);
    }
}
