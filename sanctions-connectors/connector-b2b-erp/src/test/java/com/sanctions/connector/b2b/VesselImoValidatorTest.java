package com.sanctions.connector.b2b;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanctions.connector.b2b.VesselImoValidator.ImoValidationResult;
import org.junit.jupiter.api.Test;

class VesselImoValidatorTest {

    @Test
    void validatesKnownValidImoChecksum() {
        // 9*7 + 0*6 + 7*5 + 4*4 + 7*3 + 2*2 = 63 + 0 + 35 + 16 + 21 + 4 = 139 -> 139 % 10 == 9
        ImoValidationResult result = VesselImoValidator.validate("IMO 9074729");
        assertThat(result.valid()).isTrue();
        assertThat(result.normalizedImo()).isEqualTo("IMO 9074729");
        assertThat(VesselImoValidator.isValid("9074729")).isTrue();
    }

    @Test
    void rejectsInvalidChecksumDigit() {
        ImoValidationResult result = VesselImoValidator.validate("IMO 9074728");
        assertThat(result.valid()).isFalse();
        assertThat(result.errorReason()).contains("checksum mismatch");
    }

    @Test
    void rejectsWrongLengthOrNonDigits() {
        assertThat(VesselImoValidator.isValid("123456")).isFalse();
        assertThat(VesselImoValidator.isValid("12345678")).isFalse();
        assertThat(VesselImoValidator.isValid("IMO 907472X")).isFalse();
        assertThat(VesselImoValidator.isValid("")).isFalse();
        assertThat(VesselImoValidator.isValid(null)).isFalse();
    }
}
