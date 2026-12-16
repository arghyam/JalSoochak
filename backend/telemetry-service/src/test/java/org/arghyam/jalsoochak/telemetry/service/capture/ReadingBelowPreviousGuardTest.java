package org.arghyam.jalsoochak.telemetry.service.capture;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.arghyam.jalsoochak.telemetry.channel.MeterRegister;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannel;
import org.arghyam.jalsoochak.telemetry.event.TelemetryEventPublisher;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryConfirmedReadingSnapshot;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryTenantRepository;
import org.arghyam.jalsoochak.telemetry.repository.TenantAnomalyRecord;
import org.arghyam.jalsoochak.telemetry.service.AnomalyConstants;
import org.arghyam.jalsoochak.telemetry.service.IngestionSource;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard.Path;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard.ProposedReading;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard.Rejection;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousPolicy.Mode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReadingBelowPreviousGuardTest {

    private static final String SCHEMA = "tenant_as";
    private static final int TENANT_ID = 7;
    private static final long OPERATOR_ID = 11L;
    private static final long SCHEME_ID = 22L;
    private static final LocalDate READING_DATE = LocalDate.of(2026, 11, 30);
    private static final LocalDateTime BASELINE_CREATED_AT = LocalDateTime.of(2026, 11, 29, 9, 0);
    private static final LocalDateTime BASELINE_READING_AT = LocalDateTime.of(2026, 11, 29, 7, 30);
    private static final BigDecimal BASELINE = new BigDecimal("1000");

    @Mock
    private ReadingBelowPreviousPolicy policy;
    @Mock
    private TelemetryTenantRepository telemetryTenantRepository;
    @Mock
    private TelemetryEventPublisher telemetryEventPublisher;

    private MeterRegistry meterRegistry;
    private ReadingBelowPreviousGuard guard;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        guard = new ReadingBelowPreviousGuard(policy, telemetryTenantRepository, telemetryEventPublisher, meterRegistry);
    }

    private static ProposedReading.ProposedReadingBuilder reading(String value) {
        return ProposedReading.builder()
                .schemaName(SCHEMA)
                .tenantId(TENANT_ID)
                .operatorId(OPERATOR_ID)
                .schemeId(SCHEME_ID)
                .channel(ReadingChannel.BFM)
                .register(MeterRegister.STANDARD)
                .readingDate(READING_DATE)
                .value(new BigDecimal(value))
                .path(Path.WHATSAPP_PHOTO);
    }

    private void mode(Mode mode) {
        when(policy.modeFor(TENANT_ID)).thenReturn(mode);
    }

    private void baseline(BigDecimal value) {
        when(telemetryTenantRepository.findLatestConfirmedReadingSnapshotBeforeDate(
                SCHEMA, SCHEME_ID, ReadingChannel.BFM, MeterRegister.STANDARD, READING_DATE, null))
                .thenReturn(Optional.of(new TelemetryConfirmedReadingSnapshot(
                        value, BASELINE_CREATED_AT, BASELINE_READING_AT)));
    }

    private double count(String mode, String outcome) {
        Counter counter = meterRegistry.find(ReadingBelowPreviousGuard.METRIC)
                .tags("mode", mode, "channel", "BFM", "path", "whatsapp_photo", "outcome", outcome)
                .counter();
        return counter == null ? 0 : counter.count();
    }

    private void verifyNoAnomaly() {
        verify(telemetryTenantRepository, never()).createTenantAnomalyRecord(anyString(), any());
        verifyNoInteractions(telemetryEventPublisher);
    }

    @Nested
    @DisplayName("not checked")
    class NotChecked {

        @Test
        @DisplayName("OFF reads no baseline, records nothing and counts nothing")
        void off_readsNothing() {
            mode(Mode.OFF);

            assertThat(guard.check(reading("1").build())).isEmpty();

            verifyNoInteractions(telemetryTenantRepository, telemetryEventPublisher);
            assertThat(meterRegistry.getMeters()).isEmpty();
        }

        @ParameterizedTest
        @EnumSource(value = ReadingChannel.class, names = {"PDU", "IOT", "MAN"})
        @DisplayName("a channel that isn't a running total isn't checked, nor its mode read")
        void nonCumulativeChannel_isNotChecked(ReadingChannel channel) {
            assertThat(guard.check(reading("1").channel(channel).build())).isEmpty();

            verifyNoInteractions(policy, telemetryTenantRepository, telemetryEventPublisher);
            assertThat(meterRegistry.getMeters()).isEmpty();
        }

        @Test
        @DisplayName("a meter-replacement reading starts a new baseline, so it is skipped")
        void meterReplaced_isSkipped() {
            mode(Mode.ENFORCE);

            assertThat(guard.check(reading("1").meterReplaced(true).build())).isEmpty();

            verifyNoInteractions(telemetryTenantRepository, telemetryEventPublisher);
            assertThat(count("ENFORCE", "skipped")).isEqualTo(1);
        }

        @ParameterizedTest
        @ValueSource(ints = {IngestionSource.UNKNOWN_SCHEME, IngestionSource.UNKNOWN_OPERATOR,
                IngestionSource.OPERATOR_NOT_MAPPED, IngestionSource.PHONE_ABSENT})
        @DisplayName("a lenient-ingestion submission is skipped: its placeholder scheme mixes unrelated readings")
        void lenientIngestion_isSkipped(int ingestionSource) {
            mode(Mode.ENFORCE);

            assertThat(guard.check(reading("1").ingestionSource(ingestionSource).build())).isEmpty();

            verifyNoInteractions(telemetryTenantRepository, telemetryEventPublisher);
            assertThat(count("ENFORCE", "skipped")).isEqualTo(1);
        }

        @Test
        @DisplayName("a reading with no value is skipped")
        void noValue_isSkipped() {
            mode(Mode.ENFORCE);

            assertThat(guard.check(reading("1").value(null).build())).isEmpty();

            verifyNoInteractions(telemetryTenantRepository, telemetryEventPublisher);
            assertThat(count("ENFORCE", "skipped")).isEqualTo(1);
        }

        @Test
        @DisplayName("a scheme with no earlier reading passes")
        void noBaseline_passes() {
            mode(Mode.ENFORCE);
            when(telemetryTenantRepository.findLatestConfirmedReadingSnapshotBeforeDate(
                    SCHEMA, SCHEME_ID, ReadingChannel.BFM, MeterRegister.STANDARD, READING_DATE, null))
                    .thenReturn(Optional.empty());

            assertThat(guard.check(reading("1").build())).isEmpty();

            verifyNoAnomaly();
            assertThat(count("ENFORCE", "no_baseline")).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("checked")
    class Checked {

        @ParameterizedTest
        @ValueSource(strings = {"1000", "1000.000", "1000.5", "5000"})
        @DisplayName("an equal or higher reading passes: an equal one is a day with no supply")
        void equalOrHigher_passes(String value) {
            mode(Mode.ENFORCE);
            baseline(BASELINE);

            assertThat(guard.check(reading(value).build())).isEmpty();

            verifyNoAnomaly();
            verify(telemetryTenantRepository, never()).existsMeterReplacementAfter(any(), any(), any(), any(), any());
            assertThat(count("ENFORCE", "accepted")).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource(value = Mode.class, names = {"AUDIT", "ENFORCE"})
        @DisplayName("a lower reading after a meter replacement is skipped: its baseline is the old meter's")
        void lowerReadingAfterMeterReplacement_isSkipped(Mode mode) {
            mode(mode);
            baseline(BASELINE);
            when(telemetryTenantRepository.existsMeterReplacementAfter(
                    SCHEMA, SCHEME_ID, ReadingChannel.BFM, BASELINE_READING_AT, READING_DATE))
                    .thenReturn(true);

            assertThat(guard.check(reading("5").build())).isEmpty();

            verifyNoAnomaly();
            assertThat(count(mode.name(), "skipped")).isEqualTo(1);
            assertThat(count(mode.name(), "would_reject")).isZero();
            assertThat(count(mode.name(), "rejected")).isZero();
        }

        @Test
        @DisplayName("AUDIT lets a lower reading through, counted, with no anomaly so dashboards don't move")
        void audit_lowerReading_passesAndIsCounted() {
            mode(Mode.AUDIT);
            baseline(BASELINE);

            assertThat(guard.check(reading("999.99").build())).isEmpty();

            verifyNoAnomaly();
            assertThat(count("AUDIT", "would_reject")).isEqualTo(1);
        }

        @Test
        @DisplayName("ENFORCE rejects a lower reading and records a READING_LESS_THAN_PREVIOUS anomaly with no row")
        void enforce_lowerReading_isRejectedAndRecorded() {
            mode(Mode.ENFORCE);
            baseline(BASELINE);

            Optional<Rejection> rejection = guard.check(reading("950")
                    .aiReading(new BigDecimal("951"))
                    .aiConfidencePercentage(new BigDecimal("87.5"))
                    .build());

            assertThat(rejection).contains(new Rejection(new BigDecimal("950"), BASELINE));
            ArgumentCaptor<TenantAnomalyRecord> anomaly = ArgumentCaptor.forClass(TenantAnomalyRecord.class);
            verify(telemetryTenantRepository).createTenantAnomalyRecord(eq(SCHEMA), anomaly.capture());
            assertThat(anomaly.getValue()).isEqualTo(TenantAnomalyRecord.builder()
                    .userId(OPERATOR_ID)
                    .schemeId(SCHEME_ID)
                    .type(AnomalyConstants.TYPE_READING_LESS_THAN_PREVIOUS)
                    .reason(AnomalyConstants.REASON_READING_LESS_THAN_PREVIOUS)
                    .status(AnomalyConstants.STATUS_OPEN)
                    .aiReading(new BigDecimal("951"))
                    .aiConfidencePercentage(new BigDecimal("87.5"))
                    .overriddenReading(new BigDecimal("950"))
                    .retries(0)
                    .previousReading(BASELINE)
                    .previousReadingDate(BASELINE_CREATED_AT)
                    .flowReadingId(null)
                    .build());
            verify(telemetryEventPublisher).publishAnomalyRecorded(
                    eq(TENANT_ID),
                    eq(AnomalyConstants.TYPE_READING_LESS_THAN_PREVIOUS),
                    eq(OPERATOR_ID),
                    eq(SCHEME_ID),
                    eq(new BigDecimal("951")),
                    eq(new BigDecimal("87.5")),
                    eq(new BigDecimal("950")),
                    eq(0),
                    eq(BASELINE),
                    eq(BASELINE_CREATED_AT),
                    eq(0),
                    eq(AnomalyConstants.REASON_READING_LESS_THAN_PREVIOUS),
                    eq(AnomalyConstants.STATUS_OPEN),
                    anyString(),
                    isNull(),
                    any());
            assertThat(count("ENFORCE", "rejected")).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource(Path.class)
        @DisplayName("a refused correction files its own reason, so analytics doesn't count it as a submission")
        void enforce_reasonTellsCorrectionsFromSubmissions(Path path) {
            mode(Mode.ENFORCE);
            baseline(BASELINE);
            String expected = path == Path.API_CORRECTION || path == Path.WHATSAPP_UPDATE_PREVIOUS
                    ? AnomalyConstants.REASON_READING_LESS_THAN_PREVIOUS_CORRECTION_REJECTED
                    : AnomalyConstants.REASON_READING_LESS_THAN_PREVIOUS;

            guard.check(reading("950").path(path).build());

            ArgumentCaptor<TenantAnomalyRecord> anomaly = ArgumentCaptor.forClass(TenantAnomalyRecord.class);
            verify(telemetryTenantRepository).createTenantAnomalyRecord(eq(SCHEMA), anomaly.capture());
            assertThat(anomaly.getValue().reason()).isEqualTo(expected);
            verify(telemetryEventPublisher).publishAnomalyRecorded(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(expected), any(), any(), any(), any());
        }

        @Test
        @DisplayName("the baseline is the last reading before the day on the same register, less the corrected row")
        void baselineLookup_usesRegisterDayAndExcludedRow() {
            mode(Mode.ENFORCE);
            when(telemetryTenantRepository.findLatestConfirmedReadingSnapshotBeforeDate(
                    SCHEMA, SCHEME_ID, ReadingChannel.ELM, MeterRegister.APPARENT_ENERGY, READING_DATE, 99L))
                    .thenReturn(Optional.of(new TelemetryConfirmedReadingSnapshot(
                            BASELINE, BASELINE_CREATED_AT, BASELINE_CREATED_AT)));

            Optional<Rejection> rejection = guard.check(reading("10")
                    .channel(ReadingChannel.ELM)
                    .register(MeterRegister.APPARENT_ENERGY)
                    .excludeReadingId(99L)
                    .path(Path.API_CORRECTION)
                    .build());

            assertThat(rejection).isPresent();
            assertThat(meterRegistry.find(ReadingBelowPreviousGuard.METRIC)
                    .tags("mode", "ENFORCE", "channel", "ELM", "path", "api_correction", "outcome", "rejected")
                    .counter().count()).isEqualTo(1);
        }

        @Test
        @DisplayName("a reading with no register is read on the standard one")
        void noRegister_readsStandard() {
            mode(Mode.ENFORCE);
            baseline(BASELINE);

            assertThat(guard.check(reading("1").register(null).build())).isPresent();
        }

        @Test
        @DisplayName("a reading recorded as NORMAL ingestion is checked")
        void normalIngestion_isChecked() {
            mode(Mode.ENFORCE);
            baseline(BASELINE);

            assertThat(guard.check(reading("1").ingestionSource(IngestionSource.NORMAL).build())).isPresent();
        }
    }
}
