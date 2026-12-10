package org.arghyam.jalsoochak.telemetry.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.arghyam.jalsoochak.telemetry.channel.MeterRegister;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannel;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannelResolver;
import org.arghyam.jalsoochak.telemetry.channel.ReportingChannel;
import org.arghyam.jalsoochak.telemetry.config.TenantContext;
import org.arghyam.jalsoochak.telemetry.dto.requests.CreateReadingRequest;
import org.arghyam.jalsoochak.telemetry.dto.response.CreateReadingResponse;
import org.arghyam.jalsoochak.telemetry.dto.response.OcrReadingResult;
import org.arghyam.jalsoochak.telemetry.event.TelemetryEventPublisher;
import org.arghyam.jalsoochak.telemetry.service.water.SupplyPlausibilityGuard;
import org.arghyam.jalsoochak.telemetry.repository.FlowReadingVersion;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryLatestFlowReadingRecord;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryOperator;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryOperatorWithSchema;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryTenantRepository;
import org.arghyam.jalsoochak.telemetry.repository.TenantConfigRepository;
import org.arghyam.jalsoochak.telemetry.util.ReadingTime;
import org.arghyam.jalsoochak.telemetry.service.capture.ManualReadingMaxValues;
import org.arghyam.jalsoochak.telemetry.service.capture.ImageReadingCapture;
import org.arghyam.jalsoochak.telemetry.service.capture.PduDayLimit;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard;
import org.arghyam.jalsoochak.telemetry.service.capture.SubmittedValueCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BfmReadingServicePlaceholderRowTest {

    @Mock
    private PduDayLimit pduDayLimit;

    @Mock
    private CalculationParametersSnapshotter calculationParametersSnapshotter;

    @Mock
    private TelemetryTenantRepository telemetryTenantRepository;

    @Mock
    private MeterReadingExtractor defaultOcrExtractor;

    @Mock
    private TelemetryEventPublisher telemetryEventPublisher;

    @Mock
    private ReadingRepublisher readingRepublisher;

    @Mock
    private TenantConfigRepository tenantConfigRepository;

    @Mock
    private OperatorContextService operatorContextService;

    @Mock
    private OcrReadingsRetryService ocrReadingsRetryService;

    @Mock
    private OcrProviderResolver ocrProviderResolver;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private ReadingChannelResolver readingChannelResolver;

    @Mock
    private RolloverResolutionService rolloverResolutionService;

    // SUPPLY-PLAUSIBILITY: these tests never set CreateReadingRequest.supplyPlausibilityChecked, so
    // the guard is never consulted.
    @Mock
    private SupplyPlausibilityGuard supplyPlausibilityGuard;

    private BfmReadingService service;

    // Built by hand rather than with @InjectMocks, so the photo goes through the real image capture
    // and these tests still pin which OCR path each retry mode takes.
    @BeforeEach
    void setUp() {
        service = new BfmReadingService(
                telemetryTenantRepository,
                telemetryEventPublisher,
                readingRepublisher,
                tenantConfigRepository,
                objectMapper,
                operatorContextService,
                readingChannelResolver,
                rolloverResolutionService,
                supplyPlausibilityGuard,
                new ImageReadingCapture(
                        telemetryTenantRepository,
                        telemetryEventPublisher,
                        ocrReadingsRetryService,
                        ocrProviderResolver,
                        OcrFixtures.registryWithBfmDefault(defaultOcrExtractor)),
                new SubmittedValueCapture(mock(ManualReadingMaxValues.class)),
                pduDayLimit,
                calculationParametersSnapshotter,
                mock(ReadingBelowPreviousGuard.class),
                null);
    }

    @AfterEach
    void clearTenantContext() {
        TenantContext.clear();
    }

    @Test
    void createReadingUpdatesPlaceholderRowInsteadOfInsertingNewRow() {
        String schemaName = "tenant_test";
        TelemetryOperator operator = new TelemetryOperator(1L, 1, "op", "op@example.com", "919999999999", null);

        CreateReadingRequest request = CreateReadingRequest.builder()
                .schemeId(10L)
                .operatorId(1L)
                .readingUrl("http://example.com/img.jpg")
                .reportedVia(ReportingChannel.WHATSAPP)
                .build();

        when(telemetryTenantRepository.existsSchemeById(schemaName, 10L)).thenReturn(true);
        when(telemetryTenantRepository.findOperatorById(schemaName, 1L)).thenReturn(Optional.of(operator));
        when(telemetryTenantRepository.isOperatorMappedToScheme(schemaName, 1L, 10L)).thenReturn(true);

        when(defaultOcrExtractor.extractReading("http://example.com/img.jpg", null)).thenReturn(
                OcrReadingResult.builder()
                        .requestId("request-1")
                        .correlationId("corr-1")
                        .qualityStatus("GOOD")
                        .qualityConfidence(new BigDecimal("0.95"))
                        .adjustedReading(new BigDecimal("123"))
                        .build()
        );

        when(telemetryTenantRepository.findLatestConfirmedReadingSnapshot(
                schemaName, 10L, ReadingChannel.BFM, MeterRegister.STANDARD, null))
                .thenReturn(Optional.empty());

        when(telemetryTenantRepository.findLatestPlaceholderFlowReadingIdForDate(
                schemaName,
                10L,
                1L,
                ReadingTime.today()
        )).thenReturn(Optional.of(99L));
        when(readingChannelResolver.resolve(1, schemaName, "919999999999")).thenReturn(ReadingChannel.BFM);
        when(telemetryTenantRepository.updateFlowReadingFromIngestion(anyString(), anyLong(),
                any(LocalDateTime.class), any(BigDecimal.class), any(BigDecimal.class), anyString(), any(),
                anyString(), any(), anyLong(), any(), any(), any()))
                .thenReturn(new FlowReadingVersion(99L, null));

        CreateReadingResponse resp = service.createReading(request, schemaName, operator, "919999999999", false);

        assertNotNull(resp);
        assertEquals(true, resp.isSuccess());
        assertEquals(new BigDecimal("123"), resp.getMeterReading());
        assertEquals("corr-1", resp.getCorrelationId());

        // The resolved channel is written onto the reused row by its short code, with its standard unit
        // and the channel the submission was reported through.
        verify(telemetryTenantRepository).updateFlowReadingFromIngestion(
                anyString(),
                eq(99L),
                any(LocalDateTime.class),
                any(BigDecimal.class),
                any(BigDecimal.class),
                anyString(),
                eq("corr-1"),
                anyString(),
                any(),
                anyLong(),
                eq(ReadingChannel.BFM),
                eq("m3"),
                eq(ReportingChannel.WHATSAPP)
        );
        verify(telemetryTenantRepository, never()).updateFlowReadingChannel(any(), any(), any());
        verify(telemetryTenantRepository, never()).createFlowReading(
                anyString(), anyLong(), anyLong(), any(), any(), any(), anyString(), any(), anyString(), any(),
                any(), any(), any()
        );
    }

    @Test
    void createReadingInsertsANewRowWithTheChannelItWasReportedThrough() {
        String schemaName = "tenant_test";
        TelemetryOperator operator = new TelemetryOperator(1L, 1, "op", "op@example.com", "919999999999", null);
        CreateReadingRequest request = CreateReadingRequest.builder()
                .schemeId(10L)
                .operatorId(1L)
                .readingUrl("http://example.com/img.jpg")
                .reportedVia(ReportingChannel.WHATSAPP)
                .build();

        when(telemetryTenantRepository.existsSchemeById(schemaName, 10L)).thenReturn(true);
        when(telemetryTenantRepository.findOperatorById(schemaName, 1L)).thenReturn(Optional.of(operator));
        when(telemetryTenantRepository.isOperatorMappedToScheme(schemaName, 1L, 10L)).thenReturn(true);
        when(defaultOcrExtractor.extractReading("http://example.com/img.jpg", null)).thenReturn(
                OcrReadingResult.builder()
                        .requestId("request-1")
                        .correlationId("corr-1")
                        .qualityStatus("GOOD")
                        .qualityConfidence(new BigDecimal("0.95"))
                        .adjustedReading(new BigDecimal("123"))
                        .build()
        );
        when(telemetryTenantRepository.findLatestConfirmedReadingSnapshot(
                schemaName, 10L, ReadingChannel.BFM, MeterRegister.STANDARD, null))
                .thenReturn(Optional.empty());
        when(telemetryTenantRepository.findLatestPlaceholderFlowReadingIdForDate(
                schemaName, 10L, 1L, ReadingTime.today())).thenReturn(Optional.empty());
        when(readingChannelResolver.resolve(1, schemaName, "919999999999")).thenReturn(ReadingChannel.BFM);
        when(telemetryTenantRepository.createFlowReading(anyString(), anyLong(), anyLong(), any(LocalDateTime.class),
                any(BigDecimal.class), any(BigDecimal.class), anyString(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new FlowReadingVersion(100L, null));

        CreateReadingResponse resp = service.createReading(request, schemaName, operator, "919999999999", false);

        assertEquals(true, resp.isSuccess());
        verify(telemetryTenantRepository).createFlowReading(eq(schemaName), eq(10L), eq(1L), any(LocalDateTime.class),
                any(BigDecimal.class), eq(new BigDecimal("123")), anyString(), eq("corr-1"),
                eq("http://example.com/img.jpg"), isNull(), eq(ReadingChannel.BFM), eq("m3"),
                eq(ReportingChannel.WHATSAPP));
    }

    @Test
    void readingsApiOutageDoesNotRecordUnreadableImageAnomaly() {
        String schemaName = "tenant_test";
        TelemetryOperator operator = new TelemetryOperator(1L, 1, "op", "op@example.com", "919999999999", null);

        CreateReadingRequest request = CreateReadingRequest.builder()
                .schemeId(10L)
                .operatorId(1L)
                .readingUrl("http://example.com/img.jpg")
                .build();

        when(telemetryTenantRepository.existsSchemeById(schemaName, 10L)).thenReturn(true);
        when(telemetryTenantRepository.findOperatorById(schemaName, 1L)).thenReturn(Optional.of(operator));
        when(telemetryTenantRepository.isOperatorMappedToScheme(schemaName, 1L, 10L)).thenReturn(true);
        when(readingChannelResolver.resolve(1, schemaName, "919999999999")).thenReturn(ReadingChannel.BFM);
        when(ocrReadingsRetryService.extractReading(defaultOcrExtractor, "http://example.com/img.jpg", null))
                .thenThrow(new OcrReadingsUnavailableException("temporarily unavailable", new RuntimeException("timeout")));

        CreateReadingResponse resp = service.createReading(
                request,
                schemaName,
                operator,
                "919999999999",
                false,
                OcrRetryMode.RESILIENT
        );

        assertNotNull(resp);
        assertEquals(false, resp.isSuccess());
        assertEquals("Meter reading service is temporarily unavailable. Please try again shortly.", resp.getMessage());
        assertEquals("RETRY", resp.getQualityStatus());
        verify(telemetryTenantRepository, never()).createTenantAnomalyRecord(
                anyString(), any()
        );
        verify(telemetryEventPublisher, never()).publishAnomalyRecorded(
                any(),
                anyInt(),
                anyLong(),
                anyLong(),
                any(),
                any(),
                any(),
                anyInt(),
                any(),
                any(),
                anyInt(),
                anyString(),
                anyInt(),
                anyString()
        , any(), any());
    }

    @Test
    void updateConfirmedReadingWithoutCorrelationIdUpdatesLatestReadingAndPublishesEvent() {
        String schemaName = "tenant_test";
        TelemetryOperator operator = new TelemetryOperator(1L, 22, "op", "op@example.com", "919999999999", null);
        LocalDate readingDate = LocalDate.of(2026, 6, 22);
        LocalDateTime readingAt = LocalDateTime.of(2026, 6, 22, 9, 30);
        TelemetryLatestFlowReadingRecord latestReading = new TelemetryLatestFlowReadingRecord(
                99L,
                10L,
                1L,
                "corr-1",
                new BigDecimal("100"),
                new BigDecimal("100"),
                "http://example.com/img.jpg",
                readingDate,
                readingAt,
                ReadingChannel.BFM.getCode(),
                null,
                0,
                0,
                null
        );

        when(operatorContextService.resolveOperatorWithSchema("919999999999"))
                .thenReturn(new TelemetryOperatorWithSchema(schemaName, operator));
        when(telemetryTenantRepository.findLatestFlowReadingByOperator(schemaName, 1L))
                .thenReturn(Optional.of(latestReading));

        CreateReadingResponse resp = service.updateConfirmedReading(null, "919999999999", new BigDecimal("123"));

        assertNotNull(resp);
        assertEquals(true, resp.isSuccess());
        assertEquals("corr-1", resp.getCorrelationId());
        assertEquals(new BigDecimal("123"), resp.getMeterReading());
        verify(telemetryTenantRepository).updateConfirmedReading(schemaName, 99L, new BigDecimal("123"), 1L,
                RolloverResolutionService.SOURCE_MANUAL, "m3", ReportingChannel.API);
        verify(readingRepublisher).republish(schemaName, 22, 99L);
    }

    @Test
    void updateConfirmedReadingWithCorrelationIdUpdatesReadingAndPublishesEvent() {
        String schemaName = "tenant_test";
        TenantContext.setSchema(schemaName);
        TelemetryOperator operator = new TelemetryOperator(1L, 22, "op", "op@example.com", "919999999999", null);
        LocalDate readingDate = LocalDate.of(2026, 6, 22);
        LocalDateTime readingAt = LocalDateTime.of(2026, 6, 22, 9, 30);
        TelemetryLatestFlowReadingRecord reading = new TelemetryLatestFlowReadingRecord(
                99L,
                10L,
                1L,
                "corr-1",
                new BigDecimal("100"),
                new BigDecimal("100"),
                "http://example.com/img.jpg",
                readingDate,
                readingAt,
                ReadingChannel.BFM.getCode(),
                null,
                0,
                0,
                null
        );

        when(telemetryTenantRepository.findFlowReadingDetailsByCorrelationId(schemaName, "corr-1"))
                .thenReturn(Optional.of(reading));
        when(telemetryTenantRepository.findOperatorById(schemaName, 1L)).thenReturn(Optional.of(operator));

        CreateReadingResponse resp = service.updateConfirmedReading("corr-1", "919999999999", new BigDecimal("123"));

        assertNotNull(resp);
        assertEquals(true, resp.isSuccess());
        assertEquals("corr-1", resp.getCorrelationId());
        assertEquals(new BigDecimal("123"), resp.getMeterReading());
        verify(telemetryTenantRepository).updateConfirmedReading(schemaName, 99L, new BigDecimal("123"), 1L,
                RolloverResolutionService.SOURCE_MANUAL, "m3", ReportingChannel.API);
        verify(readingRepublisher).republish(schemaName, 22, 99L);
    }
}
