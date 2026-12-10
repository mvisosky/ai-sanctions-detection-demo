package com.sanctions.connector.b2b;

/**
 * Validates International Maritime Organization (IMO) 7-digit vessel numbers using the standard
 * weighted checksum: {@code sum(d_i * (7 - i)) mod 10 == d_7} (for 1-indexed digits {@code i = 1..6}).
 */
public final class VesselImoValidator {

    private VesselImoValidator() {}

    public static boolean isValid(String rawImo) {
        return validate(rawImo).valid();
    }

    public static ImoValidationResult validate(String rawImo) {
        if (rawImo == null || rawImo.isBlank()) {
            return new ImoValidationResult(false, null, "IMO number is blank");
        }
        String normalized = rawImo.trim().toUpperCase();
        if (normalized.startsWith("IMO")) {
            normalized = normalized.substring(3).trim();
        }
        normalized = normalized.replaceAll("[\\s\\-:]", "");

        if (normalized.length() != 7) {
            return new ImoValidationResult(false, normalized, "IMO number must contain exactly 7 digits");
        }

        int sum = 0;
        for (int i = 0; i < 6; i++) {
            char ch = normalized.charAt(i);
            if (ch < '0' || ch > '9') {
                return new ImoValidationResult(false, normalized, "IMO number must contain only digits");
            }
            int digit = ch - '0';
            int weight = 7 - i; // 7, 6, 5, 4, 3, 2
            sum += digit * weight;
        }

        char checkChar = normalized.charAt(6);
        if (checkChar < '0' || checkChar > '9') {
            return new ImoValidationResult(false, normalized, "IMO check digit must be numeric");
        }
        int expectedCheckDigit = sum % 10;
        int actualCheckDigit = checkChar - '0';

        if (expectedCheckDigit != actualCheckDigit) {
            return new ImoValidationResult(
                    false,
                    normalized,
                    "IMO checksum mismatch: expected " + expectedCheckDigit + " but found " + actualCheckDigit
            );
        }

        return new ImoValidationResult(true, "IMO " + normalized, null);
    }

    public record ImoValidationResult(
            boolean valid,
            String normalizedImo,
            String errorReason
    ) {}
}
