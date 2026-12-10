package org.arghyam.jalsoochak.telemetry.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.arghyam.jalsoochak.telemetry.channel.MeterRegister;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannel;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannelResolver;
import org.arghyam.jalsoochak.telemetry.dto.requests.CreateReadingRequest;
import org.arghyam.jalsoochak.telemetry.dto.response.OcrReadingResult;
import org.arghyam.jalsoochak.telemetry.event.TelemetryEventPublisher;
import org.arghyam.jalsoochak.telemetry.config.SupplyPlausibilityProperties;
import org.arghyam.jalsoochak.telemetry.service.water.SupplyPlausibilityFixtures;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryConfirmedReadingSnapshot;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryOperator;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryTenantRepository;
import org.arghyam.jalsoochak.telemetry.repository.TenantConfigRepository;
import org.arghyam.jalsoochak.telemetry.util.ReadingTime;
import org.arghyam.jalsoochak.telemetry.service.capture.ManualReadingMaxValues;
import org.arghyam.jalsoochak.telemetry.service.capture.ImageReadingCapture;
import org.arghyam.jalsoochak.telemetry.service.capture.PduDayLimit;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard;
import org.arghyam.jalsoochak.telemetry.service.capture.SubmittedValueCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BfmReadingServiceAnomalyDedupTest {

    @Mock
    private PduDayLimit pduDayLimit;

    @Mock
    private CalculationParametersSnapshotter calculationParametersSnapshotter;

    @Mock
    private TelemetryTenantRepository telemetryTenantRepository;

    @Mock
    private MeterReadingExtractor defaultOcrExtractor;
    @Mock
    private OcrProviderResolver ocrProviderResolver;

    @Mock
    private TelemetryEventPublisher telemetryEventPublisher;

    @Mock
    private TenantConfigRepository tenantConfigRepository;

    @Mock
    private OperatorContextService operatorContextService;

    @Mock
    private ReadingChannelResolver readingChannelResolver;

    private BfmReadingService service;

    @BeforeEach
    void setUp() {
        service = new BfmReadingService(
                telemetryTenantRepository,
                telemetryEventPublisher,
                null,
                tenantConfigRepository,
                new ObjectMapper(),
                operatorContextService,
                readingChannelResolver,
                new RolloverResolutionService(false, new ObjectMapper()),
                SupplyPlausibilityFixtures.guard(
                        SupplyPlausibilityProperties.Mode.AUDIT, telemetryTenantRepository, tenantConfigRepository),
                new ImageReadingCapture(
                        telemetryTenantRepository,
                        telemetryEventPublisher,
                        null,
                        ocrProviderResolver,
                        OcrFixtures.registryWithBfmDefault(defaultOcrExtractor)),
                new SubmittedValueCapture(mock(ManualReadingMaxValues.class)),
                pduDayLimit,
                calculationParametersSnapshotter,
                mock(ReadingBelowPreviousGuard.class),
                null);
        // The channel is resolved before the photo is read, so every submission here needs it.
        lenient().when(readingChannelResolver.resolve(any(), any(), any())).thenReturn(ReadingChannel.BFM);
    }

    @Test
    void unreadableImageCreatesAnomalyForEachAttemptAndKeepsStableCorrelationId() {
        TelemetryOperator operator = new TelemetryOperator(11L, 7, "op", "op@example.com", "919999999999", null);
        when(telemetryTenantRepository.existsSchemeById("tenant_up", 100L)).thenReturn(true);
        when(telemetryTenantRepository.findOperatorById("tenant_up", 11L)).thenReturn(Optional.of(operator));
        when(telemetryTenantRepository.isOperatorMappedToScheme("tenant_up", 11L, 100L)).thenReturn(true);
        when(defaultOcrExtractor.extractReading("https://img.example.com/a.jpg", null)).thenReturn(null);

        CreateReadingRequest request = CreateReadingRequest.builder()
                .schemeId(100L)
                .operatorId(11L)
                .readingUrl("https://img.example.com/a.jpg")
                .build();

        service.createReading(request, "tenant_up", operator, "919999999999", false);
        service.createReading(request, "tenant_up", operator, "919999999999", false);

        ArgumentCaptor<String> correlationCaptor = ArgumentCaptor.forClass(String.class);
        verify(telemetryEventPublisher, times(2)).publishAnomalyRecorded(
                eq(7),
                eq(AnomalyConstants.TYPE_UNREADABLE_IMAGE),
                eq(11L),
                eq(100L),
                isNull(),
                isNull(),
                isNull(),
                anyInt(),
                isNull(),
                isNull(),
                eq(0),
                contains("Unreadable image"),
                eq(AnomalyConstants.STATUS_OPEN),
                correlationCaptor.capture()
        , any(), notNull());
        assertEquals(2, correlationCaptor.getAllValues().size());
        assertFalse(correlationCaptor.getAllValues().get(0).isBlank());
        assertEquals(correlationCaptor.getAllValues().get(0), correlationCaptor.getAllValues().get(1));
        verify(telemetryTenantRepository, times(2)).createTenantAnomalyRecord(
                eq("tenant_up"),
                argThat(anomaly -> anomaly.userId() == 11L
                        && anomaly.schemeId() == 100L
                        && anomaly.type() == AnomalyConstants.TYPE_UNREADABLE_IMAGE
                        && anomaly.reason().contains("Unreadable image")
                        && anomaly.status() == AnomalyConstants.STATUS_OPEN)
        );
        verify(telemetryTenantRepository, never()).touchLatestAnomalyByTypeForToday(
                eq("tenant_up"),
                eq(11L),
                eq(100L),
                eq(AnomalyConstants.TYPE_UNREADABLE_IMAGE)
        );
    }

    @Test
    void duplicateImagePublishesStableCorrelationIdForSameImage() {
        TelemetryOperator operator = new TelemetryOperator(11L, 7, "op", "op@example.com", "919999999999", null);
        when(telemetryTenantRepository.existsSchemeById("tenant_up", 100L)).thenReturn(true);
        when(telemetryTenantRepository.findOperatorById("tenant_up", 11L)).thenReturn(Optional.of(operator));
        when(telemetryTenantRepository.isOperatorMappedToScheme("tenant_up", 11L, 100L)).thenReturn(true);
        when(defaultOcrExtractor.extractReading("https://img.example.com/dup.jpg", null)).thenReturn(
                OcrReadingResult.builder()
                        .adjustedReading(new BigDecimal("123"))
                        .qualityConfidence(new BigDecimal("0.95"))
                        .correlationId("ocr-correlation")
                        .build()
        );
        when(telemetryTenantRepository.findLatestConfirmedReadingSnapshot(
                "tenant_up", 100L, ReadingChannel.BFM, MeterRegister.STANDARD, null))
                .thenReturn(Optional.of(new TelemetryConfirmedReadingSnapshot(new BigDecimal("123"), ReadingTime.now().minusDays(1), null)));
        when(tenantConfigRepository.findConfigValue(anyInt(), anyString())).thenReturn(Optional.empty());

        CreateReadingRequest request = CreateReadingRequest.builder()
                .schemeId(100L)
                .operatorId(11L)
                .readingUrl("https://img.example.com/dup.jpg")
                .build();

        service.createReading(request, "tenant_up", operator, "919999999999", false);
        service.createReading(request, "tenant_up", operator, "919999999999", false);

        ArgumentCaptor<String> correlationCaptor = ArgumentCaptor.forClass(String.class);
        verify(telemetryEventPublisher, times(2)).publishAnomalyRecorded(
                eq(7),
                eq(AnomalyConstants.TYPE_DUPLICATE_IMAGE_SUBMISSION),
                eq(11L),
                eq(100L),
                eq(new BigDecimal("123")),
                eq(new BigDecimal("0.95")),
                eq(new BigDecimal("123")),
                anyInt(),
                eq(new BigDecimal("123")),
                any(LocalDateTime.class),
                eq(0),
                contains("Duplicate image submission detected"),
                eq(AnomalyConstants.STATUS_OPEN),
                correlationCaptor.capture()
        , any(), notNull());
        assertEquals(2, correlationCaptor.getAllValues().size());
        assertFalse(correlationCaptor.getAllValues().get(0).isBlank());
        verify(telemetryTenantRepository, times(2)).createTenantAnomalyRecord(
                eq("tenant_up"),
                argThat(anomaly -> anomaly.userId() == 11L
                        && anomaly.schemeId() == 100L
                        && anomaly.type() == AnomalyConstants.TYPE_DUPLICATE_IMAGE_SUBMISSION
                        && anomaly.reason().contains("Duplicate image submission detected")
                        && anomaly.status() == AnomalyConstants.STATUS_OPEN)
        );
        verify(telemetryTenantRepository, never()).touchLatestAnomalyByTypeForToday(
                eq("tenant_up"),
                eq(11L),
                eq(100L),
                eq(AnomalyConstants.TYPE_DUPLICATE_IMAGE_SUBMISSION)
        );
    }
}
