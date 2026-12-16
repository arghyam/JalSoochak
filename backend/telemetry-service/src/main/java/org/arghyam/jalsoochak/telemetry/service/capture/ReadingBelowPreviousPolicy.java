package org.arghyam.jalsoochak.telemetry.service.capture;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.arghyam.jalsoochak.telemetry.repository.TenantConfigRepository;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Optional;

/**
 * What {@link ReadingBelowPreviousGuard} does with a cumulative reading lower than the scheme's last
 * confirmed one. Configured as {@code {"value":"AUDIT"}}: the tenant's
 * {@code TENANT_READING_BELOW_PREVIOUS_CHECK} first, then the system's {@code READING_BELOW_PREVIOUS_CHECK}
 * (tenant 0), then {@link Mode#OFF}. tenant-service validates both on write.
 *
 * <p>A value that can't be read or names no mode is logged and means OFF, without falling back to the
 * system's: a broken config must not start rejecting every operator's readings.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReadingBelowPreviousPolicy {

    static final String TENANT_KEY = "TENANT_READING_BELOW_PREVIOUS_CHECK";
    static final String SYSTEM_KEY = "READING_BELOW_PREVIOUS_CHECK";
    private static final int SYSTEM_TENANT_ID = 0;

    /** Mirrors tenant-service's {@code ReadingBelowPreviousCheckMode}. */
    public enum Mode {
        /** Not checked, and nothing is read. */
        OFF,
        /** A lower reading is logged and counted, then accepted. */
        AUDIT,
        /** A lower reading is rejected and recorded as an anomaly. */
        ENFORCE
    }

    private final TenantConfigRepository tenantConfigRepository;
    private final ObjectMapper objectMapper;

    /** @param tenantId null reads the system value only */
    public Mode modeFor(Integer tenantId) {
        Optional<Mode> tenantMode = tenantId == null ? Optional.empty() : read(tenantId, TENANT_KEY);
        return tenantMode.or(() -> read(SYSTEM_TENANT_ID, SYSTEM_KEY)).orElse(Mode.OFF);
    }

    /** Empty when {@code key} is unset; OFF, logged, when it is set but unusable. */
    private Optional<Mode> read(int tenantId, String key) {
        String raw;
        try {
            Optional<String> value = tenantConfigRepository.findConfigValue(tenantId, key);
            raw = value == null ? null : value.orElse(null);
        } catch (RuntimeException e) {
            log.warn("Could not read {} [tenantId={}], so the check is off: {}", key, tenantId, e.getMessage());
            return Optional.of(Mode.OFF);
        }
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            String mode = objectMapper.readTree(raw).path("value").asText("");
            return Optional.of(Mode.valueOf(mode.trim().toUpperCase(Locale.ROOT)));
        } catch (JsonProcessingException | IllegalArgumentException e) {
            log.warn("Ignoring invalid {} [tenantId={}], so the check is off", key, tenantId);
            return Optional.of(Mode.OFF);
        }
    }
}
