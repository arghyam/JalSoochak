package org.arghyam.jalsoochak.tenant.enums;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.arghyam.jalsoochak.tenant.exception.InvalidConfigValueException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("ReadingBelowPreviousCheckMode")
class ReadingBelowPreviousCheckModeTest {

    @Test
    @DisplayName("has exactly OFF, AUDIT and ENFORCE, the values telemetry-service understands")
    void values_areOffAuditEnforce() {
        assertThat(ReadingBelowPreviousCheckMode.values()).containsExactly(
                ReadingBelowPreviousCheckMode.OFF,
                ReadingBelowPreviousCheckMode.AUDIT,
                ReadingBelowPreviousCheckMode.ENFORCE);
    }

    @ParameterizedTest
    @CsvSource({"OFF,OFF", "audit,AUDIT", "' Enforce ',ENFORCE"})
    @DisplayName("fromValue accepts a mode in any case, with surrounding spaces")
    void fromValue_acceptsAnyCase(String value, ReadingBelowPreviousCheckMode expected) {
        assertThat(ReadingBelowPreviousCheckMode.fromValue(value)).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  ", "ON", "TRUE", "warn"})
    @DisplayName("fromValue rejects a missing or unknown mode and names the allowed ones")
    void fromValue_rejectsUnknownMode(String value) {
        assertThatThrownBy(() -> ReadingBelowPreviousCheckMode.fromValue(value))
                .isInstanceOf(InvalidConfigValueException.class)
                .hasMessageContaining("OFF, AUDIT, ENFORCE");
    }
}
