package org.arghyam.jalsoochak.telemetry.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.arghyam.jalsoochak.telemetry.channel.MeterRegister;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannel;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannelResolver;
import org.arghyam.jalsoochak.telemetry.channel.ReportingChannel;
import org.arghyam.jalsoochak.telemetry.dto.response.CreateReadingResponse;
import org.arghyam.jalsoochak.telemetry.dto.response.TelemetryErrorCode;
import org.arghyam.jalsoochak.telemetry.event.TelemetryEventPublisher;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryLatestFlowReadingRecord;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryOperator;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryOperatorWithSchema;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryTenantRepository;
import org.arghyam.jalsoochak.telemetry.repository.TenantConfigRepository;
import org.arghyam.jalsoochak.telemetry.service.capture.ManualReadingMaxValues;
import org.arghyam.jalsoochak.telemetry.service.capture.PduDayLimit;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard.Path;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard.ProposedReading;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard.Rejection;
import org.arghyam.jalsoochak.telemetry.service.capture.SubmittedValueCapture;
import org.arghyam.jalsoochak.telemetry.service.water.SupplyPlausibilityGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * READING-BELOW-PREVIOUS on the partner API's {@code PUT /readings}. The guard's own rules, meter
 * replacement included, are in {@code ReadingBelowPreviousGuardTest}; this pins what a correction asks it
 * and what the caller is told when it refuses.
 */
@ExtendWith(MockitoExtension.class)
class BfmReadingServiceCorrectionReadingBelowPreviousTest {

    private static final String SCHEMA = "tenant_test";
    private static final int TENANT_ID = 22;
    private static final long READING_ID = 99L;
    private static final long SCHEME_ID = 10L;
    private static final long OPERATOR_ID = 1L;
    private static final String CONTACT = "919999999999";
    private static final LocalDate READING_DATE = LocalDate.of(2026, 6, 22);
    private static final Rejection REJECTION = new Rejection(new BigDecimal("950.5"), new BigDecimal("1000"));

    @Mock
    private TelemetryTenantRepository repo;
    @Mock
    private TelemetryEventPublisher telemetryEventPublisher;
    @Mock
    private ReadingRepublisher readingRepublisher;
    @Mock
    private TenantConfigRepository tenantConfigRepository;
    @Mock
    private OperatorContextService operatorContextService;
    @Mock
    private ReadingChannelResolver readingChannelResolver;
    @Mock
    private SupplyPlausibilityGuard supplyPlausibilityGuard;
    @Mock
    private PduDayLimit pduDayLimit;
    @Mock
    private CalculationParametersSnapshotter calculationParametersSnapshotter;
    @Mock
    private ReadingBelowPreviousGuard readingBelowPreviousGuard;

    private BfmReadingService service;
    private final TelemetryOperator operator =
            new TelemetryOperator(OPERATOR_ID, TENANT_ID, "op", "op@example.com", CONTACT, null);

    @BeforeEach
    void setUp() {
        service = new BfmReadingService(
                repo,
                telemetryEventPublisher,
                readingRepublisher,
                tenantConfigRepository,
                new ObjectMapper(),
                operatorContextService,
                readingChannelResolver,
                new RolloverResolutionService(false, new ObjectMapper()),
                supplyPlausibilityGuard,
                null,
                new SubmittedValueCapture(mock(ManualReadingMaxValues.class)),
                pduDayLimit,
                calculationParametersSnapshotter,
                readingBelowPreviousGuard,
                null);
        lenient().when(repo.findSchemaNameByTenantId(TENANT_ID)).thenReturn(Optional.of(SCHEMA));
        lenient().when(repo.findOperatorById(SCHEMA, OPERATOR_ID)).thenReturn(Optional.of(operator));
    }

    @Test
    @DisplayName("a correction below the previous reading is refused without disclosing the previous reading, "
            + "and nothing is written")
    void belowPrevious_refusedWithoutDisclosingThePreviousReading() {
        correcting(row(ReadingChannel.BFM, "m3", "0", "1010", IngestionSource.NORMAL));
        when(readingBelowPreviousGuard.check(any())).thenReturn(Optional.of(REJECTION));

        CreateReadingResponse response = correct("950.5", null);

        assertThat(response.isSuccess()).isFalse();
        assertThat(response.getQualityStatus()).isEqualTo("REJECTED");
        assertThat(response.getErrorCode()).isEqualTo(TelemetryErrorCode.READING_BELOW_PREVIOUS);
        assertThat(response.getMessage()).isEqualTo("Reading cannot be less than previous confirmed reading.");
        assertThat(response.getLastConfirmedReading()).isNull();
        assertThat(response.getMeterReading()).isEqualByComparingTo("950.5");
        assertThat(response.getCorrelationId()).isEqualTo("corr-1");
        verify(supplyPlausibilityGuard, never()).assess(any(), any(), any(), any(), any(), any(), any(), any());
        verify(repo, never()).updateConfirmedReading(anyString(), anyLong(), any(), anyLong(), any(), any(), any());
        verify(repo, never()).applyQuarantineReason(anyString(), anyLong(), anyInt());
        verifyNoInteractions(readingRepublisher);
    }

