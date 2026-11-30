package org.arghyam.jalsoochak.telemetry.service.capture;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.arghyam.jalsoochak.telemetry.repository.TenantConfigRepository;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousPolicy.Mode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReadingBelowPreviousPolicyTest {

    private static final int TENANT_ID = 7;

    @Mock
    private TenantConfigRepository tenantConfigRepository;

    private ReadingBelowPreviousPolicy policy;

    @BeforeEach
    void setUp() {
        policy = new ReadingBelowPreviousPolicy(tenantConfigRepository, new ObjectMapper());
        lenient().when(tenantConfigRepository.findConfigValue(anyInt(), anyString())).thenReturn(Optional.empty());
    }

    private void tenantConfig(String json) {
        when(tenantConfigRepository.findConfigValue(TENANT_ID, ReadingBelowPreviousPolicy.TENANT_KEY))
                .thenReturn(Optional.of(json));
    }

    private void systemConfig(String json) {
        lenient().when(tenantConfigRepository.findConfigValue(0, ReadingBelowPreviousPolicy.SYSTEM_KEY))
                .thenReturn(Optional.of(json));
    }

    @Test
    @DisplayName("nothing configured means OFF, so a tenant that never set it is unaffected")
    void nothingConfigured() {
        assertThat(policy.modeFor(TENANT_ID)).isEqualTo(Mode.OFF);
    }

    @Test
    @DisplayName("the tenant's mode is used")
    void tenantValue() {
        tenantConfig("{\"value\":\"AUDIT\"}");

        assertThat(policy.modeFor(TENANT_ID)).isEqualTo(Mode.AUDIT);
    }

    @Test
    @DisplayName("the system mode applies when the tenant has none")
    void systemValue() {
        systemConfig("{\"value\":\"ENFORCE\"}");

        assertThat(policy.modeFor(TENANT_ID)).isEqualTo(Mode.ENFORCE);
    }

    @Test
    @DisplayName("the tenant's mode wins over the system's, OFF included")
    void tenantWinsOverSystem() {
        tenantConfig("{\"value\":\"OFF\"}");
        systemConfig("{\"value\":\"ENFORCE\"}");

        assertThat(policy.modeFor(TENANT_ID)).isEqualTo(Mode.OFF);
    }

    @Test
    @DisplayName("a mode is read in any case, with surrounding spaces")
    void anyCase() {
        tenantConfig("{\"value\":\" enforce \"}");

        assertThat(policy.modeFor(TENANT_ID)).isEqualTo(Mode.ENFORCE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "{}", "{\"value\":null}", "{\"value\":\"ON\"}", "{\"value\":1}",
            "{\"value\":\"\"}", "[\"AUDIT\"]"})
    @DisplayName("an unusable tenant value means OFF, not the system mode, so a broken config can't start rejecting")
    void unusableTenantValueMeansOff(String json) {
        tenantConfig(json);
        systemConfig("{\"value\":\"ENFORCE\"}");

        assertThat(policy.modeFor(TENANT_ID)).isEqualTo(Mode.OFF);
    }

    @Test
    @DisplayName("an unusable system value means OFF")
    void unusableSystemValueMeansOff() {
        systemConfig("{\"value\":\"STRICT\"}");

        assertThat(policy.modeFor(TENANT_ID)).isEqualTo(Mode.OFF);
    }

    @Test
    @DisplayName("a failed read of the tenant value means OFF rather than a failed submission")
    void tenantReadFailureMeansOff() {
        when(tenantConfigRepository.findConfigValue(TENANT_ID, ReadingBelowPreviousPolicy.TENANT_KEY))
                .thenThrow(new DataAccessResourceFailureException("down"));
        systemConfig("{\"value\":\"ENFORCE\"}");

        assertThat(policy.modeFor(TENANT_ID)).isEqualTo(Mode.OFF);
        verify(tenantConfigRepository, never()).findConfigValue(0, ReadingBelowPreviousPolicy.SYSTEM_KEY);
    }

    @Test
    @DisplayName("a failed read of the system value means OFF")
    void systemReadFailureMeansOff() {
        when(tenantConfigRepository.findConfigValue(0, ReadingBelowPreviousPolicy.SYSTEM_KEY))
                .thenThrow(new DataAccessResourceFailureException("down"));

        assertThat(policy.modeFor(TENANT_ID)).isEqualTo(Mode.OFF);
    }

    @Test
    @DisplayName("with no tenant only the system mode is read")
    void noTenant() {
        systemConfig("{\"value\":\"AUDIT\"}");

        assertThat(policy.modeFor(null)).isEqualTo(Mode.AUDIT);
    }
}
