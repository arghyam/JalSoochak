package org.arghyam.jalsoochak.telemetry.controller.webhook;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.arghyam.jalsoochak.telemetry.dto.requests.LocationReadingRequest;
import org.arghyam.jalsoochak.telemetry.dto.requests.ManualReadingRequest;
import org.arghyam.jalsoochak.telemetry.dto.requests.MeterChangeRequest;
import org.arghyam.jalsoochak.telemetry.dto.requests.MeterImageWebhookRequest;
import org.arghyam.jalsoochak.telemetry.dto.requests.UpdatedPreviousReadingRequest;
import org.arghyam.jalsoochak.telemetry.dto.response.CreateReadingResponse;
import org.arghyam.jalsoochak.telemetry.dto.response.ClosingResponse;
import org.arghyam.jalsoochak.telemetry.dto.response.IntroResponse;
import org.arghyam.jalsoochak.telemetry.service.ConversationMessageService;
import org.arghyam.jalsoochak.telemetry.service.MeterImageWorkflowService;
import org.arghyam.jalsoochak.telemetry.service.MeterReadingConversationService;
import org.arghyam.jalsoochak.telemetry.service.ReadingsAsyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Endpoint behaviour of the reading webhooks.
 *
 * <p>Every endpoint wraps its service call in a catch-all that returns a body the chatbot flow can
 * render instead of a stack trace — an unhandled 500 would strand the operator mid-flow. These tests
 * cover both the pass-through and that fallback for each route.</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ReadingWebhookController — endpoints")
class ReadingWebhookControllerTest {

    private static final String CONTACT = "919999900001";
    private static final RuntimeException BOOM = new IllegalStateException("downstream failure");

    @Mock
    private MeterImageWorkflowService imageWorkflowService;
    @Mock
    private MeterReadingConversationService meterWorkflowService;
    @Mock
    private ReadingsAsyncService readingsAsyncService;

    private ReadingWebhookController controller;

    private final IntroResponse okIntro = IntroResponse.builder().success(true).message("ok").build();
    private final CreateReadingResponse okReading =
            CreateReadingResponse.builder().success(true).message("recorded").schemeId(7L).build();

    @BeforeEach
    void setUp() {
        controller = new ReadingWebhookController(
                imageWorkflowService, meterWorkflowService, readingsAsyncService);
    }

    @Nested
    @DisplayName("POST /readings/whatsapp")
    class ReadingsWebhook {

        private MeterImageWebhookRequest request() {
            MeterImageWebhookRequest request = new MeterImageWebhookRequest();
            request.setContactId(CONTACT);
            return request;
        }

        @Test
        void acksImmediatelyAndHandsTheWorkToTheAsyncService() {
            MeterImageWebhookRequest request = request();

            var response = controller.receive(request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().isSuccess()).isTrue();
            assertThat(response.getBody().getStatus()).isEqualTo("accepted");
            assertThat(response.getBody().getJobId()).isNotBlank();
            verify(readingsAsyncService)
                    .enqueueProcessAndResume(same(request), eq(response.getBody().getJobId()));
            verify(imageWorkflowService, never()).processImage(any());
        }

        @Test
        void processesSynchronouslyWhenNoAsyncServiceIsWired() {
            var syncOnly = new ReadingWebhookController(imageWorkflowService, meterWorkflowService);
            when(imageWorkflowService.processImage(any())).thenReturn(okReading);

            var response = syncOnly.receive(request());

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            verify(imageWorkflowService).processImage(any());
        }