    @Test
    @DisplayName("a correction is judged on the corrected row's day, scheme and ingestion source, in its stored "
            + "unit, and never against the row itself")
    void correlationIdPath_proposedReading() {
        correcting(row(ReadingChannel.BFM, "m3", "0", "1010", IngestionSource.OPERATOR_NOT_MAPPED));

        correct("950500", "L");

        assertThat(proposed())
                .usingRecursiveComparison()
                .withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .isEqualTo(ProposedReading.builder()
                        .schemaName(SCHEMA)
                        .tenantId(TENANT_ID)
                        .operatorId(OPERATOR_ID)
                        .schemeId(SCHEME_ID)
                        .channel(ReadingChannel.BFM)
                        .register(MeterRegister.STANDARD)
                        .readingDate(READING_DATE)
                        .value(new BigDecimal("950.5"))
                        .meterReplaced(false)
                        .ingestionSource(IngestionSource.OPERATOR_NOT_MAPPED)
                        .excludeReadingId(READING_ID)
                        .path(Path.API_CORRECTION)
                        .build());
    }

    @Test
    @DisplayName("a correction whose declared unit moves the row to the other register is judged on that register")
    void registerMovedByTheDeclaredUnit_judgedOnTheNewRegister() {
        correcting(row(ReadingChannel.ELM, "kV.A.h", "0", "5300", IngestionSource.NORMAL));

        correct("4821.5", "kWh");

        ProposedReading proposed = proposed();
        assertThat(proposed.channel()).isEqualTo(ReadingChannel.ELM);
        assertThat(proposed.register()).isEqualTo(MeterRegister.STANDARD);
    }

    @Test
    @DisplayName("the phone path judges the operator's latest reading, filed against that operator and tenant")
    void phonePath_judgesTheOperatorsLatestReading() {
        when(operatorContextService.resolveOperatorWithSchema(CONTACT, TENANT_ID))
                .thenReturn(new TelemetryOperatorWithSchema(SCHEMA, operator));
        when(repo.findLatestFlowReadingByOperator(SCHEMA, OPERATOR_ID))
                .thenReturn(Optional.of(row(ReadingChannel.BFM, "m3", "0", "1010", IngestionSource.NORMAL)));

        service.updateConfirmedReading(null, CONTACT, new BigDecimal("950.5"), null, TENANT_ID);

        ProposedReading proposed = proposed();
        assertThat(proposed.path()).isEqualTo(Path.API_CORRECTION);
        assertThat(proposed.operatorId()).isEqualTo(OPERATOR_ID);
        assertThat(proposed.tenantId()).isEqualTo(TENANT_ID);
        assertThat(proposed.excludeReadingId()).isEqualTo(READING_ID);
        assertThat(proposed.readingDate()).isEqualTo(READING_DATE);
    }

    @Test
    @DisplayName("a correction the guard lets through is written as before")
    void accepted_isWritten() {
        correcting(row(ReadingChannel.BFM, "m3", "0", "1010", IngestionSource.NORMAL));

        CreateReadingResponse response = correct("1020", null);

        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getErrorCode()).isNull();
        verify(repo).updateConfirmedReading(SCHEMA, READING_ID, new BigDecimal("1020"), OPERATOR_ID,
                RolloverResolutionService.SOURCE_MANUAL, "m3", ReportingChannel.API);
        verify(readingRepublisher).republish(SCHEMA, TENANT_ID, READING_ID);
    }

    @Test
    @DisplayName("a correction refused for its unit never reaches the guard, so no anomaly is filed for it")
    void refusedUnit_neverReachesTheGuard() {
        // Read from a photo of the kVAh register, so it can't be corrected in kWh.
        correcting(row(ReadingChannel.ELM, "kV.A.h", "5300", "5300", IngestionSource.NORMAL));

        CreateReadingResponse response = correct("4821.5", "kWh");

        assertThat(response.getErrorCode()).isEqualTo(TelemetryErrorCode.READING_UNIT_NOT_SUPPORTED);
        verifyNoInteractions(readingBelowPreviousGuard);
    }

    private void correcting(TelemetryLatestFlowReadingRecord row) {
        when(repo.findFlowReadingDetailsByCorrelationId(SCHEMA, "corr-1")).thenReturn(Optional.of(row));
    }

    private static TelemetryLatestFlowReadingRecord row(ReadingChannel channel, String storedUnit,
                                                        String extractedValue, String storedValue,
                                                        int ingestionSource) {
        return new TelemetryLatestFlowReadingRecord(READING_ID, SCHEME_ID, OPERATOR_ID, "corr-1",
                new BigDecimal(extractedValue), new BigDecimal(storedValue), "", READING_DATE,
                READING_DATE.atTime(9, 30), channel.getCode(), storedUnit, 0, ingestionSource, null);
    }

    private CreateReadingResponse correct(String value, String unit) {
        return service.updateConfirmedReading("corr-1", null, new BigDecimal(value), unit, TENANT_ID);
    }

    private ProposedReading proposed() {
        ArgumentCaptor<ProposedReading> proposed = ArgumentCaptor.forClass(ProposedReading.class);
        verify(readingBelowPreviousGuard).check(proposed.capture());
        return proposed.getValue();
    }
}
