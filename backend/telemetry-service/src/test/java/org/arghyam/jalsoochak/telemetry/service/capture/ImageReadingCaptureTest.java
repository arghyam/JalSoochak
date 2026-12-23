package org.arghyam.jalsoochak.telemetry.service.capture;

import org.arghyam.jalsoochak.telemetry.channel.MeterRegister;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannel;
import org.arghyam.jalsoochak.telemetry.channel.ReadingUnit;
import org.arghyam.jalsoochak.telemetry.dto.response.OcrReadingResult;
import org.arghyam.jalsoochak.telemetry.dto.response.OcrRetakeReason;
import org.arghyam.jalsoochak.telemetry.dto.response.TelemetryErrorCode;
import org.arghyam.jalsoochak.telemetry.event.TelemetryEventPublisher;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryTenantRepository;
import org.arghyam.jalsoochak.telemetry.service.AnomalyConstants;
import org.arghyam.jalsoochak.telemetry.service.MeterReadingExtractor;
import org.arghyam.jalsoochak.telemetry.service.OcrProviderRegistry;
import org.arghyam.jalsoochak.telemetry.service.OcrProviderResolver;
import org.arghyam.jalsoochak.telemetry.service.OcrProviderSettings;
import org.arghyam.jalsoochak.telemetry.service.OcrReadingsRetryService;
import org.arghyam.jalsoochak.telemetry.service.OcrReadingsUnavailableException;
import org.arghyam.jalsoochak.telemetry.service.OcrRetryMode;
import org.arghyam.jalsoochak.telemetry.service.RolloverResolutionService;
import org.arghyam.jalsoochak.telemetry.util.ReadingTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ImageReadingCaptureTest {

    private static final String SCHEMA = "tenant_test";
    private static final int TENANT_ID = 7;
    private static final long OPERATOR_ID = 11L;
    private static final long SCHEME_ID = 100L;
    private static final String IMAGE_URL = "https://img.example.com/meter.jpg";
    private static final CaptureOutcome IMAGE_NOT_SUPPORTED = new CaptureOutcome.Rejected(
            TelemetryErrorCode.IMAGE_NOT_SUPPORTED_FOR_CHANNEL,
            "Meter photos are not supported for your reading channel.");

    @Mock
    private TelemetryTenantRepository telemetryTenantRepository;
    @Mock
    private TelemetryEventPublisher telemetryEventPublisher;
    @Mock
    private MeterReadingExtractor bfmOcrExtractor;
    @Mock
    private MeterReadingExtractor tenantOcrExtractor;
    @Mock
    private MeterReadingExtractor elmOcrExtractor;
    @Mock
    private OcrReadingsRetryService ocrReadingsRetryService;
    @Mock
    private OcrProviderResolver ocrProviderResolver;
    @Mock
    private OcrProviderRegistry ocrProviderRegistry;

    private ImageReadingCapture capture;

    @BeforeEach
    void setUp() {
        capture = new ImageReadingCapture(
                telemetryTenantRepository,
                telemetryEventPublisher,
                ocrReadingsRetryService,
                ocrProviderResolver,
                ocrProviderRegistry);
    }

    /** A tenant with no BFM override: the registry hands BFM photos to BFM's default provider. */
    private void bfmPhotosGoToTheDefaultProvider() {
        when(ocrProviderRegistry.get(ReadingChannel.BFM, null)).thenReturn(Optional.of(bfmOcrExtractor));
    }

    @Test
    @DisplayName("a readable photo is captured in the channel's standard unit with its OCR details")
    void readablePhotoIsCaptured() {
        OcrReadingResult ocr = readable("123.45", "0.95");
        bfmPhotosGoToTheDefaultProvider();
        when(bfmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(ocr);

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.BFM, null, OcrRetryMode.NONE));

        assertThat(outcome).isInstanceOf(CaptureOutcome.Captured.class);
        CapturedReading reading = ((CaptureOutcome.Captured) outcome).reading();
        assertThat(reading.value()).isEqualByComparingTo("123.45");
        assertThat(reading.submittedUnit()).isEqualTo(ReadingUnit.CUBIC_METRE);
        assertThat(reading.extractedReading()).isEqualByComparingTo("123.45");
        assertThat(reading.confidence()).isEqualByComparingTo("0.95");
        assertThat(reading.source()).isEqualTo(RolloverResolutionService.SOURCE_AS_EXTRACTED);
        assertThat(reading.ocrResult()).isSameAs(ocr);
        verify(ocrProviderResolver).resolve(TENANT_ID, ReadingChannel.BFM);
        verifyNoInteractions(telemetryEventPublisher);
    }

    @Test
    @DisplayName("naming the channel's standard unit with a photo changes nothing")
    void standardUnitWithAPhotoIsAccepted() {
        bfmPhotosGoToTheDefaultProvider();
        when(bfmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(readable("123", "0.95"));

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.BFM, " M3 ", OcrRetryMode.NONE));

        assertThat(outcome).isInstanceOf(CaptureOutcome.Captured.class);
    }

    @Test
    @DisplayName("another unit of the channel with only a photo is rejected before any OCR setting is read")
    void nonStandardUnitWithAPhotoIsRejected() {
        CaptureOutcome outcome = capture.capture(input(ReadingChannel.BFM, "L", OcrRetryMode.NONE));

        assertThat(outcome).isEqualTo(new CaptureOutcome.Rejected(
                TelemetryErrorCode.READING_UNIT_NOT_SUPPORTED,
                "reading_unit applies only to confirmed_reading. A meter photo for channel BFM is read in m3."));
        verifyNoInteractions(ocrProviderResolver, ocrProviderRegistry, ocrReadingsRetryService,
                telemetryTenantRepository, telemetryEventPublisher);
    }

    @Test
    @DisplayName("a unit the channel doesn't accept is rejected before any OCR setting is read")
    void unitOfAnotherChannelWithAPhotoIsRejected() {
        CaptureOutcome outcome = capture.capture(input(ReadingChannel.BFM, "kW.h", OcrRetryMode.NONE));

        assertThat(outcome).isEqualTo(new CaptureOutcome.Rejected(
                TelemetryErrorCode.READING_UNIT_NOT_SUPPORTED,
                ReadingUnit.unsupportedMessage(ReadingChannel.BFM)));
        verifyNoInteractions(ocrProviderResolver, ocrProviderRegistry);
    }

    @ParameterizedTest
    @EnumSource(value = ReadingChannel.class, names = {"PDU", "IOT", "MAN"})
    @DisplayName("a photo for a channel that doesn't read photos is rejected before any OCR setting is read")
    void photoForAChannelThatDoesNotReadPhotosIsRejected(ReadingChannel channel) {
        CaptureOutcome outcome = capture.capture(input(channel, null, OcrRetryMode.RESILIENT));

        assertThat(outcome).isEqualTo(IMAGE_NOT_SUPPORTED);
        verifyNoInteractions(ocrProviderResolver, ocrProviderRegistry, ocrReadingsRetryService,
                telemetryTenantRepository, telemetryEventPublisher);
    }

    @Test
    @DisplayName("a PDU photo is refused as a photo, whatever unit came with it")
    void pduPhotoWithAUnitIsRefusedAsAPhoto() {
        CaptureOutcome outcome = capture.capture(input(ReadingChannel.PDU, "min", OcrRetryMode.NONE));

        assertThat(outcome).isEqualTo(IMAGE_NOT_SUPPORTED);
    }

    @Test
    @DisplayName("an ELM photo is rejected when ELM has no OCR provider, and never reaches the BFM provider")
    void elmPhotoWithNoElmProviderIsRejected() {
        when(ocrProviderRegistry.get(ReadingChannel.ELM, null)).thenReturn(Optional.empty());

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.ELM, null, OcrRetryMode.RESILIENT));

        assertThat(outcome).isEqualTo(IMAGE_NOT_SUPPORTED);
        verify(ocrProviderResolver).resolve(TENANT_ID, ReadingChannel.ELM);
        verifyNoInteractions(bfmOcrExtractor, ocrReadingsRetryService, telemetryTenantRepository,
                telemetryEventPublisher);
    }

    @Test
    @DisplayName("an ELM photo is rejected when the tenant's ELM provider isn't registered")
    void elmPhotoWithAnUnregisteredTenantProviderIsRejected() {
        OcrProviderSettings settings = new OcrProviderSettings("elm-x", "https://elm.example.com", null, null);
        when(ocrProviderResolver.resolve(TENANT_ID, ReadingChannel.ELM)).thenReturn(settings);
        when(ocrProviderRegistry.get(ReadingChannel.ELM, "elm-x")).thenReturn(Optional.empty());

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.ELM, null, OcrRetryMode.NONE));

        assertThat(outcome).isEqualTo(IMAGE_NOT_SUPPORTED);
        verifyNoInteractions(bfmOcrExtractor, tenantOcrExtractor, ocrReadingsRetryService);
    }

    @ParameterizedTest
    @EnumSource(value = ReadingUnit.class, names = {"KILOWATT_HOUR", "KILOVOLT_AMPERE_HOUR"})
    @DisplayName("an ELM photo is read by the ELM provider, in the unit it read and on that unit's register")
    void elmPhotoIsReadByTheElmProvider(ReadingUnit readUnit) {
        OcrReadingResult ocr = readable("812.4", "0.9");
        ocr.setReadingUnit(readUnit);
        when(ocrProviderRegistry.get(ReadingChannel.ELM, null)).thenReturn(Optional.of(elmOcrExtractor));
        when(elmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(ocr);

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.ELM, null, OcrRetryMode.NONE));

        assertThat(outcome).isInstanceOf(CaptureOutcome.Captured.class);
        CapturedReading reading = ((CaptureOutcome.Captured) outcome).reading();
        assertThat(reading.value()).isEqualByComparingTo("812.4");
        assertThat(reading.extractedReading()).isEqualByComparingTo("812.4");
        assertThat(reading.submittedUnit()).isEqualTo(readUnit);
        assertThat(reading.register()).isEqualTo(readUnit.register());
        verifyNoInteractions(bfmOcrExtractor);
    }

    @ParameterizedTest
    @CsvSource({"' kWh ', KILOWATT_HOUR", "kV.A.h, KILOVOLT_AMPERE_HOUR"})
    @DisplayName("an ELM photo may name the unit OCR reads it in")
    void elmPhotoNamingTheUnitItIsReadInIsCaptured(String declared, ReadingUnit readUnit) {
        OcrReadingResult ocr = readable("812.4", "0.9");
        ocr.setReadingUnit(readUnit);
        when(ocrProviderRegistry.get(ReadingChannel.ELM, null)).thenReturn(Optional.of(elmOcrExtractor));
        when(elmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(ocr);

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.ELM, declared, OcrRetryMode.NONE));

        assertThat(((CaptureOutcome.Captured) outcome).reading().submittedUnit()).isEqualTo(readUnit);
    }

    @ParameterizedTest
    @CsvSource({
            "kWh, KILOVOLT_AMPERE_HOUR, 'reading_unit is kW.h, but the meter photo shows a reading in kV.A.h.'",
            "kVAh, KILOWATT_HOUR, 'reading_unit is kV.A.h, but the meter photo shows a reading in kW.h.'"})
    @DisplayName("an ELM photo naming the other register's unit is rejected after the read, with no anomaly")
    void elmPhotoNamingAnotherUnitThanTheOneReadIsRejected(String declared, ReadingUnit readUnit, String message) {
        OcrReadingResult ocr = readable("812.4", "0.9");
        ocr.setReadingUnit(readUnit);
        when(ocrProviderRegistry.get(ReadingChannel.ELM, null)).thenReturn(Optional.of(elmOcrExtractor));
        when(elmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(ocr);

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.ELM, declared, OcrRetryMode.NONE));

        assertThat(outcome).isEqualTo(new CaptureOutcome.Rejected(
                TelemetryErrorCode.READING_UNIT_NOT_SUPPORTED, message));
        verifyNoInteractions(telemetryTenantRepository, telemetryEventPublisher);
    }

    @Test
    @DisplayName("an ELM reading whose provider names no unit is in the channel's standard unit, kW.h")
    void elmPhotoWithNoUnitIsReadInKwh() {
        when(ocrProviderRegistry.get(ReadingChannel.ELM, null)).thenReturn(Optional.of(elmOcrExtractor));
        when(elmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(readable("812.4", "0.9"));

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.ELM, null, OcrRetryMode.NONE));

        CapturedReading reading = ((CaptureOutcome.Captured) outcome).reading();
        assertThat(reading.submittedUnit()).isEqualTo(ReadingUnit.KILOWATT_HOUR);
        assertThat(reading.register()).isEqualTo(MeterRegister.STANDARD);
    }

    @ParameterizedTest
    @CsvSource({
            "BFM, LITRE, ", "BFM, KILOLITRE, ", "BFM, KILOWATT_HOUR, ", "ELM, CUBIC_METRE, ",
            "BFM, LITRE, m3", "ELM, CUBIC_METRE, kWh"})
    @DisplayName("a reading the provider names a unit for that it can't be stored in as read is an OCR failure, "
            + "never stored, whatever unit was declared")
    void readingInAUnitItCannotBeStoredInAsReadIsAnOcrFailure(ReadingChannel channel, ReadingUnit namedUnit,
                                                             String declared) {
        MeterReadingExtractor extractor = channel == ReadingChannel.ELM ? elmOcrExtractor : bfmOcrExtractor;
        OcrReadingResult ocr = readable("812.4", "0.9");
        ocr.setReadingUnit(namedUnit);
        when(ocrProviderRegistry.get(channel, null)).thenReturn(Optional.of(extractor));
        when(extractor.extractReading(IMAGE_URL, null)).thenReturn(ocr);

        CaptureOutcome outcome = capture.capture(input(channel, declared, OcrRetryMode.NONE));

        assertThat(outcome).isEqualTo(new CaptureOutcome.Rejected(
                TelemetryErrorCode.FLOW_VISION_FAILED,
                "Could not read meter value from image. Please retry with a clearer photo."));
        verifyUnreadableImageAnomaly("Unreadable image. OCR read the meter in a unit its reading can't be stored in.");
    }

    @Test
    @DisplayName("no reading from OCR is rejected as unreadable and recorded as an anomaly")
    void noReadingIsUnreadable() {
        bfmPhotosGoToTheDefaultProvider();
        when(bfmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(null);

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.BFM, null, OcrRetryMode.NONE));

        assertThat(outcome).isEqualTo(new CaptureOutcome.Rejected(
                TelemetryErrorCode.UNREADABLE_IMAGE,
                "Could not read meter value from image. Please retry with a clearer photo."));
        verifyUnreadableImageAnomaly("Unreadable image. OCR could not extract a valid meter reading.");
    }

    @Test
    @DisplayName("an unreadable photo's message carries the provider's rejection reason")
    void unreadableMessageCarriesTheRejectionReason() {
        bfmPhotosGoToTheDefaultProvider();
        when(bfmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(
                OcrReadingResult.builder().rejectionReason("Meter face is blurred.").build());

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.BFM, null, OcrRetryMode.NONE));

        assertThat(outcome).isEqualTo(new CaptureOutcome.Rejected(
                TelemetryErrorCode.UNREADABLE_IMAGE,
                "Could not read meter value from image. Meter face is blurred."));
    }

    @Test
    @DisplayName("a photo with no meter in it is rejected as NO_METER_DETECTED and recorded as its own anomaly")
    void noMeterPhotoIsRejectedSeparately() {
        bfmPhotosGoToTheDefaultProvider();
        when(bfmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(noMeter());

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.BFM, null, OcrRetryMode.NONE));

        assertThat(outcome).isEqualTo(new CaptureOutcome.Rejected(
                TelemetryErrorCode.NO_METER_DETECTED,
                "No meter found in the photo. Please send a straight, clear photo of the meter."));
        verify(telemetryTenantRepository).createTenantAnomalyRecord(eq(SCHEMA), argThat(anomaly ->
                anomaly.userId() == OPERATOR_ID
                        && anomaly.schemeId() == SCHEME_ID
                        && anomaly.type() == AnomalyConstants.TYPE_NO_METER_DETECTED
                        && anomaly.status() == AnomalyConstants.STATUS_OPEN
                        && anomaly.retries() == 1
                        && anomaly.flowReadingId() == null
                        && AnomalyConstants.REASON_NO_METER_DETECTED.equals(anomaly.reason())));
        verify(telemetryEventPublisher).publishAnomalyRecorded(
                eq(TENANT_ID), eq(AnomalyConstants.TYPE_NO_METER_DETECTED), eq(OPERATOR_ID), eq(SCHEME_ID),
                isNull(), isNull(), isNull(), eq(1), isNull(), isNull(), eq(0),
                eq(AnomalyConstants.REASON_NO_METER_DETECTED),
                eq(AnomalyConstants.STATUS_OPEN), anyString(), isNull(), notNull());
    }

    @Test
    @DisplayName("a no-meter photo is never recorded as an unreadable image")
    void noMeterPhotoIsNotAnUnreadableImage() {
        bfmPhotosGoToTheDefaultProvider();
        when(bfmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(noMeter());

        capture.capture(input(ReadingChannel.BFM, null, OcrRetryMode.NONE));

        verify(telemetryTenantRepository, never()).createTenantAnomalyRecord(eq(SCHEMA),
                argThat(anomaly -> anomaly.type() == AnomalyConstants.TYPE_UNREADABLE_IMAGE));
    }

    @Test
    @DisplayName("a no-meter verdict wins over any digits the provider returned with it")
    void noMeterWinsOverAReading() {
        bfmPhotosGoToTheDefaultProvider();
        OcrReadingResult ocr = OcrReadingResult.builder()
                .noMeter(true)
                .adjustedReading(new BigDecimal("123"))
                .qualityStatus("NOMETER")
                .build();
        when(bfmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(ocr);

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.BFM, null, OcrRetryMode.NONE));

        assertThat(outcome).isInstanceOf(CaptureOutcome.Rejected.class);
        assertThat(((CaptureOutcome.Rejected) outcome).errorCode()).isEqualTo(TelemetryErrorCode.NO_METER_DETECTED);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            WRONG_SCREEN           | WRONG_METER_SCREEN | Wrong screen. The meter was not showing its total kWh reading. | The meter is showing a different screen, not the total kWh reading. Wait until the screen shows kWh, then send a new photo.
            KVAH_SCREEN            | WRONG_METER_SCREEN | Wrong screen. The meter was not showing its total kWh reading. | The meter is showing the kVAh reading. Wait until the screen shows the total kWh reading, then send a new photo.
            UNIT_LABEL_NOT_VISIBLE | UNREADABLE_IMAGE   | Unreadable image. The kWh label was not visible in the photo.  | The kWh label is not visible in the photo. Send a new photo of the whole display, with kWh next to the reading.
            """)
    @DisplayName("a photo the provider asks to retake gets its reason's error code and reply, not the provider's hint, "
            + "and an unreadable-image anomaly")
    void retakeReasonGivesItsOwnRejection(OcrRetakeReason reason, TelemetryErrorCode errorCode,
                                          String anomalyReason, String message) {
        when(ocrProviderRegistry.get(ReadingChannel.ELM, null)).thenReturn(Optional.of(elmOcrExtractor));
        when(elmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(OcrReadingResult.builder()
                .retakeReason(reason)
                .rejectionReason("Show the kWh screen.")
                .qualityStatus("REJECTED")
                .build());

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.ELM, null, OcrRetryMode.NONE));

        assertThat(outcome).isEqualTo(new CaptureOutcome.Rejected(errorCode, message));
        verifyUnreadableImageAnomaly(anomalyReason);
    }

    @Test
    @DisplayName("a kV.A.h photo the provider won't read is refused as the declared unit, not as a retake, "
            + "with no anomaly")
    void kvahScreenDeclaredAsKvahIsRefusedAsTheUnit() {
        when(ocrProviderRegistry.get(ReadingChannel.ELM, null)).thenReturn(Optional.of(elmOcrExtractor));
        when(elmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(OcrReadingResult.builder()
                .retakeReason(OcrRetakeReason.KVAH_SCREEN)
                .qualityStatus("REJECTED")
                .build());

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.ELM, "kVAh", OcrRetryMode.NONE));

        assertThat(outcome).isEqualTo(new CaptureOutcome.Rejected(
                TelemetryErrorCode.READING_UNIT_NOT_SUPPORTED,
                "reading_unit is kV.A.h, but OCR reads this meter photo only in kW.h. Send the kV.A.h value in "
                        + "confirmed_reading, or a photo of the total kW.h reading with reading_unit kW.h or none."));
        verifyNoInteractions(telemetryTenantRepository, telemetryEventPublisher);
    }

    @Test
    @DisplayName("a kVAh retake for a photo declared in kW.h is still a wrong-screen retake")
    void kvahScreenDeclaredAsKwhIsARetake() {
        when(ocrProviderRegistry.get(ReadingChannel.ELM, null)).thenReturn(Optional.of(elmOcrExtractor));
        when(elmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(OcrReadingResult.builder()
                .retakeReason(OcrRetakeReason.KVAH_SCREEN)
                .qualityStatus("REJECTED")
                .build());

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.ELM, "kWh", OcrRetryMode.NONE));

        assertThat(((CaptureOutcome.Rejected) outcome).errorCode()).isEqualTo(TelemetryErrorCode.WRONG_METER_SCREEN);
    }

    @Test
    @DisplayName("a retake reason wins over any digits the provider returned with it")
    void retakeReasonWinsOverAReading() {
        OcrReadingResult ocr = readable("812.4", "0.9");
        ocr.setRetakeReason(OcrRetakeReason.WRONG_SCREEN);
        when(ocrProviderRegistry.get(ReadingChannel.ELM, null)).thenReturn(Optional.of(elmOcrExtractor));
        when(elmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(ocr);

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.ELM, null, OcrRetryMode.NONE));

        assertThat(outcome).isInstanceOf(CaptureOutcome.Rejected.class);
        assertThat(((CaptureOutcome.Rejected) outcome).errorCode()).isEqualTo(TelemetryErrorCode.WRONG_METER_SCREEN);
    }

    @Test
    @DisplayName("an OCR failure is rejected and recorded as an unreadable-image anomaly")
    void ocrFailureIsRejected() {
        bfmPhotosGoToTheDefaultProvider();
        when(bfmOcrExtractor.extractReading(IMAGE_URL, null)).thenThrow(new IllegalStateException("boom"));

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.BFM, null, OcrRetryMode.NONE));

        assertThat(outcome).isEqualTo(new CaptureOutcome.Rejected(
                TelemetryErrorCode.FLOW_VISION_FAILED,
                "Could not read meter value from image. Please retry with a clearer photo."));
        verifyUnreadableImageAnomaly("Unreadable image. OCR failed during extraction.");
    }

    @Test
    @DisplayName("a temporary OCR outage asks for a retry and records no anomaly")
    void ocrOutageAsksForARetry() {
        bfmPhotosGoToTheDefaultProvider();
        when(ocrReadingsRetryService.extractReading(bfmOcrExtractor, IMAGE_URL, null))
                .thenThrow(new OcrReadingsUnavailableException("circuit open", new RuntimeException("timeout")));

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.BFM, null, OcrRetryMode.RESILIENT));

        assertThat(outcome).isEqualTo(new CaptureOutcome.Retry(
                "Meter reading service is temporarily unavailable. Please try again shortly."));
        verifyNoInteractions(telemetryTenantRepository, telemetryEventPublisher);
    }

    @Test
    @DisplayName("the resilient mode reads through the retry layer, with the provider and settings of the tenant")
    void resilientModeGoesThroughTheRetryLayer() {
        OcrProviderSettings settings = new OcrProviderSettings("custom", "https://ocr.example.com", "key", "X-Key");
        when(ocrProviderResolver.resolve(TENANT_ID, ReadingChannel.BFM)).thenReturn(settings);
        when(ocrProviderRegistry.get(ReadingChannel.BFM, "custom")).thenReturn(Optional.of(tenantOcrExtractor));
        when(ocrReadingsRetryService.extractReading(tenantOcrExtractor, IMAGE_URL, settings))
                .thenReturn(readable("50", "0.9"));

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.BFM, null, OcrRetryMode.RESILIENT));

        assertThat(outcome).isInstanceOf(CaptureOutcome.Captured.class);
        verifyNoInteractions(bfmOcrExtractor, tenantOcrExtractor);
    }

    @Test
    @DisplayName("a tenant's own OCR provider is dispatched through the registry")
    void tenantProviderIsDispatchedThroughTheRegistry() {
        OcrProviderSettings settings = new OcrProviderSettings("custom", "https://ocr.example.com", "key", "X-Key");
        when(ocrProviderResolver.resolve(TENANT_ID, ReadingChannel.BFM)).thenReturn(settings);
        when(ocrProviderRegistry.get(ReadingChannel.BFM, "custom")).thenReturn(Optional.of(tenantOcrExtractor));
        when(tenantOcrExtractor.extractReading(IMAGE_URL, settings)).thenReturn(readable("50", "0.9"));

        CaptureOutcome outcome = capture.capture(input(ReadingChannel.BFM, null, OcrRetryMode.NONE));

        assertThat(outcome).isInstanceOf(CaptureOutcome.Captured.class);
        verify(bfmOcrExtractor, never()).extractReading(anyString(), any());
    }

    /**
     * Analytics keeps an anomaly's created_at on a repeat and dates it by that, so the same photo resent
     * on a later IST day needs its own id, or that day's rejection is dated, and counted, on the first.
     */
    @Test
    @DisplayName("the same photo keeps its anomaly id within an IST day and gets a new one on another day")
    void imageAnomalyCorrelationIdIsPerArrivalDay() {
        CaptureInput input = input(ReadingChannel.BFM, null, OcrRetryMode.NONE);
        LocalDate day = LocalDate.of(2026, 3, 1);
        String id = ImageReadingCapture.imageAnomalyCorrelationId(input, AnomalyConstants.TYPE_UNREADABLE_IMAGE, day);

        assertThat(ImageReadingCapture.imageAnomalyCorrelationId(input, AnomalyConstants.TYPE_UNREADABLE_IMAGE, day))
                .isEqualTo(id);
        assertThat(ImageReadingCapture.imageAnomalyCorrelationId(
                input, AnomalyConstants.TYPE_UNREADABLE_IMAGE, day.plusDays(1))).isNotEqualTo(id);
    }

    @Test
    @DisplayName("the image anomaly id's arrival day is the IST day of the published raisedAt")
    void imageAnomalyCorrelationIdArrivalDayMatchesRaisedAt() {
        bfmPhotosGoToTheDefaultProvider();
        when(bfmOcrExtractor.extractReading(IMAGE_URL, null)).thenReturn(null);
        CaptureInput input = input(ReadingChannel.BFM, null, OcrRetryMode.NONE);

        capture.capture(input);

        ArgumentCaptor<String> correlationId = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Instant> raisedAt = ArgumentCaptor.forClass(Instant.class);
        verify(telemetryEventPublisher).publishAnomalyRecorded(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                correlationId.capture(), any(), raisedAt.capture());
        assertThat(correlationId.getValue()).isEqualTo(ImageReadingCapture.imageAnomalyCorrelationId(
                input, AnomalyConstants.TYPE_UNREADABLE_IMAGE, LocalDate.ofInstant(raisedAt.getValue(), ReadingTime.ZONE)));
    }

    private void verifyUnreadableImageAnomaly(String reason) {
        verify(telemetryTenantRepository).createTenantAnomalyRecord(eq(SCHEMA), argThat(anomaly ->
                anomaly.userId() == OPERATOR_ID
                        && anomaly.schemeId() == SCHEME_ID
                        && anomaly.type() == AnomalyConstants.TYPE_UNREADABLE_IMAGE
                        && anomaly.status() == AnomalyConstants.STATUS_OPEN
                        && anomaly.retries() == 1
                        && anomaly.flowReadingId() == null
                        && reason.equals(anomaly.reason())));
        verify(telemetryEventPublisher).publishAnomalyRecorded(
                eq(TENANT_ID), eq(AnomalyConstants.TYPE_UNREADABLE_IMAGE), eq(OPERATOR_ID), eq(SCHEME_ID),
                isNull(), isNull(), isNull(), eq(1), isNull(), isNull(), eq(0), eq(reason),
                eq(AnomalyConstants.STATUS_OPEN), anyString(), isNull(), notNull());
    }

    private static OcrReadingResult readable(String reading, String confidence) {
        return OcrReadingResult.builder()
                .adjustedReading(new BigDecimal(reading))
                .qualityConfidence(new BigDecimal(confidence))
                .qualityStatus("GOOD")
                .correlationId("ocr-correlation")
                .build();
    }

    private static OcrReadingResult noMeter() {
        return OcrReadingResult.builder()
                .noMeter(true)
                .qualityStatus("NOMETER")
                .correlationId("ocr-correlation")
                .build();
    }

    private static CaptureInput input(ReadingChannel channel, String readingUnit, OcrRetryMode mode) {
        return new CaptureInput(SCHEMA, TENANT_ID, OPERATOR_ID, SCHEME_ID, channel, IMAGE_URL,
                null, readingUnit, false, mode);
    }
}
