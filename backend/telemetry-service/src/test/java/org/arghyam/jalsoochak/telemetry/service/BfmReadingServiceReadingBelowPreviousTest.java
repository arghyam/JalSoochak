package org.arghyam.jalsoochak.telemetry.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.arghyam.jalsoochak.telemetry.channel.MeterRegister;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannel;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannelResolver;
import org.arghyam.jalsoochak.telemetry.channel.ReportingChannel;
import org.arghyam.jalsoochak.telemetry.config.SupplyPlausibilityProperties;
import org.arghyam.jalsoochak.telemetry.dto.requests.CreateReadingRequest;
import org.arghyam.jalsoochak.telemetry.dto.response.CreateReadingResponse;
import org.arghyam.jalsoochak.telemetry.dto.response.OcrReadingResult;
import org.arghyam.jalsoochak.telemetry.dto.response.TelemetryErrorCode;
import org.arghyam.jalsoochak.telemetry.event.TelemetryEventPublisher;
import org.arghyam.jalsoochak.telemetry.repository.FlowReadingVersion;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryConfirmedReadingSnapshot;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryOperator;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryTenantRepository;
import org.arghyam.jalsoochak.telemetry.repository.TenantConfigRepository;
import org.arghyam.jalsoochak.telemetry.service.capture.ImageReadingCapture;
import org.arghyam.jalsoochak.telemetry.service.capture.ManualReadingMaxValues;
import org.arghyam.jalsoochak.telemetry.service.capture.PduDayLimit;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard.Path;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard.ProposedReading;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard.Rejection;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousPolicy;
import org.arghyam.jalsoochak.telemetry.service.capture.SubmittedValueCapture;
import org.arghyam.jalsoochak.telemetry.service.water.SupplyPlausibilityFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * READING-BELOW-PREVIOUS on {@link BfmReadingService#createReading}, shared by the WhatsApp photo path
 * and the partner API's {@code POST /readings}. The guard's own rules are in
 * {@code ReadingBelowPreviousGuardTest}; this pins what the service asks it and what it does with a
 * rejection.
 */
@ExtendWith(MockitoExtension.class)
class BfmReadingServiceReadingBelowPreviousTest {

    private static final String SCHEMA = "tenant_test";
    private static final long SCHEME_ID = 10L;
    private static final long OPERATOR_ID = 1L;
    private static final int TENANT_ID = 1;
    private static final String CONTACT = "919999999999";
    private static final String IMAGE_URL = "https://img.example.com/a.jpg";
    private static final LocalDateTime READING_TIME = LocalDateTime.of(2026, 11, 30, 8, 15);
    private static final Rejection REJECTION = new Rejection(new BigDecimal("950.50"), new BigDecimal("1000.000"));

    @Mock
    private TelemetryTenantRepository repo;
    @Mock
    private TelemetryEventPublisher telemetryEventPublisher;
    @Mock
    private TenantConfigRepository tenantConfigRepository;
    @Mock
    private OperatorContextService operatorContextService;
    @Mock
    private ReadingChannelResolver readingChannelResolver;
    @Mock
    private MeterReadingExtractor defaultOcrExtractor;
    @Mock
    private OcrProviderResolver ocrProviderResolver;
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
        service = serviceWith(readingBelowPreviousGuard);
        lenient().when(readingChannelResolver.resolve(any(), any(), any())).thenReturn(ReadingChannel.BFM);
        when(repo.existsSchemeById(SCHEMA, SCHEME_ID)).thenReturn(true);
        when(repo.findOperatorById(SCHEMA, OPERATOR_ID)).thenReturn(Optional.of(operator));
        lenient().when(repo.isOperatorMappedToScheme(SCHEMA, OPERATOR_ID, SCHEME_ID)).thenReturn(true);
    }

    private BfmReadingService serviceWith(ReadingBelowPreviousGuard guard) {
        return new BfmReadingService(
                repo,
                telemetryEventPublisher,
                null,
                tenantConfigRepository,
                new ObjectMapper(),
                operatorContextService,
                readingChannelResolver,
                new RolloverResolutionService(true, new ObjectMapper()),
                SupplyPlausibilityFixtures.guard(
                        SupplyPlausibilityProperties.Mode.AUDIT, repo, tenantConfigRepository),
                new ImageReadingCapture(
                        repo,
                        telemetryEventPublisher,
                        null,
                        ocrProviderResolver,
                        OcrFixtures.registryWithBfmDefault(defaultOcrExtractor)),
                new SubmittedValueCapture(mock(ManualReadingMaxValues.class)),
                pduDayLimit,
                calculationParametersSnapshotter,
                guard,
                null);
    }

    @Test
    @DisplayName("a WhatsApp photo below the previous reading is refused with both values, and nothing is stored")
    void whatsAppPhoto_rejected_namesBothValuesAndStoresNothing() {
        ocrReads("950.5");
        when(readingBelowPreviousGuard.check(any())).thenReturn(Optional.of(REJECTION));

        CreateReadingResponse response = service.createReading(photo().build(), SCHEMA, operator, CONTACT, false);

        assertThat(response.isSuccess()).isFalse();
        assertThat(response.getQualityStatus()).isEqualTo("REJECTED");
        assertThat(response.getErrorCode()).isEqualTo(TelemetryErrorCode.READING_BELOW_PREVIOUS);
        // The exact wording ConversationLocalizationService recognises and translates.
        assertThat(response.getMessage()).isEqualTo("Reading cannot be less than previous confirmed reading. "
                + "Submitted reading: 950.5. Previous reading: 1000.");
        assertThat(response.getMeterReading()).isEqualByComparingTo("950.5");
        assertThat(response.getLastConfirmedReading()).isEqualByComparingTo("1000");
        assertThat(response.getQualityConfidence()).isEqualByComparingTo("0.95");
        verifyNothingStored();
    }

    @Test
    @DisplayName("an API submission below the previous reading is refused without disclosing either value")
    void apiSubmission_rejected_disclosesNoPreviousReading() {
        when(readingBelowPreviousGuard.check(any())).thenReturn(Optional.of(REJECTION));

        CreateReadingResponse response = service.createReading(asserted("950.5").build(),
                SCHEMA, operator, CONTACT, false);

        assertThat(response.isSuccess()).isFalse();
        assertThat(response.getQualityStatus()).isEqualTo("REJECTED");
        assertThat(response.getErrorCode()).isEqualTo(TelemetryErrorCode.READING_BELOW_PREVIOUS);
        assertThat(response.getMessage()).isEqualTo("Reading cannot be less than previous confirmed reading.");
        assertThat(response.getLastConfirmedReading()).isNull();
        assertThat(response.getMeterReading()).isNull();
        verifyNothingStored();
    }

    @Test
    @DisplayName("a submission that names no channel it came through is told no values either")
    void unknownReportingChannel_rejected_disclosesNoPreviousReading() {
        when(readingBelowPreviousGuard.check(any())).thenReturn(Optional.of(REJECTION));

        CreateReadingResponse response = service.createReading(asserted("950.5").reportedVia(null).build(),
                SCHEMA, operator, CONTACT, false);

        assertThat(response.getMessage()).isEqualTo("Reading cannot be less than previous confirmed reading.");
        assertThat(response.getLastConfirmedReading()).isNull();
        assertThat(response.getMeterReading()).isNull();
    }

    @Test
    @DisplayName("a WhatsApp photo is judged on its day, channel and register, with OCR's pick and confidence")
    void whatsAppPhoto_proposedReading() {
        ocrReads("950.5");
        stubPhotoPersistence();

        service.createReading(photo().meterChangeReason("METER_REPLACED").build(), SCHEMA, operator, CONTACT, true);

        assertThat(proposed()).isEqualTo(ProposedReading.builder()
                .schemaName(SCHEMA)
                .tenantId(TENANT_ID)
                .operatorId(OPERATOR_ID)
                .schemeId(SCHEME_ID)
                .channel(ReadingChannel.BFM)
                .register(MeterRegister.STANDARD)
                .readingDate(READING_TIME.toLocalDate())
                .value(new BigDecimal("950.5"))
                .meterReplaced(true)
                .path(Path.WHATSAPP_PHOTO)
                .aiReading(new BigDecimal("950.5"))
                .aiConfidencePercentage(new BigDecimal("0.95"))
                .build());
    }

    @Test
    @DisplayName("an API submission is tagged as one, with no OCR pick")
    void apiSubmission_proposedReading() {
        stubTrackedPersistence();

        service.createReading(asserted("950.5").build(), SCHEMA, operator, CONTACT, false);

        ProposedReading proposed = proposed();
        assertThat(proposed.path()).isEqualTo(Path.API_SUBMISSION);
        assertThat(proposed.value()).isEqualByComparingTo("950.5");
        assertThat(proposed.aiReading()).isNull();
        assertThat(proposed.meterReplaced()).isFalse();
    }

    /**
     * Through the real guard: how a submission's scheme or operator was resolved doesn't exempt it, so
     * leaving out the phone, or naming an operator not mapped to the scheme, can't get a lower reading in.
     */
    @ParameterizedTest
    @ValueSource(ints = {
            IngestionSource.PHONE_ABSENT,
            IngestionSource.PHONE_ABSENT | IngestionSource.UNKNOWN_OPERATOR,
            IngestionSource.OPERATOR_NOT_MAPPED,
            IngestionSource.UNKNOWN_OPERATOR,
            IngestionSource.UNKNOWN_SCHEME})
    @DisplayName("a lenient-ingestion API submission below the previous reading is refused like any other")
    void lenientApiSubmission_isChecked(int ingestionSource) {
        ReadingBelowPreviousPolicy policy = mock(ReadingBelowPreviousPolicy.class);
        when(policy.modeFor(TENANT_ID)).thenReturn(ReadingBelowPreviousPolicy.Mode.ENFORCE);
        when(repo.findLatestConfirmedReadingSnapshotBeforeDate(SCHEMA, SCHEME_ID, ReadingChannel.BFM,
                MeterRegister.STANDARD, READING_TIME.toLocalDate(), null))
                .thenReturn(Optional.of(new TelemetryConfirmedReadingSnapshot(new BigDecimal("1000"),
                        READING_TIME.minusDays(1), READING_TIME.minusDays(1))));
        BfmReadingService enforcing = serviceWith(
                new ReadingBelowPreviousGuard(policy, repo, telemetryEventPublisher, new SimpleMeterRegistry()));

        CreateReadingResponse response = enforcing.createReading(
                asserted("950.5").ingestionSource(ingestionSource).build(), SCHEMA, operator, CONTACT, false);

        assertThat(response.isSuccess()).isFalse();
        assertThat(response.getErrorCode()).isEqualTo(TelemetryErrorCode.READING_BELOW_PREVIOUS);
        verify(repo).createTenantAnomalyRecord(eq(SCHEMA), any());
        verify(repo, never()).persistFlowReadingWithTracking(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a reading the guard lets through is stored as before")
    void accepted_isStored() {
        stubTrackedPersistence();

        CreateReadingResponse response = service.createReading(asserted("1200").build(),
                SCHEMA, operator, CONTACT, false);

        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getErrorCode()).isNull();
        verify(repo).persistFlowReadingWithTracking(eq(SCHEMA), isNull(), eq(SCHEME_ID), eq(OPERATOR_ID),
                any(LocalDateTime.class), any(), eq(new BigDecimal("1200")), anyString(), any(), any(), any(),
                anyInt(), any(), any(), any(), any(), any(), any(), any(), eq(ReportingChannel.API));
    }

    private void ocrReads(String value) {
        when(defaultOcrExtractor.extractReading(anyString(), isNull())).thenReturn(OcrReadingResult.builder()
                .adjustedReading(new BigDecimal(value))
                .qualityConfidence(new BigDecimal("0.95"))
                .qualityStatus("CONFIRMED")
                .build());
    }

    private static CreateReadingRequest.CreateReadingRequestBuilder photo() {
        return CreateReadingRequest.builder()
                .schemeId(SCHEME_ID)
                .operatorId(OPERATOR_ID)
                .readingUrl(IMAGE_URL)
                .readingTime(READING_TIME)
                .reportedVia(ReportingChannel.WHATSAPP);
    }

    private static CreateReadingRequest.CreateReadingRequestBuilder asserted(String value) {
        return CreateReadingRequest.builder()
                .schemeId(SCHEME_ID)
                .operatorId(OPERATOR_ID)
                .readingValue(new BigDecimal(value))
                .externallyAsserted(true)
                .readingTime(READING_TIME)
                .reportedVia(ReportingChannel.API);
    }

    private ProposedReading proposed() {
        ArgumentCaptor<ProposedReading> proposed = ArgumentCaptor.forClass(ProposedReading.class);
        verify(readingBelowPreviousGuard).check(proposed.capture());
        return proposed.getValue();
    }

    private void stubPhotoPersistence() {
        when(repo.findLatestPlaceholderFlowReadingIdForDate(eq(SCHEMA), eq(SCHEME_ID), eq(OPERATOR_ID),
                any(LocalDate.class))).thenReturn(Optional.empty());
        when(repo.createFlowReading(anyString(), anyLong(), anyLong(), any(LocalDateTime.class),
                any(BigDecimal.class), any(BigDecimal.class), anyString(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new FlowReadingVersion(99L, null));
    }

    private void stubTrackedPersistence() {
        when(repo.findLatestPlaceholderFlowReadingIdForDate(eq(SCHEMA), eq(SCHEME_ID), eq(OPERATOR_ID),
                any(LocalDate.class))).thenReturn(Optional.empty());
        when(repo.persistFlowReadingWithTracking(anyString(), any(), anyLong(), anyLong(),
                any(LocalDateTime.class), any(BigDecimal.class), any(BigDecimal.class), anyString(), any(),
                any(), any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new FlowReadingVersion(99L, null));
    }

    /** The guard has recorded the anomaly; the service writes no row and publishes nothing. */
    private void verifyNothingStored() {
        verify(repo, never()).findLatestPlaceholderFlowReadingIdForDate(any(), any(), any(), any());
        verify(repo, never()).createFlowReading(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any());
        verify(repo, never()).persistFlowReadingWithTracking(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(repo, never()).createTenantAnomalyRecord(anyString(), any());
        verifyNoInteractions(telemetryEventPublisher);
    }
}