        @Test
        void stillAcksWhenSynchronousProcessingReportsFailure() {
            var syncOnly = new ReadingWebhookController(imageWorkflowService, meterWorkflowService);
            when(imageWorkflowService.processImage(any()))
                    .thenReturn(CreateReadingResponse.builder().success(false).message("rejected").build());

            assertThat(syncOnly.receive(request()).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        void stillAcksWhenSynchronousProcessingReturnsNothing() {
            var syncOnly = new ReadingWebhookController(imageWorkflowService, meterWorkflowService);
            when(imageWorkflowService.processImage(any())).thenReturn(null);

            assertThat(syncOnly.receive(request()).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        void returnsAnErrorAckWhenEnqueueingFails() {
            org.mockito.Mockito.doThrow(BOOM)
                    .when(readingsAsyncService).enqueueProcessAndResume(any(), anyString());

            var response = controller.receive(request());

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody().isSuccess()).isFalse();
            assertThat(response.getBody().getStatus()).isEqualTo("error");
            assertThat(response.getBody().getJobId()).isNull();
        }

        @Test
        void toleratesAMissingRequestBody() {
            var response = controller.receive(null);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        /** The scheme isn't known until the photo is processed, so the job id is what links the two lines. */
        @Test
        void theAcceptedLineCarriesTheJobIdAndNoScheme() {
            var jobId = new java.util.concurrent.atomic.AtomicReference<String>();

            List<ILoggingEvent> events = captureLogs(
                    () -> jobId.set(controller.receive(request()).getBody().getJobId()));

            assertThat(submissionLine(events))
                    .contains("status=ACCEPTED ", "phone=****0001 ", "jobId=" + jobId.get() + " ")
                    .doesNotContain("schemeId", CONTACT);
        }

        @Test
        void aPhotoProcessedSynchronouslyLogsItsScheme() {
            var syncOnly = new ReadingWebhookController(imageWorkflowService, meterWorkflowService);
            when(imageWorkflowService.processImage(any())).thenReturn(okReading);

            assertThat(submissionLine(captureLogs(() -> syncOnly.receive(request()))))
                    .contains("status=SUCCESS ", "schemeId=7 ");
        }

        @Test
        void aPhotoThatCannotBeQueuedIsLoggedAsFailed() {
            org.mockito.Mockito.doThrow(BOOM)
                    .when(readingsAsyncService).enqueueProcessAndResume(any(), anyString());

            assertThat(submissionLine(captureLogs(() -> controller.receive(request()))))
                    .contains("status=FAILED ", "phone=****0001 ", "message=\"downstream failure\"");
        }

        @Test
        void logsAMaskedEntrypointAndExposesTheRawContactIdOnlyAtDebug() {
            List<ILoggingEvent> events = captureLogs(() -> controller.receive(MeterImageWebhookRequest.builder()
                    .contactId("919999912345")
                    .mediaId("media-123")
                    .build()));

            assertThat(events)
                    .filteredOn(event -> event.getLevel() == Level.INFO)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .as("an entrypoint log for the image webhook, with no raw contactId at INFO")
                    .anyMatch(line -> line.contains("readings/whatsapp received") && line.contains("hasMediaId=true"))
                    .anyMatch(line -> line.contains("reading_submission api=/api/v1/telemetry/readings/whatsapp "))
                    .anyMatch(line -> line.startsWith("readings_whatsapp queued "))
                    .anyMatch(line -> line.startsWith("readings_whatsapp ack_response "))
                    .noneMatch(line -> line.contains("919999912345"));
            assertThat(events)
                    .filteredOn(event -> event.getLevel() == Level.DEBUG)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .as("the raw contactId, available at DEBUG only")
                    .anyMatch(line -> line.contains("919999912345"));
        }
    }

    @Nested
    @DisplayName("reading endpoints")
    class ReadingEndpoints {

        @Test
        void takeMeterReadingPassesThroughAndFallsBack() {
            MeterChangeRequest request = new MeterChangeRequest();
            request.setContactId(CONTACT);

            when(meterWorkflowService.takeMeterReadingMessage(any())).thenReturn(okIntro);
            assertThat(controller.takeMeterReading(request).getBody()).isSameAs(okIntro);

            when(meterWorkflowService.takeMeterReadingMessage(any())).thenThrow(BOOM);
            var fallback = controller.takeMeterReading(request);
            assertThat(fallback.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(fallback.getBody().getMessage()).isEqualTo("Take meter reading prompt could not be prepared.");
        }

        @Test
        void manualReadingPassesThroughTheServiceResponse() {
            ManualReadingRequest request = new ManualReadingRequest();
            request.setContactId(CONTACT);
            when(meterWorkflowService.manualReadingMessage(any())).thenReturn(okReading);

            assertThat(controller.manualReading(request).getBody()).isSameAs(okReading);
        }

        @Test
        void manualReadingLogsAFailedResponseWithoutChangingTheStatus() {
            ManualReadingRequest request = new ManualReadingRequest();
            request.setContactId(CONTACT);
            when(meterWorkflowService.manualReadingMessage(any()))
                    .thenReturn(CreateReadingResponse.builder().success(false).message("too low").build());

            assertThat(controller.manualReading(request).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        void manualReadingFallsBackWithARejectedEnvelope() {
            ManualReadingRequest request = new ManualReadingRequest();
            request.setContactId(CONTACT);
            when(meterWorkflowService.manualReadingMessage(any())).thenThrow(BOOM);

            var response = controller.manualReading(request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody().isSuccess()).isFalse();
            assertThat(response.getBody().getQualityStatus()).isEqualTo("REJECTED");
            assertThat(response.getBody().getCorrelationId()).isEqualTo(CONTACT);
            assertThat(response.getBody().getMessage()).isEqualTo("Manual reading could not be saved.");
        }

        @Test
        void locationPassesThroughAndFallsBack() {
            LocationReadingRequest request = new LocationReadingRequest();
            when(meterWorkflowService.locationReadingMessage(any())).thenReturn(okReading);
            assertThat(controller.location(request).getBody()).isSameAs(okReading);

            when(meterWorkflowService.locationReadingMessage(any())).thenThrow(BOOM);
            var response = controller.location(request);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody().getMessage()).isEqualTo("Location could not be saved.");
            assertThat(response.getBody().getQualityStatus()).isEqualTo("REJECTED");
        }

        @Test
        void updatePreviousReadingPassesThroughAndFallsBack() {
            UpdatedPreviousReadingRequest request = new UpdatedPreviousReadingRequest();
            request.setContactId(CONTACT);

            when(meterWorkflowService.updatePreviousReadingMessage(any())).thenReturn(okReading);
            assertThat(controller.updatedPreviousReading(request).getBody()).isSameAs(okReading);

            when(meterWorkflowService.updatePreviousReadingMessage(any())).thenThrow(BOOM);
            var response = controller.updatedPreviousReading(request);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody().getMessage()).isEqualTo("Previous reading could not be updated.");
        }

        @Test
        void updatePreviousReadingLogsANullServiceResponse() {
            UpdatedPreviousReadingRequest request = new UpdatedPreviousReadingRequest();
            request.setContactId(CONTACT);
            when(meterWorkflowService.updatePreviousReadingMessage(any())).thenReturn(null);

            assertThat(controller.updatedPreviousReading(request).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    @Test
    void manualReadingLogsTheResponsesScheme() {
        ManualReadingRequest request = new ManualReadingRequest();
        request.setContactId(CONTACT);
        when(meterWorkflowService.manualReadingMessage(any())).thenReturn(okReading);

        assertThat(submissionLine(captureLogs(() -> controller.manualReading(request))))
                .contains("api=/api/v1/telemetry/manual-reading ", "status=SUCCESS ", "phone=****0001 ", "schemeId=7 ")
                .doesNotContain(CONTACT);
    }

    @Test
    void updatePreviousReadingLogsTheSchemeOfARefusal() {
        UpdatedPreviousReadingRequest request = new UpdatedPreviousReadingRequest();
        request.setContactId(CONTACT);
        when(meterWorkflowService.updatePreviousReadingMessage(any()))
                .thenReturn(CreateReadingResponse.builder().success(false).message("too low").schemeId(7L).build());

        assertThat(submissionLine(captureLogs(() -> controller.updatedPreviousReading(request))))
                .contains("api=/api/v1/telemetry/update-previous-reading ", "status=FAILED ", "schemeId=7 ");
    }

    /** The one INFO audit line a submission leaves. */
    private static String submissionLine(List<ILoggingEvent> events) {
        List<String> lines = events.stream()
                .filter(event -> event.getLevel() == Level.INFO)
                .map(ILoggingEvent::getFormattedMessage)
                .filter(line -> line.startsWith("reading_submission "))
                .toList();
        assertThat(lines).hasSize(1);
        return lines.get(0);
    }

    /** Runs {@code action} with the controller's logger at DEBUG and returns what it logged. */
    private static List<ILoggingEvent> captureLogs(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(ReadingWebhookController.class);
        Level originalLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.setLevel(Level.DEBUG);
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(originalLevel);
        }
        return appender.list;
    }

    /**
     * Each WhatsApp-flow webhook step costs the operator 1–2 s, so a successful answer carries the
     * text of the screen that follows it: the image prompt after a location, the closing line after a
     * reading. The flow then sends one message instead of calling /intro or /closing.
     */
    @Nested
    @DisplayName("next-screen text on successful answers")
    class NextScreenText {

        @Mock
        private ConversationMessageService messageService;

        private ReadingWebhookController withMessages() {
            return new ReadingWebhookController(
                    imageWorkflowService, meterWorkflowService, readingsAsyncService, messageService);
        }

        @BeforeEach
        void stubTexts() {
            when(messageService.introMessage(any()))
                    .thenReturn(IntroResponse.builder().success(true).message("Hello, send a meter image.").build());
            when(messageService.closingMessage(any()))
                    .thenReturn(ClosingResponse.builder().success(true).message("Thank you.").build());
        }

        private LocationReadingRequest location() {
            return LocationReadingRequest.builder()
                    .contact(LocationReadingRequest.Contact.builder().phone(CONTACT).build())
                    .build();
        }

        private ManualReadingRequest manual() {
            ManualReadingRequest request = new ManualReadingRequest();
            request.setContactId(CONTACT);
            return request;
        }

        @Test
        void locationCarriesTheImagePrompt() {
            when(meterWorkflowService.locationReadingMessage(any())).thenReturn(okReading);

            assertThat(withMessages().location(location()).getBody().getIntroMessage())
                    .isEqualTo("Hello, send a meter image.");
        }

        @Test
        void aFailedLocationCarriesNoPrompt() {
            when(meterWorkflowService.locationReadingMessage(any()))
                    .thenReturn(CreateReadingResponse.builder().success(false).message("bad").build());

            assertThat(withMessages().location(location()).getBody().getIntroMessage()).isNull();
            verify(messageService, never()).introMessage(any());
        }

        @Test
        void manualReadingCarriesTheClosingLine() {
            when(meterWorkflowService.manualReadingMessage(any())).thenReturn(okReading);

            assertThat(withMessages().manualReading(manual()).getBody().getClosingMessage()).isEqualTo("Thank you.");
        }

        @Test
        void updatedPreviousReadingCarriesTheClosingLine() {
            UpdatedPreviousReadingRequest request = new UpdatedPreviousReadingRequest();
            request.setContactId(CONTACT);
            when(meterWorkflowService.updatePreviousReadingMessage(any())).thenReturn(okReading);

            assertThat(withMessages().updatedPreviousReading(request).getBody().getClosingMessage())
                    .isEqualTo("Thank you.");
        }

        @Test
        void aTextLookupFailureDoesNotSpoilTheAnswer() {
            when(meterWorkflowService.manualReadingMessage(any())).thenReturn(okReading);
            when(messageService.closingMessage(any())).thenThrow(new IllegalStateException("no config"));

            var response = withMessages().manualReading(manual());

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().isSuccess()).isTrue();
            assertThat(response.getBody().getClosingMessage()).isNull();
        }
    }
}
