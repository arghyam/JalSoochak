package org.arghyam.jalsoochak.tenant.enums;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

import org.arghyam.jalsoochak.tenant.exception.InvalidConfigValueException;

/**
 * What telemetry-service does with a cumulative meter reading lower than the scheme's last confirmed
 * one. Set by the {@code TENANT_READING_BELOW_PREVIOUS_CHECK} and {@code READING_BELOW_PREVIOUS_CHECK}
 * config values, stored by name, e.g. {@code {"value":"AUDIT"}}.
 */
public enum ReadingBelowPreviousCheckMode {

    /** The reading is accepted unchecked. */
    OFF,

    /** The reading is accepted, and telemetry-service logs and counts it. */
    AUDIT,

    /** The reading is rejected and recorded as a READING_LESS_THAN_PREVIOUS anomaly. */
    ENFORCE;

    /**
     * Accepts the mode in any case, so {@code "audit"} reads as {@link #AUDIT} and is stored as
     * {@code "AUDIT"}.
     *
     * @throws InvalidConfigValueException if the value is missing or names no mode
     */
    public static ReadingBelowPreviousCheckMode fromValue(String value) {
        if (value != null) {
            String normalised = value.trim().toUpperCase(Locale.ROOT);
            for (ReadingBelowPreviousCheckMode mode : values()) {
                if (mode.name().equals(normalised)) {
                    return mode;
                }
            }
        }
        throw new InvalidConfigValueException("Unsupported reading-below-previous check mode '" + value
                + "'. Supported modes: "
                + Arrays.stream(values()).map(Enum::name).collect(Collectors.joining(", ")));
    }
}
