package org.arghyam.jalsoochak.message.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.matches;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;

import org.arghyam.jalsoochak.message.channel.provider.ReportDeliveryMode;
import org.arghyam.jalsoochak.message.channel.provider.ReportSendOutcome;
import org.arghyam.jalsoochak.message.channel.provider.SmsSender;
import org.arghyam.jalsoochak.message.channel.provider.TenantChannelProviders;
import org.arghyam.jalsoochak.message.channel.provider.WhatsAppSendResult;
import org.arghyam.jalsoochak.message.channel.provider.WhatsAppSendStage;
import org.arghyam.jalsoochak.message.channel.provider.WhatsAppSender;
import org.arghyam.jalsoochak.message.channel.NudgeSendOutcome;
import org.arghyam.jalsoochak.message.channel.WhatsAppChannel;
import org.arghyam.jalsoochak.message.config.StorageProperties;
import org.arghyam.jalsoochak.message.dto.ReportSchemeRow;
import org.arghyam.jalsoochak.message.dto.TenantRef;
import org.arghyam.jalsoochak.message.dto.WeeklyReportKpis;
import org.arghyam.jalsoochak.message.dto.WeeklyReportOfficerRow;
import org.arghyam.jalsoochak.message.report.DefaultReportLayouts;
import org.arghyam.jalsoochak.message.report.ReportLayoutResolver;
import org.arghyam.jalsoochak.message.report.ResolvedReportLayout;
import org.arghyam.jalsoochak.message.report.catalog.ReportKind;
import org.arghyam.jalsoochak.message.report.layout.ReportLayout;
import org.arghyam.jalsoochak.message.repository.TenantReportLayoutRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.arghyam.jalsoochak.message.event.WhatsAppContactRegisteredEvent;
import org.arghyam.jalsoochak.message.exception.StorageException;
import org.arghyam.jalsoochak.message.kafka.KafkaProducer;
import org.arghyam.jalsoochak.message.storage.ObjectStorageService;
import org.arghyam.jalsoochak.message.storage.ReportPublisher;
import reactor.core.publisher.Mono;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.arghyam.jalsoochak.message.ledger.NotificationLedger;
import java.util.Set;
import org.arghyam.jalsoochak.message.ledger.NotificationType;
import org.arghyam.jalsoochak.message.ledger.LedgerRef;
import org.arghyam.jalsoochak.message.ledger.LedgerOutcome;
import org.arghyam.jalsoochak.message.ledger.LedgerEntry;
import org.arghyam.jalsoochak.message.ledger.LedgerChannel;
import org.arghyam.jalsoochak.message.ledger.DispatchStatus;
import org.arghyam.jalsoochak.message.channel.provider.SmsSendResult;
import org.arghyam.jalsoochak.message.channel.provider.ProviderAcceptance;

/**
 * Unit tests for {@link NotificationEventRouter}.
 *
 * <p>Verifies correct routing of NUDGE and ESCALATION events, skipping of
 * invalid payloads, and re-throwing of exceptions for Kafka retry/DLT.</p>
 */
@ExtendWith(MockitoExtension.class)
class NotificationEventRouterTest {

    @Mock
    private WhatsAppChannel whatsAppChannel;

    @Mock
    private WhatsAppSender whatsAppSender;

    @Mock
    private KafkaProducer kafkaProducer;

    @Mock
    private EscalationPdfService escalationPdfService;

    @Mock
    private DailyReportPdfService dailyReportPdfService;

    @Mock
    private WeeklyReportPdfService weeklyReportPdfService;

    /** The real built-in layouts, so each report is rendered with the one its role gets in production. */
    private final DefaultReportLayouts defaultReportLayouts = new DefaultReportLayouts(new ObjectMapper());

    /** The tenant's stored report layout config. Unstubbed it has none, like every tenant until one is set. */
    @Mock
    private TenantReportLayoutRepository reportLayoutRepository;

    /** Where the real resolver counts a tenant config it could not use. */
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    /** The store of record, behind the real {@link ReportPublisher} each test runs with. */
    @Mock
    private ObjectStorageService objectStorageService;

    /** The external delivery store, for the tests that switch it on with {@link #withDeliveryStore()}. */
    @Mock
    private ObjectStorageService deliveryStore;

    /** The shipped defaults, so escalations upload to {@code escalation-reports}. */
    @Spy
    private StorageProperties storageProperties = new StorageProperties();

    @Mock
    private MessageTemplateService messageTemplateService;

    @Mock
    private AccountEmailService accountEmailService;

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private TenantChannelProviders channelProviders;

    /**
     * The sender {@code channelProviders} hands back. Every existing SMS assertion below is
     * unchanged, which is the point: the router asks for a sender per event now instead of holding
     * one, and does the same thing with it.
     */
    @Mock
    private SmsSender smsSender;

    @Mock
    private PiiEncryptionService piiEncryptionService;

    @Mock
    private TenantRefResolver tenantRefResolver;

    /** The delivery ledger. Never throws by contract, so a mock that records nothing stands in for it. */
    @Mock
    private NotificationLedger ledger;

    @InjectMocks
    private NotificationEventRouter router;

    @TempDir
    Path tempDir;

    /** A send the provider accepted, with a message id for the delivery ledger to follow up. */
    private static final ReportSendOutcome ACCEPTED_SEND =
            ReportSendOutcome.accepted(new WhatsAppSendResult("msg-1", "tpl-1", null));

    /** A send the provider rejected at the send stage. */
    private static final ReportSendOutcome FAILED_SEND =
            ReportSendOutcome.failed(WhatsAppSendStage.SEND, "error", "rejected");

    private static final SmsSendResult SMS_ACCEPTED =
            SmsSendResult.accepted(ProviderAcceptance.of("sms-uuid-1", "queued"));

    private static final SmsSendResult SMS_REJECTED = SmsSendResult.rejected("400", "rejected");

    /** Bytes of the stand-in PDF the stubbed PDF services leave on disk. */
    private static final byte[] PDF_BYTES = "%PDF-1.4 test".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final String UUID_V4 = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";

    @BeforeEach
    void setUp() {
        // Inject real ObjectMapper and configure report dir via ReflectionTestUtils
        ReflectionTestUtils.setField(router, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(router, "reportDir", tempDir.toString() + "/");
        ReflectionTestUtils.setField(router, "baseUrl", "https://example.com");
        // A real publisher over the mocked store, so the upload assertions below still see each call.
        ReflectionTestUtils.setField(router, "reportPublisher", new ReportPublisher(objectStorageService));
        // The real resolver over the mocked config row, so a tenant with no config gets the built-ins.
        ReflectionTestUtils.setField(router, "reportLayoutResolver", new ReportLayoutResolver(reportLayoutRepository,
                defaultReportLayouts, new ObjectMapper(), meters, ENV_DASHBOARD_URL, "", ENV_DASHBOARD_URL, ""));
        lenient().when(piiEncryptionService.hmac(anyString()))
                .thenAnswer(inv -> "hash_" + inv.getArgument(0, String.class));
        // Default: pass the halves through unresolved. Tests that care stub a full resolution.
        lenient().when(tenantRefResolver.resolve(any(), any()))
                .thenAnswer(inv -> new TenantRef(inv.getArgument(0), inv.getArgument(1)));
        // Default: one sender for every tenant, as it is while the flag is off.
        lenient().when(channelProviders.smsFor(any())).thenReturn(smsSender);
    }

    /**
     * Stubs the operator lookup by phone that the welcome and language-update handlers share: the lookup
     * by phone hash finds nothing, and the one by phone answers {@code returnList}.
     */
    @SuppressWarnings("unchecked")
    private void stubContactLookup(String tenantCode, String phone,
                                   List<NotificationEventRouter.UserContactInfo> returnList) {
        when(jdbcTemplate.query(
                argThat(sql -> sql != null
                        && sql.contains("FROM tenant_" + tenantCode + ".user_table")
                        && sql.contains("WHERE phone_number_hash = ?")),
                any(RowMapper.class),
                org.mockito.ArgumentMatchers.<Object>any()))
                .thenReturn(List.of());
        when(jdbcTemplate.query(
                argThat(sql -> sql != null
                        && sql.contains("FROM tenant_" + tenantCode + ".user_table")
                        && sql.contains("WHERE phone_number = ?")
                        && sql.contains("title")),
                any(RowMapper.class),
                eq(phone)))
                .thenReturn(returnList);
    }

    /** Makes the operator lookup by phone hash fail, as a database error would. */
    @SuppressWarnings("unchecked")
    private void stubHashLookupFailure(String tenantCode) {
        when(jdbcTemplate.query(
                argThat(sql -> sql != null
                        && sql.contains("FROM tenant_" + tenantCode + ".user_table")
                        && sql.contains("WHERE phone_number_hash = ?")),
                any(RowMapper.class),
                org.mockito.ArgumentMatchers.<Object>any()))
                .thenThrow(new org.springframework.dao.QueryTimeoutException("lookup timed out"));
    }

    // ──────────────────────────────── NUDGE ────────────────────────────────────

    @Test
    void route_sendsNudge_usingStoredContactId_whenPresent() {
        when(whatsAppChannel.sendNudgeViaFlow(anyLong(), anyString(), anyString())).thenReturn(NudgeSendOutcome.SENT);

        router.route("""
                {"eventType":"NUDGE","recipientPhone":"919876543210",
                 "operatorName":"Ramesh","schemeId":"1","tenantId":1,"languageId":0,
                 "userId":10,"whatsappConnectionId":42,"tenantSchema":"tenant_mp"}
                """);

        verify(whatsAppChannel).sendNudgeViaFlow(eq(42L), eq("Ramesh"), anyString());
        verify(whatsAppSender, never()).optIn(anyString());
        verify(kafkaProducer, never()).publishJson(anyString(), any());
        verifyNoInteractions(escalationPdfService, objectStorageService, messageTemplateService);
    }

    @Test
    void route_fallsBackToOptIn_andPublishesEvent_whenNoStoredContactId() {
        when(whatsAppSender.optIn("919876543210")).thenReturn(99L);
        when(whatsAppChannel.sendNudgeViaFlow(anyLong(), anyString(), anyString())).thenReturn(NudgeSendOutcome.SENT);

        router.route("""
                {"eventType":"NUDGE","recipientPhone":"919876543210",
                 "operatorName":"Ramesh","schemeId":"1","tenantId":1,"languageId":0,
                 "userId":10,"whatsappConnectionId":0,"tenantSchema":"tenant_mp"}
                """);

        verify(whatsAppSender).optIn("919876543210");
        verify(whatsAppChannel).sendNudgeViaFlow(eq(99L), eq("Ramesh"), anyString());
        verify(kafkaProducer).publishJson(eq("common-topic"), argThat(event -> {
            String s = event.toString();
            return s.contains("WHATSAPP_CONTACT_REGISTERED") && s.contains("99");
        }));
    }

    @Test
    void route_skipsNudge_whenPhoneIsBlank() {
        router.route("""
                {"eventType":"NUDGE","recipientPhone":"","operatorName":"Op","tenantId":1,"languageId":0}
                """);

        verifyNoInteractions(whatsAppChannel, whatsAppSender);
    }

    @Test
    void route_usesDefaultOperatorName_whenOperatorNameAbsent() {
        when(whatsAppSender.optIn(anyString())).thenReturn(55L);
        when(whatsAppChannel.sendNudgeViaFlow(anyLong(), anyString(), anyString())).thenReturn(NudgeSendOutcome.SENT);

        router.route("""
                {"eventType":"NUDGE","recipientPhone":"911234567890","tenantId":1}
                """);

        verify(whatsAppChannel).sendNudgeViaFlow(anyLong(), eq("Operator"), anyString());
    }

    @Test
    void route_isCaseInsensitive_forNudgeEventType() {
        when(whatsAppSender.optIn(anyString())).thenReturn(55L);
        when(whatsAppChannel.sendNudgeViaFlow(anyLong(), anyString(), anyString())).thenReturn(NudgeSendOutcome.SENT);

        router.route("""
                {"eventType":"nudge","recipientPhone":"919999999999","operatorName":"Op","tenantId":1}
                """);

        verify(whatsAppChannel).sendNudgeViaFlow(anyLong(), anyString(), anyString());
    }

    // ──────────────────────────── ESCALATION ───────────────────────────────────

    @Test
    void route_generatesAndSendsEscalation_usingStoredContactId_whenPresent() throws Exception {
        when(escalationPdfService.generate(anyList(), anyInt(), anyString(), anyString(), anyString())).thenAnswer(inv -> escalationPdf("report.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/report.pdf"));
        when(whatsAppChannel.sendDocumentForOutcome(anyLong(), anyString())).thenReturn(ACCEPTED_SEND);

        router.route("""
                {"eventType":"ESCALATION","officerPhone":"919876500000","officerName":"DO Singh",
                 "escalationLevel":2,"tenantId":1,"officerLanguageId":1,
                 "officerId":20,"officerWhatsappConnectionId":77,"tenantSchema":"tenant_mp",
                 "officerUserType":"JE","correlationId":"corr-stored",
                 "operators":[{"name":"Op A","phoneNumber":"911111111111","schemeName":"S1",
                               "schemeId":"1","soName":"SO X","consecutiveDaysMissed":8,
                               "lastRecordedBfmDate":"2024-01-01"}]}
                """);

        verify(escalationPdfService).generate(anyList(), eq(2), eq("DO Singh"), eq("JE"), eq("corr-stored"));
        // Escalations stay in their single bucket, under a random folder like every report.
        verify(objectStorageService).ensureBucket("escalation-reports");
        verify(objectStorageService).upload(eq("escalation-reports"), matches(UUID_V4 + "/report\\.pdf"),
                any(InputStream.class), eq((long) PDF_BYTES.length), eq("application/pdf"));
        verify(whatsAppChannel).sendDocumentForOutcome(eq(77L), eq("https://storage.example.org/report.pdf"));
        verify(whatsAppSender, never()).optIn(anyString());
        verify(kafkaProducer, never()).publishJson(anyString(), any());
    }

    @Test
    void route_passesEmptyOfficerUserType_toGeneratePdf_whenFieldAbsentInPayload() throws Exception {
        when(escalationPdfService.generate(anyList(), anyInt(), anyString(), anyString(), anyString())).thenAnswer(inv -> escalationPdf("report.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/report.pdf"));
        when(whatsAppChannel.sendDocumentForOutcome(anyLong(), anyString())).thenReturn(ACCEPTED_SEND);

        router.route("""
                {"eventType":"ESCALATION","officerPhone":"919876500000","officerName":"DO Singh",
                 "escalationLevel":2,"tenantId":1,"officerLanguageId":1,
                 "officerId":20,"officerWhatsappConnectionId":77,"tenantSchema":"tenant_mp",
                 "correlationId":"corr-no-type",
                 "operators":[{"name":"Op A","phoneNumber":"911111111111","schemeName":"S1",
                               "schemeId":"1","soName":"SO X","consecutiveDaysMissed":8,
                               "lastRecordedBfmDate":"2024-01-01"}]}
                """);

        verify(escalationPdfService).generate(anyList(), eq(2), eq("DO Singh"), eq(""), eq("corr-no-type"));
    }

    @Test
    void route_passesEmptyCorrelationId_toGeneratePdf_whenFieldAbsentInPayload() throws Exception {
        when(escalationPdfService.generate(anyList(), anyInt(), anyString(), anyString(), eq(""))).thenAnswer(inv -> escalationPdf("report.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/report.pdf"));
        when(whatsAppChannel.sendDocumentForOutcome(anyLong(), anyString())).thenReturn(ACCEPTED_SEND);

        router.route("""
                {"eventType":"ESCALATION","officerPhone":"919876500000","officerName":"DO Singh",
                 "escalationLevel":2,"tenantId":1,"officerLanguageId":1,
                 "officerId":20,"officerWhatsappConnectionId":77,"tenantSchema":"tenant_mp",
                 "officerUserType":"JE",
                 "operators":[{"name":"Op A","phoneNumber":"911111111111","schemeName":"S1",
                               "schemeId":"1","soName":"SO X","consecutiveDaysMissed":8,
                               "lastRecordedBfmDate":"2024-01-01"}]}
                """);

        verify(escalationPdfService).generate(anyList(), eq(2), eq("DO Singh"), eq("JE"), eq(""));
    }

    @Test
    void route_fallsBackToOptIn_andPublishesEvent_forEscalation_whenNoStoredContactId() throws Exception {
        when(escalationPdfService.generate(anyList(), anyInt(), anyString(), anyString(), anyString())).thenAnswer(inv -> escalationPdf("r.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/r.pdf"));
        when(whatsAppSender.optIn("919876500000")).thenReturn(88L);
        when(whatsAppChannel.sendDocumentForOutcome(anyLong(), anyString())).thenReturn(ACCEPTED_SEND);

        router.route("""
                {"eventType":"ESCALATION","officerPhone":"919876500000","officerName":"DO Singh",
                 "escalationLevel":1,"tenantId":1,"officerLanguageId":1,
                 "officerId":20,"officerWhatsappConnectionId":0,"tenantSchema":"tenant_mp",
                 "operators":[{"name":"Op A","phoneNumber":"911111111111","schemeName":"S1",
                               "schemeId":"1","soName":"SO X","consecutiveDaysMissed":4,
                               "lastRecordedBfmDate":"2024-01-01"}]}
                """);

        verify(whatsAppSender).optIn("919876500000");
        verify(whatsAppChannel).sendDocumentForOutcome(eq(88L), anyString());
        verify(kafkaProducer).publishJson(eq("common-topic"), argThat(event -> {
            String s = event.toString();
            return s.contains("WHATSAPP_CONTACT_REGISTERED") && s.contains("88");
        }));
    }

    @Test
    void route_skipsEscalation_whenOfficerPhoneIsBlank() throws Exception {
        router.route("""
                {"eventType":"ESCALATION","officerPhone":"","officerName":"DO","escalationLevel":1,
                 "tenantId":1,"officerLanguageId":0,
                 "operators":[{"name":"Op","phoneNumber":"911111111111","schemeName":"S","schemeId":"1",
                               "soName":"SO","consecutiveDaysMissed":5,"lastRecordedBfmDate":"2024-01-01"}]}
                """);

        verifyNoInteractions(escalationPdfService, objectStorageService, whatsAppChannel);
    }

    @Test
    void route_skipsEscalation_whenOperatorsListIsEmpty() {
        router.route("""
                {"eventType":"ESCALATION","officerPhone":"919876500001","officerName":"DO",
                 "escalationLevel":1,"tenantId":1,"officerLanguageId":0,"operators":[]}
                """);

        verifyNoInteractions(escalationPdfService, objectStorageService, whatsAppChannel);
    }

    @Test
    void route_isCaseInsensitive_forEscalationEventType() throws Exception {
        when(escalationPdfService.generate(anyList(), anyInt(), anyString(), anyString(), eq("corr-case"))).thenAnswer(inv -> escalationPdf("r.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/r.pdf"));
        when(whatsAppSender.optIn(anyString())).thenReturn(11L);
        when(whatsAppChannel.sendDocumentForOutcome(anyLong(), anyString())).thenReturn(ACCEPTED_SEND);

        router.route("""
                {"eventType":"escalation","officerPhone":"919876500002","officerName":"DO",
                 "escalationLevel":1,"tenantId":1,"officerLanguageId":0,"correlationId":"corr-case",
                 "operators":[{"name":"Op","phoneNumber":"911111111112","schemeName":"S","schemeId":"1",
                               "soName":"SO","consecutiveDaysMissed":4,"lastRecordedBfmDate":"2024-01-01"}]}
                """);

        verify(whatsAppChannel).sendDocumentForOutcome(anyLong(), anyString());
    }

    // ───────────────────────────── error handling ──────────────────────────────

    @Test
    void route_ignoresUnknownEventType_silently() {
        router.route("""
                {"eventType":"SOME_UNKNOWN_TYPE","data":"irrelevant"}
                """);

        verifyNoInteractions(whatsAppChannel, escalationPdfService, objectStorageService);
    }

    @Test
    void route_rethrowsForKafkaRetry_whenNudgeDefinitelyWasNotSent() {
        when(whatsAppChannel.sendNudgeViaFlow(anyLong(), anyString(), anyString()))
                .thenReturn(NudgeSendOutcome.NOT_SENT);

        assertThatThrownBy(() -> router.route("""
                {"eventType":"NUDGE","operatorName":"Op","tenantId":1,"whatsappConnectionId":42}
                """))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Notification event processing failed");
    }

    @Test
    void route_acksWithoutRetry_whenNudgeOutcomeIsUnknown() {
        // A retry would start the flow again and send the operator a second identical nudge.
        when(whatsAppChannel.sendNudgeViaFlow(anyLong(), anyString(), anyString()))
                .thenReturn(NudgeSendOutcome.UNKNOWN);

        router.route("""
                {"eventType":"NUDGE","operatorName":"Op","tenantId":1,"whatsappConnectionId":42}
                """);

        verify(whatsAppChannel).sendNudgeViaFlow(eq(42L), eq("Op"), anyString());
    }

    @Test
    void route_formatsNudgeDateFromEvent_notFromTheServerClock() {
        when(whatsAppChannel.sendNudgeViaFlow(anyLong(), anyString(), anyString())).thenReturn(NudgeSendOutcome.SENT);

        router.route("""
                {"eventType":"NUDGE","operatorName":"Op","tenantId":1,"whatsappConnectionId":42,
                 "nudgeDate":"2026-09-30"}
                """);

        verify(whatsAppChannel).sendNudgeViaFlow(42L, "Op", "30 September 2026");
    }

    @Test
    void route_fallsBackToIstToday_whenNudgeDateMissingOrMalformed() {
        when(whatsAppChannel.sendNudgeViaFlow(anyLong(), anyString(), anyString())).thenReturn(NudgeSendOutcome.SENT);
        String istToday = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"))
                .format(java.time.format.DateTimeFormatter.ofPattern("dd MMMM yyyy", java.util.Locale.ENGLISH));

        router.route("""
                {"eventType":"NUDGE","operatorName":"Op","tenantId":1,"whatsappConnectionId":42,
                 "nudgeDate":"not-a-date"}
                """);

        verify(whatsAppChannel).sendNudgeViaFlow(42L, "Op", istToday);
    }

    @Test
    void route_rethrowsException_forKafkaRetry_whenNudgeChannelThrows() {
        when(whatsAppSender.optIn(anyString())).thenReturn(55L);
        when(whatsAppChannel.sendNudgeViaFlow(anyLong(), anyString(), anyString()))
                .thenThrow(new RuntimeException("provider unreachable"));

        assertThatThrownBy(() -> router.route("""
                {"eventType":"NUDGE","recipientPhone":"919000000001","operatorName":"Op","tenantId":1}
                """))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Notification event processing failed");
    }

    @Test
    void route_rethrowsException_forKafkaRetry_whenPdfGenerationFails() throws Exception {
        when(escalationPdfService.generate(anyList(), anyInt(), anyString(), anyString(), eq("corr-pdf-fail")))
                .thenThrow(new RuntimeException("PDF write failed"));

        assertThatThrownBy(() -> router.route("""
                {"eventType":"ESCALATION","officerPhone":"919876500003","officerName":"DO",
                 "escalationLevel":1,"tenantId":1,"officerLanguageId":0,"correlationId":"corr-pdf-fail",
                 "operators":[{"name":"Op","phoneNumber":"911111111113","schemeName":"S","schemeId":"1",
                               "soName":"SO","consecutiveDaysMissed":4,"lastRecordedBfmDate":"2024-01-01"}]}
                """))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Notification event processing failed");
    }

    @Test
    void route_rethrowsException_forKafkaRetry_whenStorageUploadFails() throws Exception {
        when(escalationPdfService.generate(anyList(), anyInt(), anyString(), anyString(), eq("corr-upload-fail"))).thenAnswer(inv -> escalationPdf("r.pdf"));
        doThrow(new StorageException("Upload failed for key: r.pdf"))
                .when(objectStorageService).upload(anyString(), anyString(), any(InputStream.class), anyLong(), anyString());

        assertThatThrownBy(() -> router.route("""
                {"eventType":"ESCALATION","officerPhone":"919876500004","officerName":"DO",
                 "escalationLevel":1,"tenantId":1,"officerLanguageId":0,"correlationId":"corr-upload-fail",
                 "operators":[{"name":"Op","phoneNumber":"911111111114","schemeName":"S","schemeId":"1",
                               "soName":"SO","consecutiveDaysMissed":4,"lastRecordedBfmDate":"2024-01-01"}]}
                """))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Notification event processing failed");
    }

    // ───────────────────────── STAFF_SYNC_COMPLETED ────────────────────────────

    @Test
    void route_onboardsAllOperators_forValidStaffSyncEvent_andPublishesContactRegisteredEvents() {
        when(whatsAppChannel.onboardOperator("919876543210", 2)).thenReturn(42L);
        when(whatsAppChannel.onboardOperator("919123456789", 2)).thenReturn(43L);

        router.route("""
                {"eventType":"STAFF_SYNC_COMPLETED","tenantCode":"MP","tenantId":1,
                 "whatsappLanguageId":"2","tenantSchema":"tenant_mp",
                 "pumpOperators":[{"userId":10,"phone":"919876543210"},{"userId":11,"phone":"919123456789"}]}
                """);

        verify(whatsAppChannel).onboardOperator("919876543210", 2);
        verify(whatsAppChannel).onboardOperator("919123456789", 2);
        verify(kafkaProducer, times(2)).publishJson(eq("common-topic"), any());
        verifyNoInteractions(escalationPdfService, objectStorageService, messageTemplateService);
    }

    @Test
    void route_skipsStaffSync_whenOperatorsArrayIsEmpty() {
        router.route("""
                {"eventType":"STAFF_SYNC_COMPLETED","tenantCode":"MP","tenantId":1,
                 "whatsappLanguageId":"2","tenantSchema":"tenant_mp","pumpOperators":[]}
                """);

        verifyNoInteractions(whatsAppChannel);
    }

    @Test
    void route_skipsStaffSync_whenLanguageIdIsZero() {
        router.route("""
                {"eventType":"STAFF_SYNC_COMPLETED","tenantCode":"MP","tenantId":1,
                 "whatsappLanguageId":"0","tenantSchema":"tenant_mp",
                 "pumpOperators":[{"userId":10,"phone":"919876543210"}]}
                """);

        verifyNoInteractions(whatsAppChannel);
    }

    @Test
    void route_skipsStaffSync_whenLanguageIdIsMissing() {
        router.route("""
                {"eventType":"STAFF_SYNC_COMPLETED","tenantCode":"MP","tenantId":1,
                 "tenantSchema":"tenant_mp","pumpOperators":[{"userId":10,"phone":"919876543210"}]}
                """);

        verifyNoInteractions(whatsAppChannel);
    }

    @Test
    void route_rethrowsException_whenAllStaffSyncOnboardingsFail() {
        doThrow(new RuntimeException("provider error"))
                .when(whatsAppChannel).onboardOperator(anyString(), anyInt());

        assertThatThrownBy(() -> router.route("""
                {"eventType":"STAFF_SYNC_COMPLETED","tenantCode":"MP","tenantId":1,
                 "whatsappLanguageId":"2","tenantSchema":"tenant_mp",
                 "pumpOperators":[{"userId":10,"phone":"919876543210"},{"userId":11,"phone":"919123456789"}]}
                """))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Notification event processing failed");
    }

    @Test
    void route_rethrowsException_whenPartialStaffSyncOnboardingFails() {
        doThrow(new RuntimeException("provider error"))
                .when(whatsAppChannel).onboardOperator(eq("919876543210"), anyInt());
        when(whatsAppChannel.onboardOperator(eq("919123456789"), anyInt())).thenReturn(43L);

        assertThatThrownBy(() -> router.route("""
                {"eventType":"STAFF_SYNC_COMPLETED","tenantCode":"MP","tenantId":1,
                 "whatsappLanguageId":"2","tenantSchema":"tenant_mp",
                 "pumpOperators":[{"userId":10,"phone":"919876543210"},{"userId":11,"phone":"919123456789"}]}
                """))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Notification event processing failed");

        verify(whatsAppChannel).onboardOperator("919876543210", 2);
        verify(whatsAppChannel).onboardOperator("919123456789", 2);
    }

    @Test
    void route_rethrowsException_onMalformedJson() {
        assertThatThrownBy(() -> router.route("{not valid json"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Notification event processing failed");
    }

    // ───────────────────────── SEND_INVITE_EMAIL ───────────────────────────────

    @Test
    void route_dispatchesInviteEmail_forValidEvent() {
        router.route("""
                {"eventType":"SEND_INVITE_EMAIL","to":"op@tenant.in",
                 "name":"Mohan","role":"NEW_ROLE",
                 "inviteLink":"https://app.jalsoochak.in/activate?token=abc","expiryHours":24}
                """);

        verify(accountEmailService).sendInviteEmail(eq(TenantRef.NONE),
                eq("op@tenant.in"), eq("Mohan"), eq("NEW_ROLE"),
                eq("https://app.jalsoochak.in/activate?token=abc"), eq(24), any());
        verify(kafkaProducer, never()).publishJson(anyString(), any());
    }

    @Test
    void route_isCaseInsensitive_forInviteEmailEventType() {
        router.route("""
                {"eventType":"send_invite_email","to":"op@tenant.in","name":"Dev",
                 "role":"FIELD_OFFICER","inviteLink":"https://link","expiryHours":12}
                """);

        verify(accountEmailService).sendInviteEmail(any(), anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void route_routesToDlt_whenInviteEmailMissingToField() {
        router.route("""
                {"eventType":"SEND_INVITE_EMAIL","name":"Dev",
                 "inviteLink":"https://link","expiryHours":24}
                """);

        verify(accountEmailService, never()).sendInviteEmail(any(), anyString(), anyString(), anyString(), anyString(), anyInt());
        verify(kafkaProducer).publishJson(eq("account-email-dlt"), argThat(payload -> {
            String s = payload.toString();
            return s.contains("ACCOUNT_EMAIL_FAILED") && s.contains("missing_to");
        }));
    }

    @Test
    void route_routesToDlt_whenInviteEmailMissingInviteLink() {
        router.route("""
                {"eventType":"SEND_INVITE_EMAIL","to":"admin@state.gov","name":"Dev",
                 "role":"STATE_ADMIN","expiryHours":24}
                """);

        verify(accountEmailService, never()).sendInviteEmail(any(), anyString(), anyString(), anyString(), anyString(), anyInt());
        verify(kafkaProducer).publishJson(eq("account-email-dlt"), argThat(payload -> {
            String s = payload.toString();
            return s.contains("ACCOUNT_EMAIL_FAILED") && s.contains("missing_invite_link");
        }));
    }

    @Test
    void route_routesToDlt_whenInviteEmailSmtpFails() {
        doThrow(new RuntimeException("SMTP down"))
                .when(accountEmailService).sendInviteEmail(any(), anyString(), anyString(), anyString(), anyString(), anyInt(), any());

        router.route("""
                {"eventType":"SEND_INVITE_EMAIL","to":"op@tenant.in","name":"Dev",
                 "role":"NEW_ROLE","inviteLink":"https://link","expiryHours":24}
                """);

        verify(kafkaProducer).publishJson(eq("account-email-dlt"), argThat(payload -> {
            String s = payload.toString();
            return s.contains("ACCOUNT_EMAIL_FAILED") && s.contains("email_delivery_error");
        }));
    }

    // ──────────────────────── SEND_REINVITE_EMAIL ──────────────────────────────

    @Test
    void route_dispatchesReinviteEmail_forValidEvent() {
        router.route("""
                {"eventType":"SEND_REINVITE_EMAIL","to":"op@tenant.in",
                 "name":"Sunita","inviteLink":"https://app.jalsoochak.in/activate?token=re","expiryHours":72}
                """);

        verify(accountEmailService).sendReinviteEmail(eq(TenantRef.NONE),
                eq("op@tenant.in"), eq("Sunita"),
                eq("https://app.jalsoochak.in/activate?token=re"), eq(72), any());
        verify(kafkaProducer, never()).publishJson(anyString(), any());
    }

    @Test
    void route_routesToDlt_whenReinviteEmailMissingToField() {
        router.route("""
                {"eventType":"SEND_REINVITE_EMAIL","name":"Sunita",
                 "inviteLink":"https://link","expiryHours":72}
                """);

        verify(accountEmailService, never()).sendReinviteEmail(any(), anyString(), anyString(), anyString(), anyInt());
        verify(kafkaProducer).publishJson(eq("account-email-dlt"), argThat(payload -> {
            String s = payload.toString();
            return s.contains("ACCOUNT_EMAIL_FAILED") && s.contains("missing_to");
        }));
    }

    @Test
    void route_routesToDlt_whenReinviteEmailMissingInviteLink() {
        router.route("""
                {"eventType":"SEND_REINVITE_EMAIL","to":"op@tenant.in",
                 "name":"Sunita","expiryHours":72}
                """);

        verify(accountEmailService, never()).sendReinviteEmail(any(), anyString(), anyString(), anyString(), anyInt());
        verify(kafkaProducer).publishJson(eq("account-email-dlt"), argThat(payload -> {
            String s = payload.toString();
            return s.contains("ACCOUNT_EMAIL_FAILED") && s.contains("missing_invite_link");
        }));
    }

    @Test
    void route_routesToDlt_whenReinviteEmailSmtpFails() {
        doThrow(new RuntimeException("SMTP down"))
                .when(accountEmailService).sendReinviteEmail(any(), anyString(), anyString(), anyString(), anyInt(), any());

        router.route("""
                {"eventType":"SEND_REINVITE_EMAIL","to":"op@tenant.in","name":"Sunita",
                 "inviteLink":"https://link","expiryHours":72}
                """);

        verify(kafkaProducer).publishJson(eq("account-email-dlt"), argThat(payload -> {
            String s = payload.toString();
            return s.contains("ACCOUNT_EMAIL_FAILED") && s.contains("email_delivery_error");
        }));
    }

    // ─────────────────────── SEND_PASSWORD_RESET_EMAIL ─────────────────────────

    @Test
    void route_dispatchesPasswordResetEmail_forValidEvent() {
        router.route("""
                {"eventType":"SEND_PASSWORD_RESET_EMAIL","to":"user@example.com",
                 "resetLink":"https://app.jalsoochak.in/reset?token=r1","expiryMinutes":30}
                """);

        verify(accountEmailService).sendPasswordResetEmail(eq(TenantRef.NONE),
                eq("user@example.com"), eq("https://app.jalsoochak.in/reset?token=r1"), eq(30), any());
        verify(kafkaProducer, never()).publishJson(anyString(), any());
    }

    @Test
    void route_isCaseInsensitive_forPasswordResetEmailEventType() {
        router.route("""
                {"eventType":"send_password_reset_email","to":"user@example.com",
                 "resetLink":"https://link","expiryMinutes":15}
                """);

        verify(accountEmailService).sendPasswordResetEmail(any(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void route_routesToDlt_whenPasswordResetEmailMissingToField() {
        router.route("""
                {"eventType":"SEND_PASSWORD_RESET_EMAIL",
                 "resetLink":"https://link","expiryMinutes":30}
                """);

        verify(accountEmailService, never()).sendPasswordResetEmail(any(), anyString(), anyString(), anyInt());
        verify(kafkaProducer).publishJson(eq("account-email-dlt"), argThat(payload -> {
            String s = payload.toString();
            return s.contains("ACCOUNT_EMAIL_FAILED") && s.contains("missing_to");
        }));
    }

    @Test
    void route_routesToDlt_whenPasswordResetEmailMissingResetLink() {
        router.route("""
                {"eventType":"SEND_PASSWORD_RESET_EMAIL","to":"user@example.com","expiryMinutes":30}
                """);

        verify(accountEmailService, never()).sendPasswordResetEmail(any(), anyString(), anyString(), anyInt());
        verify(kafkaProducer).publishJson(eq("account-email-dlt"), argThat(payload -> {
            String s = payload.toString();
            return s.contains("ACCOUNT_EMAIL_FAILED") && s.contains("missing_reset_link");
        }));
    }

    @Test
    void route_routesToDlt_whenPasswordResetEmailSmtpFails() {
        doThrow(new RuntimeException("SMTP down"))
                .when(accountEmailService).sendPasswordResetEmail(any(), anyString(), anyString(), anyInt(), any());

        router.route("""
                {"eventType":"SEND_PASSWORD_RESET_EMAIL","to":"user@example.com",
                 "resetLink":"https://link","expiryMinutes":30}
                """);

        verify(kafkaProducer).publishJson(eq("account-email-dlt"), argThat(payload -> {
            String s = payload.toString();
            return s.contains("ACCOUNT_EMAIL_FAILED") && s.contains("email_delivery_error");
        }));
    }

    @Test
    void route_doesNotThrow_whenDltPublishFails() {
        // SMTP fails triggering DLT publish, but DLT publish itself also throws.
        // The handler must swallow the DLT failure and complete normally (no rethrow → no Kafka retry).
        doThrow(new RuntimeException("SMTP down"))
                .when(accountEmailService).sendPasswordResetEmail(any(), anyString(), anyString(), anyInt(), any());
        doThrow(new RuntimeException("Kafka unavailable"))
                .when(kafkaProducer).publishJson(anyString(), any());

        // Should not throw
        router.route("""
                {"eventType":"SEND_PASSWORD_RESET_EMAIL","to":"user@example.com",
                 "resetLink":"https://link","expiryMinutes":30}
                """);

        verify(kafkaProducer).publishJson(eq("account-email-dlt"), any());
    }

    // ──────────────────────────────── SEND_LOGIN_OTP ───────────────────────────

    @Test
    void route_sendsLoginOtp_usingStoredContactId() {
        when(whatsAppChannel.sendLoginOtpForOutcome(42L, "654321")).thenReturn(ACCEPTED_SEND);

        router.route("""
                {"eventType":"SEND_LOGIN_OTP","officerName":"SO Singh",
                 "OTP":"654321","deliveryChannel":"WHATSAPP","whatsapp_contact_id":42}
                """);

        verify(whatsAppChannel).sendLoginOtpForOutcome(42L, "654321");
        verify(whatsAppSender, never()).optIn(anyString());
    }

    @Test
    void route_sendsLoginOtp_usingOptIn_whenContactIdBlank() {
        when(whatsAppSender.optIn("919876500010")).thenReturn(77L);
        when(whatsAppChannel.sendLoginOtpForOutcome(77L, "654321")).thenReturn(ACCEPTED_SEND);

        router.route("""
                {"eventType":"SEND_LOGIN_OTP","officerName":"SO Singh",
                 "OTP":"654321","deliveryChannel":"WHATSAPP","whatsapp_contact_id":"","officerPhoneNumber":"919876500010"}
                """);

        verify(whatsAppSender).optIn("919876500010");
        verify(whatsAppChannel).sendLoginOtpForOutcome(77L, "654321");
    }

    @Test
    void route_sendsLoginOtp_usingOptIn_whenContactIdAbsent() {
        when(whatsAppSender.optIn("91XXXXXXXXX1")).thenReturn(77L);
        when(whatsAppChannel.sendLoginOtpForOutcome(77L, "654321")).thenReturn(ACCEPTED_SEND);

        router.route("""
                {"eventType":"SEND_LOGIN_OTP","OTP":"654321","deliveryChannel":"WHATSAPP",
                 "officerPhoneNumber":"91XXXXXXXXX1"}
                """);

        verify(whatsAppSender).optIn("91XXXXXXXXX1");
        verify(whatsAppChannel).sendLoginOtpForOutcome(77L, "654321");
    }

    @Test
    void route_skipsLoginOtp_whenOtpIsBlank() {
        router.route("""
                {"eventType":"SEND_LOGIN_OTP","officerName":"SO","OTP":"","whatsapp_contact_id":"42"}
                """);

        verifyNoInteractions(whatsAppChannel, whatsAppSender);
    }

    @Test
    void route_skipsLoginOtp_whenNeitherContactIdNorPhoneProvided() {
        router.route("""
                {"eventType":"SEND_LOGIN_OTP","officerName":"SO","OTP":"999999",
                 "whatsapp_contact_id":"","officerPhoneNumber":""}
                """);

        verifyNoInteractions(whatsAppChannel, whatsAppSender);
    }

    @Test
    void route_skipsLoginOtp_whenContactIdIsInvalidNumber() {
        router.route("""
                {"eventType":"SEND_LOGIN_OTP","officerName":"SO","OTP":"111111",
                 "whatsapp_contact_id":"not-a-number"}
                """);

        verifyNoInteractions(whatsAppChannel, whatsAppSender);
    }

    @Test
    void route_rethrowsException_whenLoginOtpDeliveryFails() {
        when(whatsAppSender.optIn(anyString())).thenReturn(55L);
        when(whatsAppChannel.sendLoginOtpForOutcome(anyLong(), anyString()))
                .thenReturn(FAILED_SEND);

        assertThatThrownBy(() -> router.route("""
                {"eventType":"SEND_LOGIN_OTP","officerName":"SO","OTP":"222222",
                 "deliveryChannel":"WHATSAPP","whatsapp_contact_id":"","officerPhoneNumber":"919000000002"}
                """))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Notification event processing failed");
    }

    // ──────────────────────── SEND_WELCOME_MESSAGE ─────────────────────────────

    @Test
    void route_sendsWelcomeMessage_whenContactIdFound() {
        stubContactLookup("mp", "919111111111",
                List.of(new NotificationEventRouter.UserContactInfo(88L, "Ramesh Kumar")));
        when(messageTemplateService.findStateName(anyInt())).thenReturn("Madhya Pradesh");

        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE","tenantCode":"mp",
                 "pumpOperatorPhones":["919111111111"]}
                """);

        verify(whatsAppSender).startWelcomeFlow(88L, "Ramesh Kumar", "Madhya Pradesh");
        verify(kafkaProducer, never()).publishJson(eq("welcome-message-dlt"), any());
    }

    @Test
    void route_routesWelcomeToDlt_withoutOptingIn_whenPhoneHasNoUserInTenant() {
        stubContactLookup("mp", "919222222222", List.of());
        when(messageTemplateService.findStateName(anyInt())).thenReturn("");

        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE","tenantCode":"mp",
                 "pumpOperatorPhones":["919222222222"]}
                """);

        verify(whatsAppSender, never()).optIn(anyString());
        verify(whatsAppSender, never()).startWelcomeFlow(anyLong(), anyString(), anyString());
        verify(kafkaProducer).publishJson(eq("welcome-message-dlt"),
                argThat(p -> p.toString().contains("user_not_found")));
        verify(ledger).recordOutcome(argThat(e -> e.type() == NotificationType.WELCOME),
                argThat(o -> o.status() == DispatchStatus.SKIPPED_NO_CONTACT));
    }

    @Test
    void route_optsInWelcomeRecipient_andRegistersContact_whenNoStoredContactId() {
        stubContactLookup("mp", "919222222223",
                List.of(new NotificationEventRouter.UserContactInfo(null, "Ramesh Kumar", 10L)));
        when(whatsAppSender.optIn("919222222223")).thenReturn(77L);
        when(messageTemplateService.findStateName(anyInt())).thenReturn("Madhya Pradesh");

        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE","tenantCode":"mp",
                 "pumpOperatorPhones":["919222222223"]}
                """);

        verify(whatsAppSender).startWelcomeFlow(77L, "Ramesh Kumar", "Madhya Pradesh");
        verifyContactRegistered(10L, 77L);
        verify(kafkaProducer, never()).publishJson(eq("welcome-message-dlt"), any());
    }

    @Test
    void route_routesWelcomeToDlt_whenOptInReturnsNoContact() {
        // A dry-run opt-in answers 0: nothing to send to, and nothing to register.
        stubContactLookup("mp", "919222222224",
                List.of(new NotificationEventRouter.UserContactInfo(null, "Ramesh Kumar", 10L)));
        when(whatsAppSender.optIn("919222222224")).thenReturn(0L);
        when(messageTemplateService.findStateName(anyInt())).thenReturn("");

        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE","tenantCode":"mp",
                 "pumpOperatorPhones":["919222222224"]}
                """);

        verify(whatsAppSender, never()).startWelcomeFlow(anyLong(), anyString(), anyString());
        verify(kafkaProducer, never()).publishJson(eq("common-topic"), any());
        verify(kafkaProducer).publishJson(eq("welcome-message-dlt"),
                argThat(p -> p.toString().contains("optin_failed")));
        verify(ledger).recordOutcome(argThat(e -> e.type() == NotificationType.WELCOME),
                argThat(o -> o.status() == DispatchStatus.SKIPPED_NO_CONTACT));
    }

    @Test
    void route_routesWelcomeToDlt_withoutOptingIn_whenContactLookupFails() {
        stubHashLookupFailure("mp");
        when(messageTemplateService.findStateName(anyInt())).thenReturn("");

        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE","tenantCode":"mp",
                 "pumpOperatorPhones":["919222222225"]}
                """);

        verify(whatsAppSender, never()).optIn(anyString());
        verify(whatsAppSender, never()).startWelcomeFlow(anyLong(), anyString(), anyString());
        verify(kafkaProducer).publishJson(eq("welcome-message-dlt"),
                argThat(p -> p.toString().contains("lookup timed out")));
    }

    @Test
    void route_skipsWelcomeMessage_whenTenantCodeIsBlank() {
        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE","tenantCode":"",
                 "pumpOperatorPhones":["919333333333"]}
                """);

        verifyNoInteractions(whatsAppSender);
    }

    @Test
    void route_skipsWelcomeMessage_whenPhonesListIsEmpty() {
        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE","tenantCode":"mp",
                 "pumpOperatorPhones":[]}
                """);

        verifyNoInteractions(whatsAppSender);
    }

    // ──────────────────────── UPDATE_USER_LANGUAGE ─────────────────────────────

    @Test
    void route_updatesLanguage_whenContactIdFound() {
        stubContactLookup("mp", "919444444444",
                List.of(new NotificationEventRouter.UserContactInfo(99L, "Ramesh", 10L)));

        router.route("""
                {"eventType":"UPDATE_USER_LANGUAGE","tenantCode":"mp",
                 "whatsappLanguageId":3,
                 "pumpOperatorPhones":["919444444444"]}
                """);

        verify(whatsAppSender).updateContactLanguage(99L, 3);
        verify(whatsAppSender, never()).optIn(anyString());
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void route_optsInOperator_registersContact_andUpdatesLanguage_whenNoStoredContactId() {
        stubContactLookup("mp", "919444444445",
                List.of(new NotificationEventRouter.UserContactInfo(null, "Ramesh", 10L)));
        when(whatsAppSender.optIn("919444444445")).thenReturn(99L);

        router.route("""
                {"eventType":"UPDATE_USER_LANGUAGE","tenantCode":"mp",
                 "whatsappLanguageId":3,
                 "pumpOperatorPhones":["919444444445"]}
                """);

        verify(whatsAppSender).updateContactLanguage(99L, 3);
        verifyContactRegistered(10L, 99L);
    }

    @Test
    void route_skipsLanguageUpdate_withoutRetry_whenOptInReturnsNoContact() {
        // A dry-run opt-in answers 0. Retrying would not change that, so the event must not fail.
        stubContactLookup("mp", "919444444446",
                List.of(new NotificationEventRouter.UserContactInfo(null, "Ramesh", 10L)));
        when(whatsAppSender.optIn("919444444446")).thenReturn(0L);

        router.route("""
                {"eventType":"UPDATE_USER_LANGUAGE","tenantCode":"mp",
                 "whatsappLanguageId":3,
                 "pumpOperatorPhones":["919444444446"]}
                """);

        verify(whatsAppSender, never()).updateContactLanguage(anyLong(), anyInt());
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void route_skipsLanguageUpdate_withoutOptingIn_whenPhoneHasNoUserInTenant() {
        stubContactLookup("mp", "919555555555", List.of());

        router.route("""
                {"eventType":"UPDATE_USER_LANGUAGE","tenantCode":"mp",
                 "whatsappLanguageId":2,
                 "pumpOperatorPhones":["919555555555"]}
                """);

        verify(whatsAppSender, never()).optIn(anyString());
        verify(whatsAppSender, never()).updateContactLanguage(anyLong(), anyInt());
    }

    @Test
    void route_rethrowsForRetry_withoutSkipping_whenContactLookupFails() {
        // A failed lookup is not "no such user": skipping would lose the language for good.
        stubHashLookupFailure("mp");

        assertThatThrownBy(() -> router.route("""
                {"eventType":"UPDATE_USER_LANGUAGE","tenantCode":"mp",
                 "whatsappLanguageId":2,
                 "pumpOperatorPhones":["919555555557"]}
                """))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Notification event processing failed");

        verify(whatsAppSender, never()).optIn(anyString());
        verify(whatsAppSender, never()).updateContactLanguage(anyLong(), anyInt());
    }

    @Test
    void route_rethrowsException_whenProviderRejectsLanguageUpdate() {
        stubContactLookup("mp", "919555555556",
                List.of(new NotificationEventRouter.UserContactInfo(99L, "Ramesh", 10L)));
        doThrow(new RuntimeException("provider down")).when(whatsAppSender).updateContactLanguage(99L, 2);

        assertThatThrownBy(() -> router.route("""
                {"eventType":"UPDATE_USER_LANGUAGE","tenantCode":"mp",
                 "whatsappLanguageId":2,
                 "pumpOperatorPhones":["919555555556"]}
                """))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Notification event processing failed");
    }

    private void verifyContactRegistered(long userId, long contactId) {
        verify(kafkaProducer).publishJson(eq("common-topic"), argThat(event ->
                event instanceof WhatsAppContactRegisteredEvent registered
                        && "WHATSAPP_CONTACT_REGISTERED".equals(registered.getEventType())
                        && "tenant_mp".equals(registered.getTenantSchema())
                        && registered.getUserId() == userId
                        && registered.getContactId() == contactId));
    }

    @Test
    void route_skipsUpdateLanguage_whenTenantCodeIsInvalid() {
        router.route("""
                {"eventType":"UPDATE_USER_LANGUAGE","tenantCode":"INVALID CODE!",
                 "whatsappLanguageId":1,
                 "pumpOperatorPhones":["919666666666"]}
                """);

        verifyNoInteractions(whatsAppSender, jdbcTemplate);
    }

    @Test
    void route_skipsUpdateLanguage_whenLanguageIdIsZero() {
        router.route("""
                {"eventType":"UPDATE_USER_LANGUAGE","tenantCode":"mp",
                 "whatsappLanguageId":0,
                 "pumpOperatorPhones":["919777777777"]}
                """);

        verifyNoInteractions(whatsAppSender, jdbcTemplate);
    }

    // ──────────────────── SEND_WELCOME_MESSAGE_ADMIN ───────────────────────────

    @Test
    void route_skipsWelcomeMessageAdmin_whenTenantCodeIsBlank() {
        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE_ADMIN","tenantCode":"",
                 "pumpOperatorPhones":["919100000001"]}
                """);

        verifyNoInteractions(whatsAppSender);
    }

    @Test
    void route_skipsWelcomeMessageAdmin_whenTenantCodeContainsSpecialChars() {
        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE_ADMIN","tenantCode":"invalid code!",
                 "pumpOperatorPhones":["919100000002"]}
                """);

        verifyNoInteractions(whatsAppSender);
    }

    @Test
    void route_skipsWelcomeMessageAdmin_whenPhonesListIsEmpty() {
        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE_ADMIN","tenantCode":"mp",
                 "pumpOperatorPhones":[]}
                """);

        verifyNoInteractions(whatsAppSender);
    }

    @Test
    void route_sendsWelcomeAdmin_whenContactIdFoundInDb() {
        stubContactLookup("mp", "919100000003",
                List.of(new NotificationEventRouter.UserContactInfo(55L, "Operator A")));
        when(messageTemplateService.findStateName(anyInt())).thenReturn("Madhya Pradesh");

        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE_ADMIN","tenantCode":"mp","tenantId":1,
                 "pumpOperatorPhones":["919100000003"]}
                """);

        verify(whatsAppSender).startWelcomeFlow(55L, "Operator A", "Madhya Pradesh");
        verify(kafkaProducer, never()).publishJson(eq("welcome-message-dlt"), any());
    }

    @Test
    void route_optInsAndSendsWelcomeAdmin_whenContactIdNotFoundInDb() {
        stubContactLookup("mp", "919100000004", List.of());
        when(whatsAppSender.optIn("919100000004")).thenReturn(66L);
        when(messageTemplateService.findStateName(anyInt())).thenReturn("MP");

        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE_ADMIN","tenantCode":"mp","tenantId":1,
                 "pumpOperatorPhones":["919100000004"]}
                """);

        verify(whatsAppSender).optIn("919100000004");
        verify(whatsAppSender).startWelcomeFlow(66L, null, "MP");
        verify(kafkaProducer, never()).publishJson(eq("welcome-message-dlt"), any());
    }

    @Test
    void route_routesToDlt_whenOptInFails_forWelcomeAdmin() {
        stubContactLookup("mp", "919100000005", List.of());
        when(whatsAppSender.optIn(anyString())).thenReturn(0L);
        when(messageTemplateService.findStateName(anyInt())).thenReturn("");

        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE_ADMIN","tenantCode":"mp","tenantId":1,
                 "pumpOperatorPhones":["919100000005"]}
                """);

        verify(kafkaProducer).publishJson(eq("welcome-message-dlt"),
                argThat(p -> p.toString().contains("optin_failed")));
    }

    @Test
    void route_routesToDlt_withoutOptingIn_whenContactLookupFails_forWelcomeAdmin() {
        stubHashLookupFailure("mp");
        when(messageTemplateService.findStateName(anyInt())).thenReturn("");

        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE_ADMIN","tenantCode":"mp","tenantId":1,
                 "pumpOperatorPhones":["919100000006"]}
                """);

        verify(whatsAppSender, never()).optIn(anyString());
        verify(kafkaProducer).publishJson(eq("welcome-message-dlt"),
                argThat(p -> p.toString().contains("lookup timed out")));
    }

    @Test
    void route_routesToDlt_whenPhoneIsBlankAfterNormalization_forWelcomeAdmin() {
        when(messageTemplateService.findStateName(anyInt())).thenReturn("");

        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE_ADMIN","tenantCode":"mp","tenantId":1,
                 "pumpOperatorPhones":[""]}
                """);

        verify(kafkaProducer).publishJson(eq("welcome-message-dlt"),
                argThat(p -> p.toString().contains("blank_phone")));
        verifyNoInteractions(whatsAppSender);
    }

    @Test
    void route_normalizesPhone_from10DigitsTo91Prefix_forWelcomeAdmin() {
        // A 10-digit phone ("9876543210") must be prefixed to "919876543210" before the optIn call.
        // We skip DB lookups returning empty (no contactId) so that optIn is reached with the
        // normalized number, which lets us assert the prefix was applied without needing two
        // jdbcTemplate stubs on the same method signature.
        when(messageTemplateService.findStateName(anyInt())).thenReturn("");
        when(whatsAppSender.optIn("919876543210")).thenReturn(77L);

        // Stub the jdbcTemplate lookup for the raw AND normalized phone.
        // Use lenient() because only one will actually be called depending on equality check.
        org.mockito.Mockito.lenient()
                .when(jdbcTemplate.query(argThat(sql -> sql != null && sql.contains("user_table")),
                        any(org.springframework.jdbc.core.RowMapper.class),
                        org.mockito.ArgumentMatchers.<Object>any()))
                .thenReturn(List.of());

        router.route("""
                {"eventType":"SEND_WELCOME_MESSAGE_ADMIN","tenantCode":"mp","tenantId":1,
                 "pumpOperatorPhones":["9876543210"]}
                """);

        verify(whatsAppSender).optIn("919876543210");
    }

    // ───────────────────── SEND_LOGIN_OTP — SMS channel ────────────────────────

    @Test
    void route_sendsLoginOtp_viaSms_whenDeliveryChannelIsSms() {
        final boolean[] subscribed = {false};
        when(smsSender.sendOtpForResult(eq("919876500020"), eq("123456"), eq(5), any()))
                .thenReturn(Mono.defer(() -> {
                    subscribed[0] = true;
                    return Mono.just(SMS_ACCEPTED);
                }));

        router.route("""
                {"eventType":"SEND_LOGIN_OTP","OTP":"123456",
                 "deliveryChannel":"SMS","officerPhoneNumber":"919876500020","expiryMinutes":5}
                """);

        verify(smsSender).sendOtpForResult(eq("919876500020"), eq("123456"), eq(5), any());
        assertThat(subscribed[0]).as("sendOtp Mono should be subscribed").isTrue();
        verifyNoInteractions(whatsAppChannel);
    }

    @Test
    void route_sendsLoginOtp_viaSms_defaultsExpiryToFive_whenExpiryMinutesIsZero() {
        final boolean[] subscribed = {false};
        when(smsSender.sendOtpForResult(eq("919876500021"), eq("654321"), eq(5), any()))
                .thenReturn(Mono.defer(() -> {
                    subscribed[0] = true;
                    return Mono.just(SMS_ACCEPTED);
                }));

        router.route("""
                {"eventType":"SEND_LOGIN_OTP","OTP":"654321",
                 "deliveryChannel":"SMS","officerPhoneNumber":"919876500021","expiryMinutes":0}
                """);

        verify(smsSender).sendOtpForResult(eq("919876500021"), eq("654321"), eq(5), any());
        assertThat(subscribed[0]).as("sendOtp Mono should be subscribed").isTrue();
    }

    @Test
    void route_sendsLoginOtp_viaSms_defaultsExpiryToFive_whenExpiryMinutesIsNegative() {
        final boolean[] subscribed = {false};
        when(smsSender.sendOtpForResult(eq("919876500022"), eq("111222"), eq(5), any()))
                .thenReturn(Mono.defer(() -> {
                    subscribed[0] = true;
                    return Mono.just(SMS_ACCEPTED);
                }));

        router.route("""
                {"eventType":"SEND_LOGIN_OTP","OTP":"111222",
                 "deliveryChannel":"SMS","officerPhoneNumber":"919876500022","expiryMinutes":-1}
                """);

        verify(smsSender).sendOtpForResult(eq("919876500022"), eq("111222"), eq(5), any());
        assertThat(subscribed[0]).as("sendOtp Mono should be subscribed").isTrue();
    }

    @Test
    void route_skipsLoginOtp_viaSms_whenPhoneIsBlank() {
        router.route("""
                {"eventType":"SEND_LOGIN_OTP","OTP":"333444",
                 "deliveryChannel":"SMS","officerPhoneNumber":"","expiryMinutes":5}
                """);

        verifyNoInteractions(smsSender);
    }

    @Test
    void route_skipsLoginOtp_whenDeliveryChannelIsBlank() {
        router.route("""
                {"eventType":"SEND_LOGIN_OTP","OTP":"555666",
                 "deliveryChannel":"","officerPhoneNumber":"919876500023"}
                """);

        verifyNoInteractions(whatsAppChannel, smsSender, whatsAppSender);
    }

    @Test
    void route_skipsLoginOtp_whenDeliveryChannelIsUnsupported() {
        router.route("""
                {"eventType":"SEND_LOGIN_OTP","OTP":"777888",
                 "deliveryChannel":"TELEGRAM","officerPhoneNumber":"919876500024"}
                """);

        verifyNoInteractions(whatsAppChannel, smsSender, whatsAppSender);
    }

    // ────────────── SEND_INVITE_EMAIL — STATE_ADMIN with stateName ──────────────

    @Test
    void route_dispatchesStateAdminInviteEmail_whenRoleIsStateAdminAndStateNamePresent() {
        router.route("""
                {"eventType":"SEND_INVITE_EMAIL","to":"sa@mp.gov.in",
                 "name":"Priya Sharma","role":"STATE_ADMIN",
                 "stateName":"Madhya Pradesh",
                 "inviteLink":"https://app.jalsoochak.in/activate?token=sa1","expiryHours":24}
                """);

        verify(accountEmailService).sendStateAdminInviteEmail(eq(TenantRef.NONE),
                eq("sa@mp.gov.in"), eq("Priya Sharma"), eq("Madhya Pradesh"),
                eq("https://app.jalsoochak.in/activate?token=sa1"), eq(24), any());
        verify(accountEmailService, never()).sendInviteEmail(any(), anyString(), anyString(), anyString(), anyString(), anyInt());
        verify(kafkaProducer, never()).publishJson(anyString(), any());
    }

    @Test
    void route_routesToDlt_whenStateAdminInviteEmailThrows() {
        doThrow(new IllegalArgumentException("stateName must not be null or blank"))
                .when(accountEmailService)
                .sendStateAdminInviteEmail(any(), anyString(), anyString(), anyString(), anyString(), anyInt());

        router.route("""
                {"eventType":"SEND_INVITE_EMAIL","to":"sa@mp.gov.in",
                 "name":"Priya Sharma","role":"STATE_ADMIN",
                 "stateName":"Madhya Pradesh",
                 "inviteLink":"https://link","expiryHours":24}
                """);

        verify(kafkaProducer).publishJson(eq("account-email-dlt"), argThat(p -> {
            String s = p.toString();
            return s.contains("ACCOUNT_EMAIL_FAILED") && s.contains("email_delivery_error");
        }));
    }

    @Test
    void route_fallsBackToGenericInviteEmail_whenStateAdminHasNoStateName() {
        // When role=STATE_ADMIN but stateName is absent/blank, the code falls through
        // to sendInviteEmail, which will throw (STATE_ADMIN requires stateName).
        // The exception is caught and routed to DLT.
        doThrow(new IllegalArgumentException("STATE_ADMIN invitations require a stateName"))
                .when(accountEmailService)
                .sendInviteEmail(any(), anyString(), anyString(), eq("STATE_ADMIN"), anyString(), anyInt());

        router.route("""
                {"eventType":"SEND_INVITE_EMAIL","to":"sa@mp.gov.in",
                 "name":"Priya Sharma","role":"STATE_ADMIN",
                 "inviteLink":"https://link","expiryHours":24}
                """);

        verify(accountEmailService).sendInviteEmail(eq(TenantRef.NONE),
                eq("sa@mp.gov.in"), eq("Priya Sharma"), eq("STATE_ADMIN"), eq("https://link"), eq(24), any());
        verify(kafkaProducer).publishJson(eq("account-email-dlt"), any());
    }

    // ── DAILY_REPORT_KPIS ────────────────────────────────────────────────────────

    private static final String DAILY_REPORT_JSON = """
            {"eventType":"DAILY_REPORT_KPIS","tenantId":1,"tenantSchema":"tenant_mp",
             "officerUserId":500,"officerUserType":"SECTION_OFFICER",
             "kpis":{"reportDate":"2026-07-07","cutoffIst":"2026-07-07T16:00:00","totalSchemes":10,
                     "schemesSupplying":8,"schemesNotSupplying":2,"avgLpcd":55.0,"anomalousCount":3,
                     "householdsWithSupply":800,"householdsWithSupplyPct":80.0,
                     "householdsWithoutSupply":200,"householdsWithoutSupplyPct":20.0,"totalHouseholds":1000,
                     "noSupplySchemeIds":[11,12],
                     "schemeAnomalies":[{"schemeId":11,"type":"UNREADABLE_IMAGE"}]}}
            """;

    /**
     * Answers only the officer-by-id lookup. Matched on the SQL rather than on any query, because the
     * report also resolves scheme labels and Jal Mitra contacts through the same JdbcTemplate — a
     * blanket stub would hand those row mappers an officer-shaped row.
     */
    @SuppressWarnings("unchecked")
    private void stubOfficerContact(Long whatsappId, String encTitle, String encPhone) {
        when(jdbcTemplate.query(argThat(sql -> sql != null && sql.contains(".user_table WHERE id = ?")),
                any(RowMapper.class), any(Object[].class)))
                .thenAnswer(inv -> {
                    RowMapper<Object> rm = inv.getArgument(1);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getObject("whatsapp_connection_id", Long.class)).thenReturn(whatsappId);
                    when(rs.getString("title")).thenReturn(encTitle);
                    when(rs.getString("phone_number")).thenReturn(encPhone);
                    return List.of(rm.mapRow(rs, 0));
                });
        // Scheme-detail lookups resolve to nothing unless a test says otherwise; the rows still render,
        // labelled by scheme id.
        lenient().when(jdbcTemplate.query(argThat(sql -> sql != null && !sql.contains(".user_table WHERE id = ?")),
                any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());
    }

    @Test
    void handleDailyReport_generatesPdfAndSendsToSectionOfficer() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppChannel.sendDailyReport(12345L, "https://storage.example.org/daily_report_x.pdf", "SECTION_OFFICER", LocalDate.of(2026, 7, 7), "Binod Nimoli"))
                .thenReturn(acceptedSend());

        router.route(DAILY_REPORT_JSON);

        verify(dailyReportPdfService).generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList());
        verify(objectStorageService).ensureBucket(ReportFileNaming.DAILY_BUCKET);
        verify(objectStorageService).upload(eq(ReportFileNaming.DAILY_BUCKET), anyString(), any(InputStream.class),
                eq((long) PDF_BYTES.length), eq("application/pdf"));
        verify(whatsAppChannel).sendDailyReport(12345L, "https://storage.example.org/daily_report_x.pdf", "SECTION_OFFICER", LocalDate.of(2026, 7, 7), "Binod Nimoli");
        // Stored contact present → no opt-in, no contact-registered event.
        verify(whatsAppSender, never()).optIn(anyString());
    }

    @Test
    void handleDailyReport_rendersTheBuiltInSectionOfficerLayout() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), anyLong(), anyString(), anyString(), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString()))
                .thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), anyString()))
                .thenReturn(acceptedSend());

        ReportLayout expected = defaultReportLayouts.builtIn(ReportKind.DAILY, "SECTION_OFFICER").orElseThrow();

        router.route(DAILY_REPORT_JSON);

        verify(dailyReportPdfService).generate(any(), eq(500L), anyString(), eq("SECTION_OFFICER"), drawnWith(expected),
                anyList(), anyList());
    }



    @Test
    void handleDailyReport_logsFailedGenerationOutcomeAndRethrows() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenThrow(new java.io.IOException("PDF write failed"));

        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(NotificationEventRouter.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            // Rethrown (wrapped by route) so the Kafka container still retries the event.
            assertThatThrownBy(() -> router.route(DAILY_REPORT_JSON))
                    .hasRootCauseMessage("PDF write failed");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }

        // A generation failure must be counted like every other terminal outcome.
        assertThat(appender.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                .contains("result=FAILED_GENERATION role=SECTION_OFFICER tenant=1 officer=500"));
        verify(objectStorageService, never()).upload(anyString(), anyString(), any(), anyLong(), anyString());
        verify(whatsAppChannel, never()).sendDailyReport(anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void handleDailyReport_dropsASubDivisionalOfficerEventSinceTheyNowGetTheWeeklyReport() {
        // Events published before the upgrade can still be sitting in the topic, so an SDO's queued
        // daily report has to be dropped rather than rendered into a layout that no longer describes
        // their command. The role is trimmed first, or a padded one would slip past the check.
        String sdoJson = DAILY_REPORT_JSON.replace("\"SECTION_OFFICER\"", "\"  SUB_DIVISIONAL_OFFICER  \"");

        router.route(sdoJson);

        verifyNoInteractions(dailyReportPdfService);
        verify(whatsAppChannel, never()).sendDailyReport(anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void handleDailyReport_skipsWhenNoContactResolvable() {
        stubOfficerContact(null, null, null); // no whatsapp id, no phone
        when(piiEncryptionService.safeDecrypt(any())).thenReturn(null);

        router.route(DAILY_REPORT_JSON);

        verifyNoInteractions(dailyReportPdfService);
        verify(whatsAppChannel, never()).sendDailyReport(anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void handleDailyReport_fallsBackToOptIn_andPublishesEvent_whenNoStoredContactId() throws Exception {
        // No stored whatsapp_connection_id, but an encrypted phone is present → opt-in fallback.
        stubOfficerContact(null, "enc-title", "enc-phone");
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(piiEncryptionService.safeDecrypt("enc-phone")).thenReturn("919876500024");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppSender.optIn("919876500024")).thenReturn(88L);
        when(whatsAppChannel.sendDailyReport(88L, "https://storage.example.org/daily_report_x.pdf", "SECTION_OFFICER", LocalDate.of(2026, 7, 7), "Binod Nimoli"))
                .thenReturn(acceptedSend());

        router.route(DAILY_REPORT_JSON);

        verify(dailyReportPdfService).generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList());
        verify(whatsAppSender).optIn("919876500024");
        verify(whatsAppChannel).sendDailyReport(88L, "https://storage.example.org/daily_report_x.pdf", "SECTION_OFFICER", LocalDate.of(2026, 7, 7), "Binod Nimoli");
        verify(kafkaProducer).publishJson(eq("common-topic"), argThat(event -> {
            String s = event.toString();
            return s.contains("WHATSAPP_CONTACT_REGISTERED") && s.contains("88");
        }));
    }

    /**
     * Regression: a live daily report with an opt-in that yields no contact id must stop at the
     * contact-resolution step. Sending with {@code contactId=0} made the provider answer
     * "Receiver does not exist", which the router turned into a rethrow and a Kafka retry loop that
     * stalled every other event on the partition.
     *
     * <p>The stop happens before the report is built: no PDF is rendered and nothing is uploaded, so a
     * dead end costs neither a render nor a storage round-trip. The absent {@code generate}/{@code upload}
     * stubs are part of the assertion — strict stubbing would flag them if the router still ran them.</p>
     */
    @Test
    void handleDailyReport_skipsWithoutRethrowing_whenOptInYieldsNoContactId() throws Exception {
        stubOfficerContact(null, "enc-title", "enc-phone");
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(piiEncryptionService.safeDecrypt("enc-phone")).thenReturn("919876500025");
        when(whatsAppSender.optIn("919876500025")).thenReturn(0L);
        when(whatsAppSender.isDailyReportDeliveryEnabled()).thenReturn(true);

        router.route(DAILY_REPORT_JSON);

        verifyNoInteractions(dailyReportPdfService);
        verify(objectStorageService, never()).upload(anyString(), anyString(), any(), anyLong(), anyString());
        verify(whatsAppChannel, never()).sendDailyReport(anyLong(), anyString(), anyString(), any(), any());
        verify(kafkaProducer, never()).publishJson(eq("common-topic"), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleDailyReport_enrichesNoSupplySchemeRowsFromOperationalSchema() throws Exception {
        // analytics sends scheme ids and nothing else; the name, IMIS id and Jal Mitra contacts are
        // resolved here, from the operational schema, because analytics never holds PII.
        String json = """
                {"eventType":"DAILY_REPORT_KPIS","tenantId":1,"tenantSchema":"tenant_mp",
                 "officerUserId":500,"officerUserType":"SECTION_OFFICER",
                 "kpis":{"reportDate":"2026-07-07","cutoffIst":"2026-07-07T16:00:00","totalSchemes":10,
                         "schemesSupplying":8,"schemesNotSupplying":2,"avgLpcd":55.0,"anomalousCount":3,
                         "noSupplySchemeIds":[7],"schemeAnomalies":[]}}
                """;

        // Officer contact (by id) — has a stored WhatsApp id, so no opt-in.
        when(jdbcTemplate.query(argThat(sql -> sql != null && sql.contains(".user_table WHERE id = ?")),
                any(RowMapper.class), eq(500L)))
                .thenAnswer(inv -> {
                    RowMapper<Object> rm = inv.getArgument(1);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getObject("whatsapp_connection_id", Long.class)).thenReturn(12345L);
                    when(rs.getString("title")).thenReturn("enc-officer");
                    when(rs.getString("phone_number")).thenReturn(null);
                    return List.of(rm.mapRow(rs, 0));
                });
        // Scheme labels (batched by id).
        when(jdbcTemplate.query(argThat(sql -> sql != null && sql.contains(".scheme_master_table WHERE id IN")),
                any(RowMapper.class), eq(7)))
                .thenAnswer(inv -> {
                    RowMapper<Object> rm = inv.getArgument(1);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getInt("id")).thenReturn(7);
                    when(rs.getString("scheme_name")).thenReturn("Rampur WSS");
                    when(rs.getString("centre_scheme_id")).thenReturn("IMIS-7");
                    return List.of(rm.mapRow(rs, 0));
                });
        // Pump operators (batched by scheme) — two operators.
        when(jdbcTemplate.query(argThat(sql -> sql != null && sql.contains("PUMP_OPERATOR")),
                any(RowMapper.class), eq(7)))
                .thenAnswer(inv -> {
                    RowMapper<Object> rm = inv.getArgument(1);
                    ResultSet r1 = mock(ResultSet.class);
                    when(r1.getInt("scheme_id")).thenReturn(7);
                    when(r1.getString("title")).thenReturn("enc-n1");
                    when(r1.getString("phone_number")).thenReturn("enc-p1");
                    ResultSet r2 = mock(ResultSet.class);
                    when(r2.getInt("scheme_id")).thenReturn(7);
                    when(r2.getString("title")).thenReturn("enc-n2");
                    when(r2.getString("phone_number")).thenReturn("enc-p2");
                    return List.of(rm.mapRow(r1, 0), rm.mapRow(r2, 1));
                });
        when(piiEncryptionService.safeDecrypt(any())).thenAnswer(inv -> {
            String v = inv.getArgument(0);
            if (v == null) {
                return null;
            }
            return switch (v) {
                case "enc-officer" -> "Binod";
                case "enc-n1" -> "Ramesh";
                case "enc-p1" -> "919000000001";
                case "enc-n2" -> "Suresh";
                case "enc-p2" -> "919000000002";
                default -> v;
            };
        });
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("f.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/f.pdf"));
        when(whatsAppChannel.sendDailyReport(12345L, "https://storage.example.org/f.pdf", "SECTION_OFFICER", LocalDate.of(2026, 7, 7), "Binod"))
                .thenReturn(acceptedSend());

        router.route(json);

        ArgumentCaptor<List<ReportSchemeRow>> cap = ArgumentCaptor.forClass(List.class);
        verify(dailyReportPdfService).generate(any(), eq(500L), eq("Binod"), eq("SECTION_OFFICER"), any(), cap.capture(), anyList());
        List<ReportSchemeRow> rows = cap.getValue();
        assertThat(rows).hasSize(1);
        ReportSchemeRow row = rows.get(0);
        assertThat(row.getSchemeName()).isEqualTo("Rampur WSS");
        assertThat(row.getImisId()).isEqualTo("IMIS-7");
        // Several Jal Mitras on one scheme are joined into one cell rather than dropping any of them.
        assertThat(row.getJalMitraNames()).isEqualTo("Ramesh, Suresh");
        assertThat(row.getJalMitraMobiles()).isEqualTo("919000000001, 919000000002");
    }



    // ───────────────── delivery-status join keys on the SENT line ─────────────────

    /**
     * {@code result=SENT} means the provider ACCEPTED the send, not that WhatsApp delivered it. The
     * {@code providerMsgId} on this line is the only join key that lets the delivery status the BSP and
     * Meta later report back to the provider be matched to this officer — losing it breaks reconciliation
     * silently, so it is asserted rather than assumed.
     */
    @Test
    void handleDailyReport_sentLineCarriesTheProviderJoinKeys() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(acceptedSend());

        String sent = captureRouterLog(DAILY_REPORT_JSON, "result=SENT");

        assertThat(sent)
                .contains("providerMsgId=241952654")
                .contains("providerContactId=12345")
                .contains("mode=LINK")
                .contains("templateId=880557")
                .contains("stage=PROVIDER_ACCEPTED");
    }

    /**
     * The counting grep for the adjacent run
     * {@code result=… role=… tenant=… officer=…}. Every new field must therefore be appended after
     * {@code officer=}, never inserted between them, or a year of documented one-liners breaks.
     */
    @Test
    void handleDailyReport_sentLinePreservesTheFieldAdjacencyTheCountingRecipesRelyOn() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(acceptedSend());

        String sent = captureRouterLog(DAILY_REPORT_JSON, "result=SENT");

        assertThat(sent).containsPattern("result=SENT role=SECTION_OFFICER tenant=1 officer=500");
    }

    /** The random folder in a report's key is all that keeps an anonymously readable report private. */
    @Test
    void handleDailyReport_sentLineOmitsTheReportKeysRandomFolder() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create(
                "https://storage.example.org/SO/2026-07-19/0b9d2f4e-1c3a-4b5d-8e6f-7a8b9c0d1e2f/daily_report_x.pdf"
                        + "?X-Amz-Signature=abc"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(acceptedSend());

        String sent = captureRouterLog(DAILY_REPORT_JSON, "result=SENT");

        assertThat(sent)
                .contains("https://storage.example.org/SO/2026-07-19/***/daily_report_x.pdf")
                .doesNotContain("0b9d2f4e")
                .doesNotContain("X-Amz-Signature");
    }

    /**
     * The 20 Aug 2026 incident collapsed every cause into one FAILED_DELIVERY token. The stage says
     * which half of the handoff broke, and the provider's own error key comes with it.
     */
    @Test
    void handleDailyReport_failedDeliveryLineCarriesTheStageAndProviderErrorKey() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(ReportSendOutcome.failed(
                        WhatsAppSendStage.MEDIA_REGISTER, "media", "(#131053) Media upload error"));

        String failed = captureRouterLogExpectingRethrow(DAILY_REPORT_JSON, "result=FAILED_DELIVERY");

        assertThat(failed)
                .containsPattern("result=FAILED_DELIVERY role=SECTION_OFFICER tenant=1 officer=500")
                .contains("stage=MEDIA_REGISTER")
                .contains("providerErrorKey=media");
    }

    /**
     * A {@code CONFIG} failure never reached the provider: the template id, contact id or report URL prefix is
     * wrong on our side. It is a definite rejection — so it keeps {@code result=FAILED_DELIVERY} — but
     * one no retry can repair, so redriving it only stalls the partition until someone changes
     * configuration. Terminal, not rethrown.
     */
    @Test
    void handleDailyReport_aConfigFailureIsCountedAsFailedButNotRetried() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(ReportSendOutcome.failed(
                        WhatsAppSendStage.CONFIG, null, "daily report LINK template id is not configured"));

        // captureRouterLogs fails the test if the router rethrows — which is the property under test.
        List<String> lines = captureRouterLogs(DAILY_REPORT_JSON);

        assertThat(lines).filteredOn(l -> l.contains("result=FAILED_DELIVERY")).singleElement()
                .satisfies(line -> assertThat(line)
                        .containsPattern("result=FAILED_DELIVERY role=SECTION_OFFICER tenant=1 officer=500")
                        .contains("stage=CONFIG"));
        assertThat(lines)
                .anyMatch(l -> l.contains("stage=CONFIG") && l.contains("(non-retryable)"))
                .noneMatch(l -> l.contains("result=DELIVERY_UNCONFIRMED"));
    }

    /**
     * A dry-run is accepted but nothing was sent, so it gets its own result token. Sharing
     * {@code result=SENT} with a real send meant a fully muted deployment counted as one that delivered
     * reports — and the line carried a {@code stage=PROVIDER_ACCEPTED} that never happened.
     */
    @Test
    void handleDailyReport_suppressedSendIsNotCountedAsSent() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(ReportSendOutcome.accepted(
                        WhatsAppSendResult.suppressed(ReportDeliveryMode.LINK)));

        List<String> lines = captureRouterLogs(DAILY_REPORT_JSON);

        assertThat(lines).noneMatch(l -> l.contains("result=SENT"));
        assertThat(lines).filteredOn(l -> l.contains("result=SUPPRESSED")).singleElement()
                .satisfies(line -> assertThat(line)
                        .containsPattern("result=SUPPRESSED role=SECTION_OFFICER tenant=1 officer=500")
                        .contains("mode=LINK")
                        .doesNotContain("stage=PROVIDER_ACCEPTED")
                        .doesNotContain("providerMsgId="));
    }

    /**
     * A {@code block()} timeout is the one failure a retry makes worse: the provider may already have created
     * and sent the message, so re-driving the event delivers the officer a second copy of the same
     * report. It is recorded for reconciliation and swallowed, not rethrown for the Kafka container.
     */
    @Test
    void handleDailyReport_aTimeoutIsRecordedButNotRetried() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(ReportSendOutcome.failed(
                        WhatsAppSendStage.TIMEOUT, null, "Timeout on blocking read for 30000 MILLISECONDS"));

        List<String> lines = captureRouterLogs(DAILY_REPORT_JSON);

        // One terminal line, and it is the unconfirmed one. Also emitting result=FAILED_DELIVERY counted
        // the same send twice and put a send that may well have arrived into the definite-failure total.
        assertThat(lines).noneMatch(l -> l.contains("result=FAILED_DELIVERY"));
        assertThat(lines).filteredOn(l -> l.contains("result=DELIVERY_UNCONFIRMED")).singleElement()
                .satisfies(line -> assertThat(line)
                        .containsPattern("result=DELIVERY_UNCONFIRMED role=SECTION_OFFICER tenant=1 officer=500")
                        .contains("stage=TIMEOUT")
                        .contains("(non-retryable)"));
    }

    /**
     * The same ambiguity, reached the other way: the provider reported no errors but returned no
     * {@code message.id}, so it holds a message we can never match a status to. A retry is a guaranteed
     * duplicate, which is why this stage joins TIMEOUT rather than being rethrown.
     */
    @Test
    void handleDailyReport_aSendWithNoMessageIdIsRecordedButNotRetried() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(ReportSendOutcome.failed(WhatsAppSendStage.SEND_NO_MESSAGE_ID, null,
                        "provider accepted sendHsmMessage but returned no message.id"));

        List<String> lines = captureRouterLogs(DAILY_REPORT_JSON);

        assertThat(lines)
                .anyMatch(l -> l.contains("result=DELIVERY_UNCONFIRMED")
                        && l.contains("stage=SEND_NO_MESSAGE_ID"))
                .noneMatch(l -> l.contains("result=FAILED_DELIVERY"));
    }

    /** Every other failure stage still rethrows, so the Kafka container can apply its retry policy. */
    @Test
    void handleDailyReport_aRejectedSendStillRethrowsForRetry() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(ReportSendOutcome.failed(
                        WhatsAppSendStage.MEDIA_REGISTER, "media", "(#131053) Media upload error"));

        assertThatThrownBy(() -> router.route(DAILY_REPORT_JSON))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Notification event processing failed");
    }

    /**
     * Routes the event with a log appender attached and returns the first line containing
     * {@code needle}. Fails on a router exception — see {@link #captureRouterLogs(String)}.
     */
    private String captureRouterLog(String json, String needle) {
        return firstLineContaining(captureRouterLogs(json), needle);
    }

    /** {@link #captureRouterLog} for the stages that rethrow for retry by design. */
    private String captureRouterLogExpectingRethrow(String json, String needle) {
        return firstLineContaining(captureRouterLogsExpectingRethrow(json), needle);
    }

    private static String firstLineContaining(List<String> lines, String needle) {
        return lines.stream()
                .filter(m -> m.contains(needle))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no log line containing '" + needle + "'; lines were "
                        + lines));
    }

    /**
     * Every line the router logs while routing one event. Needed wherever the assertion is about which
     * result token was <em>not</em> emitted — a suppressed send must produce no {@code result=SENT}
     * line at all, which no single-line lookup can show.
     *
     * <p>Fails the test if the router throws. Swallowing it here made every non-retryable path
     * un-assertable: a stage that was supposed to be terminal could start rethrowing — stalling the
     * Kafka partition on an event no retry can repair — and these tests would still pass, because the
     * log lines they check are written before the throw. Tests that <em>want</em> the throw say so with
     * {@link #captureRouterLogsExpectingRethrow}.</p>
     */
    private List<String> captureRouterLogs(String json) {
        return captureRouterLogs(json, false);
    }

    /**
     * Same capture, for the failure stages that rethrow so the Kafka container can retry
     * ({@code MEDIA_REGISTER}, {@code SEND}). Explicit, so the throw is an asserted property of those
     * tests rather than something silently tolerated in all of them.
     */
    private List<String> captureRouterLogsExpectingRethrow(String json) {
        return captureRouterLogs(json, true);
    }

    private List<String> captureRouterLogs(String json, boolean expectRethrow) {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(NotificationEventRouter.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        RuntimeException thrown = null;
        try {
            router.route(json);
        } catch (RuntimeException e) {
            thrown = e;
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
        List<String> lines = appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .toList();
        if (thrown != null && !expectRethrow) {
            throw new AssertionError("router rethrew, so this event would be retried; use"
                    + " captureRouterLogsExpectingRethrow if that is intended. Lines were " + lines, thrown);
        }
        if (thrown == null && expectRethrow) {
            throw new AssertionError("router did not rethrow, so the Kafka container never retries this"
                    + " event. Lines were " + lines);
        }
        return lines;
    }

    /**
     * A successful provider acceptance, carrying the message id the router now logs. The provider returns
     * {@code message { id }} on every send and the router puts it on the {@code result=SENT} line —
     * it is the join key the delivery-status reconciliation matches back to this officer.
     */
    // ── WEEKLY_REPORT_KPIS ───────────────────────────────────────────────────────

    private static final String WEEKLY_SO_JSON = """
            {"eventType":"WEEKLY_REPORT_KPIS","tenantId":1,"tenantSchema":"tenant_mp",
             "officerUserId":500,"officerUserType":"SECTION_OFFICER","correlationId":"corr-w",
             "kpis":{"weekStart":"2026-07-13","weekEnd":"2026-07-19",
                     "previousWeekStart":"2026-07-06","previousWeekEnd":"2026-07-12",
                     "week":{"totalSchemes":148,"schemesSupplying":142,"schemesNotSupplying":6,
                             "schemesLowLpcd":4,"avgLpcd":63.0},
                     "previousWeek":{"totalSchemes":148,"schemesSupplying":140,"schemesNotSupplying":8,
                                     "schemesLowLpcd":7,"avgLpcd":61.0},
                     "noSupplySchemeIds":[11],"lowSupplyDaysSchemeIds":[12],"lowLpcdSchemeIds":[13]}}
            """;

    @Test
    void handleWeeklyReport_generatesUploadsAndSendsForASectionOfficer() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(weeklyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(),
                anyList(), anyList(), anyList(), anyList())).thenAnswer(inv -> reportPdf("weekly.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString()))
                .thenReturn(URI.create("https://storage.example.org/weekly.pdf"));
        when(whatsAppChannel.sendWeeklyReport(12345L, "https://storage.example.org/weekly.pdf", "SECTION_OFFICER",
                LocalDate.of(2026, 7, 13), LocalDate.of(2026, 7, 19), "Binod Nimoli")).thenReturn(acceptedSend());

        router.route(WEEKLY_SO_JSON);

        verify(weeklyReportPdfService).generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(),
                anyList(), anyList(), anyList(), anyList());
        // The weekly bucket, not the daily one — they are separate stores.
        verify(objectStorageService).ensureBucket(ReportFileNaming.WEEKLY_BUCKET);
        verify(objectStorageService).upload(eq(ReportFileNaming.WEEKLY_BUCKET), anyString(), any(InputStream.class),
                eq((long) PDF_BYTES.length), eq("application/pdf"));
        verify(whatsAppChannel).sendWeeklyReport(12345L, "https://storage.example.org/weekly.pdf", "SECTION_OFFICER",
                LocalDate.of(2026, 7, 13), LocalDate.of(2026, 7, 19), "Binod Nimoli");
        verify(whatsAppChannel, never()).sendDailyReport(anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void handleWeeklyReport_uploadsUnderTheWeekRangeFolder() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(weeklyReportPdfService.generate(any(), anyLong(), anyString(), anyString(), any(),
                anyList(), anyList(), anyList(), anyList())).thenAnswer(inv -> reportPdf("weekly.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString()))
                .thenReturn(URI.create("https://storage.example.org/weekly.pdf"));
        when(whatsAppChannel.sendWeeklyReport(anyLong(), anyString(), anyString(), any(), any(), anyString()))
                .thenReturn(acceptedSend());

        router.route(WEEKLY_SO_JSON);

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(objectStorageService).upload(eq(ReportFileNaming.WEEKLY_BUCKET), key.capture(), any(InputStream.class),
                anyLong(), anyString());
        assertThat(key.getValue()).matches("SO/2026-07-13_to_2026-07-19/" + UUID_V4 + "/weekly\\.pdf");
    }

    @Test
    void handleWeeklyReport_sendsToASubDivisionalOfficerToo() throws Exception {
        // Unlike the daily report, the weekly one serves both roles.
        stubOfficerContact(999L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("SDO Kumar");
        when(weeklyReportPdfService.generate(any(), eq(500L), eq("SDO Kumar"), eq("SUB_DIVISIONAL_OFFICER"), any(),
                anyList(), anyList(), anyList(), anyList())).thenAnswer(inv -> reportPdf("weekly_sdo.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString()))
                .thenReturn(URI.create("https://storage.example.org/weekly_sdo.pdf"));
        when(whatsAppChannel.sendWeeklyReport(anyLong(), anyString(), anyString(), any(), any(), anyString()))
                .thenReturn(acceptedSend());

        router.route(WEEKLY_SO_JSON.replace("SECTION_OFFICER", "SUB_DIVISIONAL_OFFICER"));

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(objectStorageService).upload(eq(ReportFileNaming.WEEKLY_BUCKET), key.capture(), any(InputStream.class),
                anyLong(), anyString());
        assertThat(key.getValue()).startsWith("SDO/");
    }

    @Test
    void handleWeeklyReport_rendersEachRoleItsBuiltInLayout() throws Exception {
        stubOfficerContact(999L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("SDO Kumar");
        when(weeklyReportPdfService.generate(any(), anyLong(), anyString(), anyString(), any(),
                anyList(), anyList(), anyList(), anyList())).thenAnswer(inv -> reportPdf("weekly.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString()))
                .thenReturn(URI.create("https://storage.example.org/weekly.pdf"));
        when(whatsAppChannel.sendWeeklyReport(anyLong(), anyString(), anyString(), any(), any(), anyString()))
                .thenReturn(acceptedSend());

        ReportLayout so = defaultReportLayouts.builtIn(ReportKind.WEEKLY, "SECTION_OFFICER").orElseThrow();
        ReportLayout sdo = defaultReportLayouts.builtIn(ReportKind.WEEKLY, "SUB_DIVISIONAL_OFFICER").orElseThrow();

        router.route(WEEKLY_SO_JSON);
        router.route(WEEKLY_SO_JSON.replace("SECTION_OFFICER", "SUB_DIVISIONAL_OFFICER"));

        verify(weeklyReportPdfService).generate(any(), anyLong(), anyString(), eq("SECTION_OFFICER"), drawnWith(so),
                anyList(), anyList(), anyList(), anyList());
        verify(weeklyReportPdfService).generate(any(), anyLong(), anyString(), eq("SUB_DIVISIONAL_OFFICER"),
                drawnWith(sdo), anyList(), anyList(), anyList(), anyList());
    }

    @Test
    void handleWeeklyReport_skipsAnEventWithNoKpis() {
        router.route("""
                {"eventType":"WEEKLY_REPORT_KPIS","tenantId":1,"tenantSchema":"tenant_mp",
                 "officerUserId":500,"officerUserType":"SECTION_OFFICER"}
                """);

        verifyNoInteractions(weeklyReportPdfService);
    }

    @Test
    void handleWeeklyReport_skipsAnEventWithAnUnusableWeekRange() {
        // Without both bounds the report cannot name the period it covers, and guessing one would
        // deliver a week nobody asked for.
        router.route("""
                {"eventType":"WEEKLY_REPORT_KPIS","tenantId":1,"tenantSchema":"tenant_mp",
                 "officerUserId":500,"officerUserType":"SECTION_OFFICER",
                 "kpis":{"weekStart":"13-07-2026","weekEnd":"2026-07-19"}}
                """);

        verifyNoInteractions(weeklyReportPdfService);
    }

    @Test
    void handleWeeklyReport_skipsAnEventWithAnUnusableComparisonWeekRange() {
        // The summary table parses the comparison bounds for its column header, so a malformed one
        // throws mid-render. Skipping here keeps that a permanent skip rather than a retry loop.
        router.route(WEEKLY_SO_JSON.replace("\"previousWeekStart\":\"2026-07-06\"",
                "\"previousWeekStart\":\"06-07-2026\""));

        verifyNoInteractions(weeklyReportPdfService);
    }

    @Test
    void handleWeeklyReport_skipsAnEventMissingTheComparisonWeekRange() {
        router.route("""
                {"eventType":"WEEKLY_REPORT_KPIS","tenantId":1,"tenantSchema":"tenant_mp",
                 "officerUserId":500,"officerUserType":"SECTION_OFFICER",
                 "kpis":{"weekStart":"2026-07-13","weekEnd":"2026-07-19"}}
                """);

        verifyNoInteractions(weeklyReportPdfService);
    }

    @Test
    void handleWeeklyReport_skipsAnEventWithAnInjectableSchemaName() {
        router.route(WEEKLY_SO_JSON.replace("tenant_mp", "tenant_mp; DROP TABLE user_table"));

        verifyNoInteractions(weeklyReportPdfService);
        verifyNoInteractions(objectStorageService);
    }

    @Test
    void handleWeeklyReport_rethrowsWhenTheUploadFailsSoTheReportIsNotLost() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(weeklyReportPdfService.generate(any(), anyLong(), anyString(), anyString(), any(),
                anyList(), anyList(), anyList(), anyList())).thenAnswer(inv -> reportPdf("weekly.pdf"));
        doThrow(new StorageException("Upload failed for key: weekly.pdf"))
                .when(objectStorageService).upload(anyString(), anyString(), any(InputStream.class), anyLong(), anyString());

        assertThatThrownBy(() -> router.route(WEEKLY_SO_JSON)).isInstanceOf(RuntimeException.class);

        verify(whatsAppChannel, never()).sendWeeklyReport(anyLong(), anyString(), anyString(), any(), any(), anyString());
    }

    private static ReportSendOutcome acceptedSend() {
        return ReportSendOutcome.accepted(
                new WhatsAppSendResult("241952654", "880557", ReportDeliveryMode.LINK));
    }

    // ── external delivery store ──────────────────────────────────────────────────
    //
    // Meta downloads a document itself and cannot reach every deployment's store of record, so a
    // document send is staged in the delivery store and sent from there. A link send keeps the record
    // URL, which its approved template's button prefix is frozen to.

    private static final String DELIVERY_BUCKET = "report-delivery";
    private static final String RECORD_URL = "https://storage.example.org/daily_report_x.pdf";

    /** Switches the external delivery store on, answering each staged copy with a URL that names its key. */
    private void withDeliveryStore() {
        ReflectionTestUtils.setField(router, "reportPublisher",
                new ReportPublisher(objectStorageService, deliveryStore, DELIVERY_BUCKET, mock(AutoCloseable.class)));
        lenient().when(deliveryStore.publicUrl(eq(DELIVERY_BUCKET), anyString()))
                .thenAnswer(inv -> URI.create("https://reports.example.org/" + DELIVERY_BUCKET + "/"
                        + inv.getArgument(1, String.class)));
    }

    private void stubDailyReport() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
    }

    private static final String DELIVERY_ESCALATION_JSON = """
            {"eventType":"ESCALATION","officerPhone":"919876500000","officerName":"DO Singh",
             "escalationLevel":2,"tenantId":1,"officerLanguageId":1,
             "officerId":20,"officerWhatsappConnectionId":77,"tenantSchema":"tenant_mp",
             "officerUserType":"JE","correlationId":"corr-delivery",
             "operators":[{"name":"Op A","phoneNumber":"911111111111","schemeName":"S1",
                           "schemeId":"1","soName":"SO X","consecutiveDaysMissed":8,
                           "lastRecordedBfmDate":"2024-01-01"}]}
            """;

    @Test
    void escalation_isSentFromTheDeliveryStore_whenOneIsConfigured() throws Exception {
        withDeliveryStore();
        when(escalationPdfService.generate(anyList(), anyInt(), anyString(), anyString(), anyString()))
                .thenAnswer(inv -> escalationPdf("report.pdf"));
        when(whatsAppSender.escalationDeliveryMode()).thenReturn(ReportDeliveryMode.DOCUMENT);
        when(whatsAppChannel.sendDocumentForOutcome(anyLong(), anyString())).thenReturn(ACCEPTED_SEND);

        router.route(DELIVERY_ESCALATION_JSON);

        verify(objectStorageService).upload(eq("escalation-reports"), matches(UUID_V4 + "/report\\.pdf"),
                any(InputStream.class), anyLong(), anyString());
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(deliveryStore).upload(eq(DELIVERY_BUCKET), key.capture(), any(InputStream.class), anyLong(), anyString());
        assertThat(key.getValue()).startsWith("escalation-reports/").endsWith("/report.pdf");
        verify(whatsAppChannel).sendDocumentForOutcome(77L,
                "https://reports.example.org/" + DELIVERY_BUCKET + "/" + key.getValue());
    }

    /** The sender answers no mode for a suppressed escalation, so no copy leaves the store of record. */
    @Test
    void escalation_isNotStaged_whenTheSenderSuppressesIt() throws Exception {
        withDeliveryStore();
        when(escalationPdfService.generate(anyList(), anyInt(), anyString(), anyString(), anyString()))
                .thenAnswer(inv -> escalationPdf("report.pdf"));
        when(whatsAppSender.escalationDeliveryMode()).thenReturn(null);
        when(objectStorageService.publicUrl(anyString(), anyString()))
                .thenReturn(URI.create("https://storage.example.org/report.pdf"));
        when(whatsAppChannel.sendDocumentForOutcome(anyLong(), anyString())).thenReturn(ACCEPTED_SEND);

        router.route(DELIVERY_ESCALATION_JSON);

        verify(objectStorageService).upload(eq("escalation-reports"), matches(UUID_V4 + "/report\\.pdf"),
                any(InputStream.class), anyLong(), anyString());
        verifyNoInteractions(deliveryStore);
        verify(whatsAppChannel).sendDocumentForOutcome(77L, "https://storage.example.org/report.pdf");
    }

    @Test
    void handleDailyReport_sendsTheDeliveryCopy_whenTheSenderSendsDocuments() throws Exception {
        withDeliveryStore();
        stubDailyReport();
        when(whatsAppSender.dailyReportDeliveryMode()).thenReturn(ReportDeliveryMode.DOCUMENT);
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any())).thenReturn(acceptedSend());

        router.route(DAILY_REPORT_JSON);

        verify(objectStorageService).upload(eq(ReportFileNaming.DAILY_BUCKET), anyString(), any(InputStream.class),
                anyLong(), anyString());
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(deliveryStore).upload(eq(DELIVERY_BUCKET), key.capture(), any(InputStream.class), anyLong(), anyString());
        assertThat(key.getValue()).startsWith(ReportFileNaming.DAILY_BUCKET + "/").endsWith("/daily_report_x.pdf");
        verify(whatsAppChannel).sendDailyReport(12345L,
                "https://reports.example.org/" + DELIVERY_BUCKET + "/" + key.getValue(),
                "SECTION_OFFICER", LocalDate.of(2026, 7, 7), "Binod Nimoli");
    }

    @Test
    void handleDailyReport_sendsTheRecordUrl_whenTheSenderSendsLinks() throws Exception {
        withDeliveryStore();
        stubDailyReport();
        when(whatsAppSender.dailyReportDeliveryMode()).thenReturn(ReportDeliveryMode.LINK);
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create(RECORD_URL));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any())).thenReturn(acceptedSend());

        router.route(DAILY_REPORT_JSON);

        verifyNoInteractions(deliveryStore);
        verify(whatsAppChannel).sendDailyReport(12345L, RECORD_URL, "SECTION_OFFICER", LocalDate.of(2026, 7, 7),
                "Binod Nimoli");
    }

    @Test
    void handleWeeklyReport_storesInTheShapeTheSenderSendsTheWeeklyReportIn() throws Exception {
        withDeliveryStore();
        stubWeeklySend(acceptedSend());
        when(whatsAppSender.weeklyReportDeliveryMode()).thenReturn(ReportDeliveryMode.LINK);

        router.route(WEEKLY_SO_JSON);

        verifyNoInteractions(deliveryStore);
        verify(whatsAppChannel).sendWeeklyReport(12345L, "https://storage.example.org/weekly.pdf", "SECTION_OFFICER",
                LocalDate.of(2026, 7, 13), LocalDate.of(2026, 7, 19), "Binod Nimoli");
    }

    @Test
    void handleWeeklyReport_sendsTheDeliveryCopy_whenTheSenderSendsDocuments() throws Exception {
        withDeliveryStore();
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(weeklyReportPdfService.generate(any(), anyLong(), anyString(), anyString(), any(),
                anyList(), anyList(), anyList(), anyList())).thenAnswer(inv -> reportPdf("weekly.pdf"));
        when(whatsAppSender.weeklyReportDeliveryMode()).thenReturn(ReportDeliveryMode.DOCUMENT);
        when(whatsAppChannel.sendWeeklyReport(anyLong(), anyString(), anyString(), any(), any(), anyString()))
                .thenReturn(acceptedSend());

        router.route(WEEKLY_SO_JSON);

        verify(objectStorageService).upload(eq(ReportFileNaming.WEEKLY_BUCKET),
                matches("SO/2026-07-13_to_2026-07-19/" + UUID_V4 + "/weekly\\.pdf"), any(InputStream.class),
                anyLong(), anyString());
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(deliveryStore).upload(eq(DELIVERY_BUCKET), key.capture(), any(InputStream.class), anyLong(), anyString());
        assertThat(key.getValue()).startsWith(ReportFileNaming.WEEKLY_BUCKET + "/").endsWith("/weekly.pdf");
        verify(whatsAppChannel).sendWeeklyReport(12345L,
                "https://reports.example.org/" + DELIVERY_BUCKET + "/" + key.getValue(),
                "SECTION_OFFICER", LocalDate.of(2026, 7, 13), LocalDate.of(2026, 7, 19), "Binod Nimoli");
    }

    @Test
    void handleDailyReport_aFailedDeliveryUpload_isRecordedAsAnUploadFailure_andRetried() throws Exception {
        withDeliveryStore();
        when(ledger.open(any())).thenReturn(LEDGER_REF);
        stubDailyReport();
        when(whatsAppSender.dailyReportDeliveryMode()).thenReturn(ReportDeliveryMode.DOCUMENT);
        doThrow(new StorageException("Upload failed"))
                .when(deliveryStore).upload(anyString(), anyString(), any(InputStream.class), anyLong(), anyString());

        assertThatThrownBy(() -> router.route(DAILY_REPORT_JSON)).isInstanceOf(RuntimeException.class);

        ArgumentCaptor<LedgerOutcome> outcome = ArgumentCaptor.forClass(LedgerOutcome.class);
        verify(ledger).close(eq(LEDGER_REF), outcome.capture());
        assertThat(outcome.getValue().status()).isEqualTo(DispatchStatus.FAILED_UPLOAD);
        verify(whatsAppChannel, never()).sendDailyReport(anyLong(), anyString(), anyString(), any(), any());
        assertThat(tempDir.resolve("daily_report_x.pdf")).as("kept for recovery").exists();
    }

    // ── weekly terminal log lines ────────────────────────────────────────────────
    //
    // The send-logging helpers are shared by both reports, and used to hard-code the daily prefix. A
    // Section Officer now receives both, so that folded every weekly SENT into the daily total and left
    // every weekly GENERATED with no SENT of its own to reconcile against.

    @Test
    void handleWeeklyReport_logsGeneratedAndSentUnderTheWeeklyPrefix() throws Exception {
        stubWeeklySend(acceptedSend());

        List<String> lines = captureRouterLogs(WEEKLY_SO_JSON);

        assertThat(lines).filteredOn(l -> l.contains("result=SENT")).singleElement()
                .satisfies(line -> assertThat(line)
                        .startsWith("[Router/WEEKLY_REPORT]")
                        .containsPattern("result=SENT role=SECTION_OFFICER tenant=1 officer=500")
                        .contains("providerMsgId=241952654"));
        // GENERATED and SENT have to share a prefix, or the run cannot be reconciled per report.
        assertThat(lines).filteredOn(l -> l.contains("result=GENERATED")).singleElement()
                .satisfies(line -> assertThat(line).startsWith("[Router/WEEKLY_REPORT]"));
        assertThat(lines).noneMatch(l -> l.startsWith("[Router/DAILY_REPORT]"));
    }

    @Test
    void handleWeeklyReport_logsASuppressedSendUnderTheWeeklyPrefix() throws Exception {
        // Weekly delivery ships suppressed until the Meta templates are approved, so this is the shape
        // of a normal run for now — and it must not read as a delivered one.
        stubWeeklySend(ReportSendOutcome.accepted(
                WhatsAppSendResult.suppressed(ReportDeliveryMode.LINK)));

        List<String> lines = captureRouterLogs(WEEKLY_SO_JSON);

        assertThat(lines).noneMatch(l -> l.contains("result=SENT"));
        assertThat(lines).filteredOn(l -> l.contains("result=SUPPRESSED")).singleElement()
                .satisfies(line -> assertThat(line)
                        .startsWith("[Router/WEEKLY_REPORT]")
                        .containsPattern("result=SUPPRESSED role=SECTION_OFFICER tenant=1 officer=500")
                        .contains("mode=LINK"));
    }

    @Test
    void handleWeeklyReport_logsAFailedDeliveryUnderTheWeeklyPrefixAndNamesItInTheThrow() throws Exception {
        stubWeeklySend(ReportSendOutcome.failed(
                WhatsAppSendStage.SEND, "receiver", "Receiver does not exist"));

        String failed = captureRouterLogExpectingRethrow(WEEKLY_SO_JSON, "result=FAILED_DELIVERY");

        assertThat(failed)
                .startsWith("[Router/WEEKLY_REPORT]")
                .containsPattern("result=FAILED_DELIVERY role=SECTION_OFFICER tenant=1 officer=500")
                .contains("stage=SEND")
                .contains("providerErrorKey=receiver");
        // The exception reaches the Kafka container's error handler, so it has to say which report
        // stalled the partition.
        assertThatThrownBy(() -> router.route(WEEKLY_SO_JSON))
                .hasRootCauseMessage("[Router/WEEKLY_REPORT] corr=corr-w"
                        + " WhatsApp weekly report delivery failed at stage=SEND");
    }

    @Test
    void handleWeeklyReport_recordsAnUnconfirmedDeliveryWithTheWeekItCovers() throws Exception {
        stubWeeklySend(ReportSendOutcome.failed(WhatsAppSendStage.TIMEOUT, null,
                "Timeout on blocking read for 30000 MILLISECONDS"));

        List<String> lines = captureRouterLogs(WEEKLY_SO_JSON);

        assertThat(lines).noneMatch(l -> l.contains("result=FAILED_DELIVERY"));
        assertThat(lines).filteredOn(l -> l.contains("result=DELIVERY_UNCONFIRMED")).singleElement()
                .satisfies(line -> assertThat(line)
                        .startsWith("[Router/WEEKLY_REPORT]")
                        .contains("stage=TIMEOUT")
                        // The Monday the reported week opened on — a different fact from a daily
                        // report's date, so it does not borrow that field's name.
                        .contains("weekStart=2026-07-13")
                        .doesNotContain("reportDate="));
    }

    /** The other half of the split: the daily lines keep the prefix and date field they always had. */
    @Test
    void handleDailyReport_keepsItsOwnPrefixAndDateFieldOnTheTerminalLines() throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(),
                anyList(), anyList())).thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString()))
                .thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(ReportSendOutcome.failed(WhatsAppSendStage.TIMEOUT, null,
                        "Timeout on blocking read for 30000 MILLISECONDS"));

        List<String> lines = captureRouterLogs(DAILY_REPORT_JSON);

        assertThat(lines).filteredOn(l -> l.contains("result=DELIVERY_UNCONFIRMED")).singleElement()
                .satisfies(line -> assertThat(line)
                        .startsWith("[Router/DAILY_REPORT]")
                        .contains("reportDate=")
                        .doesNotContain("weekStart="));
        assertThat(lines).noneMatch(l -> l.startsWith("[Router/WEEKLY_REPORT]"));
    }

    // ──────────────────── Phase 0: tenant normalisation at the boundary ─────────

    @Test
    void route_normalisesInviteEmailTenant_fromTenantCode() {
        when(tenantRefResolver.resolve(null, "MP")).thenReturn(new TenantRef(1, "MP"));

        router.route("""
                {"eventType":"SEND_INVITE_EMAIL","to":"sa@mp.gov.in","name":"Dev","role":"FIELD_OFFICER",
                 "inviteLink":"https://link","expiryHours":24,"tenantCode":"MP"}
                """);

        verify(tenantRefResolver).resolve(null, "MP");
        verify(accountEmailService).sendInviteEmail(eq(new TenantRef(1, "MP")),
                anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void route_normalisesInviteEmailTenant_toNone_whenEventCarriesNoTenant() {
        router.route("""
                {"eventType":"SEND_INVITE_EMAIL","to":"super@example.com","name":"Carol","role":"SUPER_USER",
                 "inviteLink":"https://link","expiryHours":24}
                """);

        verify(tenantRefResolver).resolve(null, null);
        verify(accountEmailService).sendInviteEmail(eq(TenantRef.NONE),
                anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void route_normalisesReinviteEmailTenant_fromTenantCode() {
        when(tenantRefResolver.resolve(null, "MP")).thenReturn(new TenantRef(1, "MP"));

        router.route("""
                {"eventType":"SEND_REINVITE_EMAIL","to":"sa@mp.gov.in","name":"Sunita",
                 "inviteLink":"https://link","expiryHours":24,"tenantCode":"MP"}
                """);

        verify(tenantRefResolver).resolve(null, "MP");
        verify(accountEmailService).sendReinviteEmail(eq(new TenantRef(1, "MP")),
                anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void route_normalisesReinviteEmailTenant_toNone_whenEventCarriesNoTenant() {
        router.route("""
                {"eventType":"SEND_REINVITE_EMAIL","to":"super@example.com","name":"Carol",
                 "inviteLink":"https://link","expiryHours":24}
                """);

        verify(tenantRefResolver).resolve(null, null);
        verify(accountEmailService).sendReinviteEmail(eq(TenantRef.NONE),
                anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void route_normalisesPasswordResetTenant_fromBothHalves() {
        when(tenantRefResolver.resolve(1, "MP")).thenReturn(new TenantRef(1, "MP"));

        router.route("""
                {"eventType":"SEND_PASSWORD_RESET_EMAIL","to":"sa@mp.gov.in",
                 "resetLink":"https://link","expiryMinutes":30,"tenantId":1,"tenantCode":"MP"}
                """);

        verify(tenantRefResolver).resolve(1, "MP");
        verify(accountEmailService).sendPasswordResetEmail(eq(new TenantRef(1, "MP")),
                anyString(), anyString(), anyInt(), any());
    }

    @Test
    void route_normalisesPasswordResetTenant_toNone_whenEventCarriesNoTenant() {
        router.route("""
                {"eventType":"SEND_PASSWORD_RESET_EMAIL","to":"super@example.com",
                 "resetLink":"https://link","expiryMinutes":30}
                """);

        verify(tenantRefResolver).resolve(null, null);
        verify(accountEmailService).sendPasswordResetEmail(eq(TenantRef.NONE),
                anyString(), anyString(), anyInt(), any());
    }

    @Test
    void route_loginOtpViaSms_sendsThroughTheSenderResolvedForTheEventsTenant() {
        // PER-TENANT-PROVIDERS: the router holds no sender of its own; it asks for the one that
        // belongs to the tenant the event carries (O2-1).
        SmsSender tenantSender = mock(SmsSender.class);
        TenantRef tenant = new TenantRef(7, "TR");
        when(tenantRefResolver.resolve(7, "TR")).thenReturn(tenant);
        when(channelProviders.smsFor(tenant)).thenReturn(tenantSender);
        when(tenantSender.sendOtpForResult(eq("919876500033"), eq("192837"), eq(5), any())).thenReturn(Mono.just(SMS_ACCEPTED));

        router.route("""
                {"eventType":"SEND_LOGIN_OTP","OTP":"192837","deliveryChannel":"SMS",
                 "officerPhoneNumber":"919876500033","expiryMinutes":5,"tenantId":7,"tenantCode":"TR"}
                """);

        verify(channelProviders).smsFor(tenant);
        verify(tenantSender).sendOtpForResult(eq("919876500033"), eq("192837"), eq(5), any());
        verifyNoInteractions(smsSender);
    }

    @Test
    void route_loginOtpViaSms_resolvesTheSenderPerEvent_soSettingsChangesNeedNoRestart() {
        when(smsSender.sendOtpForResult(anyString(), anyString(), anyInt(), any())).thenReturn(Mono.just(SMS_ACCEPTED));

        String event = """
                {"eventType":"SEND_LOGIN_OTP","OTP":"111111","deliveryChannel":"SMS",
                 "officerPhoneNumber":"919876500034","expiryMinutes":5,"tenantId":3,"tenantCode":"MP"}
                """;
        router.route(event);
        router.route(event);

        verify(channelProviders, times(2)).smsFor(new TenantRef(3, "MP"));
    }

    @Test
    void route_normalisesLoginOtpTenant_fromBothHalves_onTheSmsBranch() {
        when(smsSender.sendOtpForResult(eq("919876500030"), eq("123456"), eq(5), any())).thenReturn(Mono.just(SMS_ACCEPTED));
        when(tenantRefResolver.resolve(1, "MP")).thenReturn(new TenantRef(1, "MP"));

        router.route("""
                {"eventType":"SEND_LOGIN_OTP","OTP":"123456","deliveryChannel":"SMS",
                 "officerPhoneNumber":"919876500030","expiryMinutes":5,"tenantId":1,"tenantCode":"MP"}
                """);

        verify(tenantRefResolver).resolve(1, "MP");
        verify(smsSender).sendOtpForResult(eq("919876500030"), eq("123456"), eq(5), any());
    }

    @Test
    void route_normalisesLoginOtpTenant_toNone_whenEventCarriesNoTenant() {
        when(smsSender.sendOtpForResult(eq("919876500031"), eq("654321"), eq(5), any())).thenReturn(Mono.just(SMS_ACCEPTED));

        router.route("""
                {"eventType":"SEND_LOGIN_OTP","OTP":"654321","deliveryChannel":"SMS",
                 "officerPhoneNumber":"919876500031","expiryMinutes":5}
                """);

        verify(tenantRefResolver).resolve(null, null);
        verify(smsSender).sendOtpForResult(eq("919876500031"), eq("654321"), eq(5), any());
    }

    @Test
    void route_readsJsonNullTenantFieldsAsAbsent_neverAsTheTextNull() {
        when(smsSender.sendOtpForResult(eq("919876500032"), eq("777888"), eq(5), any())).thenReturn(Mono.just(SMS_ACCEPTED));

        router.route("""
                {"eventType":"SEND_LOGIN_OTP","OTP":"777888","deliveryChannel":"SMS",
                 "officerPhoneNumber":"919876500032","expiryMinutes":5,
                 "tenantId":null,"tenantCode":null}
                """);

        verify(tenantRefResolver).resolve(null, null);
    }

    @Test
    void route_doesNotResolveTenant_whenTheEventIsDeadLetteredFirst() {
        router.route("""
                {"eventType":"SEND_INVITE_EMAIL","name":"Dev","inviteLink":"https://link",
                 "expiryHours":24,"tenantCode":"MP"}
                """);

        verify(tenantRefResolver, never()).resolve(any(), any());
        verify(kafkaProducer).publishJson(eq("account-email-dlt"), any());
    }

    private void stubWeeklySend(ReportSendOutcome outcome) throws Exception {
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(weeklyReportPdfService.generate(any(), anyLong(), anyString(), anyString(), any(),
                anyList(), anyList(), anyList(), anyList())).thenAnswer(inv -> reportPdf("weekly.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString()))
                .thenReturn(URI.create("https://storage.example.org/weekly.pdf"));
        when(whatsAppChannel.sendWeeklyReport(anyLong(), anyString(), anyString(), any(), any(), anyString()))
                .thenReturn(outcome);
    }

    /**
     * Writes a stand-in escalation PDF under the report directory, where the router resolves the
     * filename {@code EscalationPdfService} returns, and returns that filename. Used as the stub's
     * answer, so each call writes the file afresh, as the real service does: the router deletes it
     * once it is uploaded.
     */
    private String escalationPdf(String filename) throws IOException {
        Files.write(tempDir.resolve(filename), PDF_BYTES);
        return filename;
    }

    /** Writes a stand-in water-report PDF and returns its path, as the report PDF services do. */
    private Path reportPdf(String filename) throws IOException {
        return Files.write(tempDir.resolve(filename), PDF_BYTES);
    }

    // ── per-tenant report layouts ────────────────────────────────────────────────────────────────

    /** The environment's dashboard URL the resolver falls back to; no support phone is set. */
    private static final String ENV_DASHBOARD_URL = "https://jalsoochak.jjmbrain.in/staff/";

    /** Matches the resolved layout the PDF services are handed by the layout it draws. */
    private static ResolvedReportLayout drawnWith(ReportLayout layout) {
        return argThat(resolved -> resolved != null && resolved.layout().equals(layout));
    }

    /** Stores {@code json} as tenant 1's {@code SITUATION_REPORT_LAYOUT}. */
    private void storeLayoutConfig(String json) {
        when(reportLayoutRepository.findConfigValue(1)).thenReturn(Optional.of(json));
    }

    /** A config giving one role of one report the {@code layout}, and nobody else that report. */
    private static String configFor(String report, String role, String layout) {
        return """
                {"version":1,
                 "settings":{"dashboardUrl":"https://dashboard.example.org/staff/","supportPhone":"1800-000-0000"},
                 "%s":{"roles":{"%s":{"layout":%s}}}}
                """.formatted(report, role, layout);
    }

    /** A daily layout that draws only a summary, so it needs no scheme list. */
    private static final String SUMMARY_ONLY_DAILY_LAYOUT = """
            {"sections":[{"type":"SUMMARY","title":"Summary",
              "columns":[{"field":"LABEL","label":"KPI"},{"field":"VALUE","label":"Today"}],
              "rows":[{"kpi":"TOTAL_SCHEMES","label":"Total schemes"}]}]}
            """;

    /** A daily layout whose lists show Section Officers and villages, which the built-in one does not. */
    private static final String DETAILED_DAILY_LAYOUT = """
            {"sections":[
              {"type":"SCHEME_LIST","list":"NO_SUPPLY","title":"No supply",
               "columns":[{"field":"SCHEME_NAME","label":"Scheme"},
                          {"field":"SECTION_OFFICER_NAMES","label":"JE"},
                          {"field":"SECTION_OFFICER_MOBILES","label":"JE Mobile"},
                          {"field":"VILLAGES","label":"Village"}]},
              {"type":"SCHEME_LIST","list":"ANOMALIES","title":"Anomalies",
               "columns":[{"field":"SCHEME_NAME","label":"Scheme"},
                          {"field":"SECTION_OFFICER_NAMES","label":"JE"},
                          {"field":"VILLAGES","label":"Village"},
                          {"field":"ANOMALY_TYPE","label":"Anomaly"}]}]}
            """;

    /** A weekly layout that draws only the no-supply list. */
    private static final String NO_SUPPLY_ONLY_WEEKLY_LAYOUT = """
            {"sections":[{"type":"SCHEME_LIST","list":"NO_SUPPLY","title":"No supply",
              "columns":[{"field":"SCHEME_NAME","label":"Scheme"}]}]}
            """;

    private static boolean schemeLabelSql(String sql) {
        return sql != null && sql.contains(".scheme_master_table WHERE id IN");
    }

    private static boolean sectionOfficerSql(String sql) {
        return sql != null && sql.contains("= 'SECTION_OFFICER'");
    }

    private static boolean villageSql(String sql) {
        return sql != null && sql.contains(".scheme_lgd_mapping_table");
    }

    @SuppressWarnings("unchecked")
    private void verifyNoSectionOfficerOrVillageLookup() {
        verify(jdbcTemplate, never()).query(argThat(NotificationEventRouterTest::sectionOfficerSql),
                any(RowMapper.class), any(Object[].class));
        verify(jdbcTemplate, never()).query(argThat(NotificationEventRouterTest::villageSql),
                any(RowMapper.class), any(Object[].class));
    }

    @Test
    void handleDailyReport_skipsARoleTheTenantConfigDoesNotList() {
        storeLayoutConfig("{\"version\":1,\"daily\":{\"roles\":{}}}");

        List<String> lines = captureRouterLogs(DAILY_REPORT_JSON, false);

        assertThat(lines).anySatisfy(line -> assertThat(line)
                .contains("result=SKIPPED_NO_LAYOUT role=SECTION_OFFICER tenant=1 officer=500"));
        // Decided before any PII lookup, and nothing was attempted, so there is nothing to record.
        verifyNoInteractions(dailyReportPdfService, jdbcTemplate, piiEncryptionService, ledger);
        verify(whatsAppChannel, never()).sendDailyReport(anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void handleDailyReport_skipsASubDivisionalOfficerWithoutConfigUnderTheNoLayoutTag() {
        String sdoJson = DAILY_REPORT_JSON.replace("\"SECTION_OFFICER\"", "\"SUB_DIVISIONAL_OFFICER\"");

        List<String> lines = captureRouterLogs(sdoJson, false);

        assertThat(lines).anySatisfy(line -> assertThat(line)
                .contains("result=SKIPPED_NO_LAYOUT role=SUB_DIVISIONAL_OFFICER tenant=1 officer=500"));
        verifyNoInteractions(dailyReportPdfService, ledger);
    }

    @Test
    void handleWeeklyReport_skipsARoleTheTenantConfigDoesNotList() {
        storeLayoutConfig(configFor("weekly", "SUB_DIVISIONAL_OFFICER", NO_SUPPLY_ONLY_WEEKLY_LAYOUT));

        List<String> lines = captureRouterLogs(WEEKLY_SO_JSON, false);

        assertThat(lines).anySatisfy(line -> assertThat(line)
                .contains("result=SKIPPED_NO_LAYOUT role=SECTION_OFFICER tenant=1 officer=500"));
        verifyNoInteractions(weeklyReportPdfService, jdbcTemplate, piiEncryptionService, ledger);
        verify(whatsAppChannel, never()).sendWeeklyReport(anyLong(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void handleDailyReport_rendersATenantsOwnLayoutForASubDivisionalOfficer() throws Exception {
        storeLayoutConfig(configFor("daily", "SUB_DIVISIONAL_OFFICER", SUMMARY_ONLY_DAILY_LAYOUT));
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("SDO Kumar");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("SDO Kumar"), eq("SUB_DIVISIONAL_OFFICER"), any(),
                anyList(), anyList())).thenAnswer(inv -> reportPdf("daily_sdo.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString()))
                .thenReturn(URI.create("https://storage.example.org/daily_sdo.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), eq("SUB_DIVISIONAL_OFFICER"), any(), anyString()))
                .thenReturn(acceptedSend());

        router.route(DAILY_REPORT_JSON.replace("\"SECTION_OFFICER\"", "\"SUB_DIVISIONAL_OFFICER\""));

        ArgumentCaptor<ResolvedReportLayout> layout = ArgumentCaptor.forClass(ResolvedReportLayout.class);
        verify(dailyReportPdfService).generate(any(), eq(500L), eq("SDO Kumar"), eq("SUB_DIVISIONAL_OFFICER"),
                layout.capture(), anyList(), anyList());
        assertThat(layout.getValue().layout().sections()).singleElement()
                .satisfies(section -> assertThat(section.title()).isEqualTo("Summary"));
        // The tenant's own settings, over the environment's.
        assertThat(layout.getValue().dashboardUrl()).isEqualTo("https://dashboard.example.org/staff/");
        assertThat(layout.getValue().supportPhone()).isEqualTo("1800-000-0000");
        verify(whatsAppChannel).sendDailyReport(eq(12345L), anyString(), eq("SUB_DIVISIONAL_OFFICER"), any(),
                eq("SDO Kumar"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleDailyReport_resolvesNoListTheLayoutDoesNotDraw() throws Exception {
        storeLayoutConfig(configFor("daily", "SECTION_OFFICER", SUMMARY_ONLY_DAILY_LAYOUT));
        stubDailyReport();
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create(RECORD_URL));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), anyString()))
                .thenReturn(acceptedSend());

        router.route(DAILY_REPORT_JSON);

        // The event carries no-supply schemes and an anomaly, but nothing draws them.
        verify(jdbcTemplate, never()).query(argThat(NotificationEventRouterTest::schemeLabelSql),
                any(RowMapper.class), any(Object[].class));
        verify(dailyReportPdfService).generate(any(), eq(500L), anyString(), anyString(), any(),
                eq(List.of()), eq(List.of()));
    }

    @Test
    void handleDailyReport_theBuiltInLayoutLooksUpNoSectionOfficersOrVillages() throws Exception {
        stubDailyReport();
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create(RECORD_URL));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), anyString()))
                .thenReturn(acceptedSend());

        router.route(DAILY_REPORT_JSON);

        verifyNoSectionOfficerOrVillageLookup();
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleDailyReport_looksUpSectionOfficersAndVillagesWhenTheLayoutShowsThem() throws Exception {
        storeLayoutConfig(configFor("daily", "SECTION_OFFICER", DETAILED_DAILY_LAYOUT));
        stubDailyReport();
        // Scheme 11 has no supply and an anomaly; scheme 12 has no supply only.
        when(jdbcTemplate.query(argThat(NotificationEventRouterTest::sectionOfficerSql), any(RowMapper.class),
                any(Object[].class)))
                .thenAnswer(inv -> {
                    RowMapper<Object> rm = inv.getArgument(1);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getInt("scheme_id")).thenReturn(11);
                    when(rs.getString("title")).thenReturn("enc-so");
                    when(rs.getString("phone_number")).thenReturn("enc-so-phone");
                    return List.of(rm.mapRow(rs, 0));
                });
        when(jdbcTemplate.query(argThat(NotificationEventRouterTest::villageSql), any(RowMapper.class),
                any(Object[].class)))
                .thenAnswer(inv -> {
                    RowMapper<Object> rm = inv.getArgument(1);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getInt("scheme_id")).thenReturn(11);
                    when(rs.getString("title")).thenReturn("Rampur");
                    return List.of(rm.mapRow(rs, 0));
                });
        // Lenient: the officer's own null phone is decrypted before these are, which strict stubs would flag.
        lenient().when(piiEncryptionService.safeDecrypt("enc-so")).thenReturn("Alice Das");
        lenient().when(piiEncryptionService.safeDecrypt("enc-so-phone")).thenReturn("919000000009");
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create(RECORD_URL));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), anyString()))
                .thenReturn(acceptedSend());

        router.route(DAILY_REPORT_JSON);

        ArgumentCaptor<List<ReportSchemeRow>> noSupply = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<ReportSchemeRow>> anomalies = ArgumentCaptor.forClass(List.class);
        verify(dailyReportPdfService).generate(any(), eq(500L), anyString(), anyString(), any(),
                noSupply.capture(), anomalies.capture());
        assertThat(noSupply.getValue()).extracting(ReportSchemeRow::getSchemeId).containsExactly(11, 12);
        assertThat(noSupply.getValue().get(0).getSectionOfficerNames()).isEqualTo("Alice Das");
        assertThat(noSupply.getValue().get(0).getSectionOfficerMobiles()).isEqualTo("919000000009");
        assertThat(noSupply.getValue().get(0).getVillageNames()).isEqualTo("Rampur");
        // An anomaly row carries every field its scheme resolved to, not just the ones the built-in shows.
        ReportSchemeRow anomaly = anomalies.getValue().get(0);
        assertThat(anomaly.getSchemeId()).isEqualTo(11);
        assertThat(anomaly.getSectionOfficerNames()).isEqualTo("Alice Das");
        assertThat(anomaly.getSectionOfficerMobiles()).isEqualTo("919000000009");
        assertThat(anomaly.getVillageNames()).isEqualTo("Rampur");
        assertThat(anomaly.getAnomalyType()).isNotBlank();
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleWeeklyReport_resolvesOnlyTheListsTheLayoutDraws() throws Exception {
        storeLayoutConfig(configFor("weekly", "SECTION_OFFICER", NO_SUPPLY_ONLY_WEEKLY_LAYOUT));
        stubWeeklySend(acceptedSend());

        router.route(WEEKLY_SO_JSON);

        // No supply is scheme 11; the 1-3 day (12) and low-LPCD (13) lists are not drawn.
        verify(jdbcTemplate).query(argThat(NotificationEventRouterTest::schemeLabelSql), any(RowMapper.class), eq(11));
        verify(jdbcTemplate, never()).query(argThat(NotificationEventRouterTest::schemeLabelSql),
                any(RowMapper.class), eq(12));
        verify(jdbcTemplate, never()).query(argThat(NotificationEventRouterTest::schemeLabelSql),
                any(RowMapper.class), eq(13));
        verifyNoSectionOfficerOrVillageLookup();
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleWeeklyReport_theBuiltInLayoutsIssueTheSameLookupsAsBefore() throws Exception {
        stubWeeklySend(acceptedSend());

        router.route(WEEKLY_SO_JSON);

        // Section Officer: all three lists, with no officer or village detail.
        for (int schemeId : new int[] {11, 12, 13}) {
            verify(jdbcTemplate).query(argThat(NotificationEventRouterTest::schemeLabelSql), any(RowMapper.class),
                    eq(schemeId));
        }
        verifyNoSectionOfficerOrVillageLookup();

        router.route(WEEKLY_SO_JSON.replace("SECTION_OFFICER", "SUB_DIVISIONAL_OFFICER"));

        // Sub-Divisional Officer: no 1-3 day list, and officers and villages on the other two.
        verify(jdbcTemplate, times(2)).query(argThat(NotificationEventRouterTest::schemeLabelSql),
                any(RowMapper.class), eq(11));
        verify(jdbcTemplate, times(1)).query(argThat(NotificationEventRouterTest::schemeLabelSql),
                any(RowMapper.class), eq(12));
        for (int schemeId : new int[] {11, 13}) {
            verify(jdbcTemplate).query(argThat(NotificationEventRouterTest::sectionOfficerSql), any(RowMapper.class),
                    eq(schemeId));
            verify(jdbcTemplate).query(argThat(NotificationEventRouterTest::villageSql), any(RowMapper.class),
                    eq(schemeId));
        }
    }

    @Test
    void handleDailyReport_anUnusableConfigFallsBackToTheBuiltInLayoutAndIsCounted() throws Exception {
        storeLayoutConfig("{not json");
        stubDailyReport();
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create(RECORD_URL));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), anyString()))
                .thenReturn(acceptedSend());
        ReportLayout builtIn = defaultReportLayouts.builtIn(ReportKind.DAILY, "SECTION_OFFICER").orElseThrow();

        router.route(DAILY_REPORT_JSON);

        verify(dailyReportPdfService).generate(any(), eq(500L), anyString(), eq("SECTION_OFFICER"), drawnWith(builtIn),
                anyList(), anyList());
        verify(whatsAppChannel).sendDailyReport(anyLong(), anyString(), anyString(), any(), anyString());
        assertThat(meters.counter("report.layout.fallback", "report", "daily").count()).isEqualTo(1.0);
    }

    // ── delivery ledger ──────────────────────────────────────────────────────────────────────────

    private static final LedgerRef LEDGER_REF =
            new LedgerRef("tenant_mp", "7d0f6c0a-1111-2222-3333-444455556666", 1, true, System.nanoTime());

    /**
     * Every event the router handles either sends something — and must record it in the ledger — or is
     * listed here as sending nothing. A new {@code case} in {@code route()} fails this test until it is
     * classified, so a send path cannot be added without its ledger record by accident.
     */
    private static final Set<String> RECORDED_EVENTS = Set.of(
            "NUDGE", "ESCALATION", "DAILY_REPORT_KPIS", "WEEKLY_REPORT_KPIS", "SEND_WELCOME_MESSAGE",
            "SEND_WELCOME_MESSAGE_ADMIN", "SEND_LOGIN_OTP", "SEND_INVITE_EMAIL", "SEND_REINVITE_EMAIL",
            "SEND_PASSWORD_RESET_EMAIL");
    private static final Set<String> NON_DELIVERY_EVENTS = Set.of("STAFF_SYNC_COMPLETED", "UPDATE_USER_LANGUAGE");

    @Test
    void ledger_everyRoutedEventIsEitherRecordedOrDeclaredNonDelivery() throws Exception {
        String source = Files.readString(Path.of(
                "src/main/java/org/arghyam/jalsoochak/message/service/NotificationEventRouter.java"));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("case \"([A-Z_]+)\" ->").matcher(source);
        Set<String> routed = new java.util.TreeSet<>();
        while (m.find()) {
            routed.add(m.group(1));
        }
        Set<String> classified = new java.util.TreeSet<>(RECORDED_EVENTS);
        classified.addAll(NON_DELIVERY_EVENTS);

        assertThat(routed).isEqualTo(classified);
    }

    @Test
    void ledger_aDeliveredDailyReportIsOpenedBeforeTheSend_andClosedWithTheProvidersMessageId() throws Exception {
        when(ledger.open(any())).thenReturn(LEDGER_REF);
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), eq(500L), eq("Binod Nimoli"), eq("SECTION_OFFICER"), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_x.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/daily_report_x.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any())).thenReturn(acceptedSend());

        router.route(DAILY_REPORT_JSON);

        ArgumentCaptor<LedgerEntry> entry = ArgumentCaptor.forClass(LedgerEntry.class);
        ArgumentCaptor<LedgerOutcome> outcome = ArgumentCaptor.forClass(LedgerOutcome.class);
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(ledger, whatsAppChannel);
        order.verify(ledger).open(entry.capture());
        order.verify(whatsAppChannel).sendDailyReport(anyLong(), anyString(), anyString(), any(), any());
        order.verify(ledger).close(eq(LEDGER_REF), outcome.capture());

        assertThat(entry.getValue().type()).isEqualTo(NotificationType.DAILY_REPORT);
        assertThat(entry.getValue().channel()).isEqualTo(LedgerChannel.WHATSAPP);
        assertThat(entry.getValue().tenantSchema()).isEqualTo("tenant_mp");
        assertThat(entry.getValue().tenantId()).isEqualTo(1);
        assertThat(entry.getValue().userId()).isEqualTo(500L);
        assertThat(entry.getValue().userType()).isEqualTo("SECTION_OFFICER");
        assertThat(entry.getValue().contactRef()).isEqualTo("12345");
        assertThat(entry.getValue().subjectDate()).isEqualTo(LocalDate.of(2026, 7, 7));
        assertThat(outcome.getValue().status()).isEqualTo(DispatchStatus.ACCEPTED);
        assertThat(outcome.getValue().acceptance().providerMessageId()).isEqualTo("241952654");
        assertThat(outcome.getValue().templateRef()).isEqualTo("880557");
    }

    @Test
    void ledger_aDailyReportWithNoContactIsRecordedAsSkipped() {
        stubOfficerContact(null, null, null);
        when(piiEncryptionService.safeDecrypt(any())).thenReturn(null);

        router.route(DAILY_REPORT_JSON);

        ArgumentCaptor<LedgerOutcome> outcome = ArgumentCaptor.forClass(LedgerOutcome.class);
        verify(ledger).recordOutcome(argThat(e -> e.type() == NotificationType.DAILY_REPORT && e.userId() == 500L),
                outcome.capture());
        assertThat(outcome.getValue().status()).isEqualTo(DispatchStatus.SKIPPED_NO_CONTACT);
        verify(ledger, never()).open(any());
    }

    @Test
    void ledger_aReportThatFailsToBuildIsClosedAsAGenerationFailure() throws Exception {
        when(ledger.open(any())).thenReturn(LEDGER_REF);
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), anyLong(), anyString(), anyString(), any(), anyList(), anyList()))
                .thenThrow(new IllegalStateException("font missing"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> router.route(DAILY_REPORT_JSON))
                .isInstanceOf(RuntimeException.class);

        verify(ledger).close(eq(LEDGER_REF), argThat(o -> o.status() == DispatchStatus.FAILED_GENERATION));
    }

    @Test
    void ledger_aRejectedReportIsClosedWithTheStageAndTheProvidersKey() throws Exception {
        when(ledger.open(any())).thenReturn(LEDGER_REF);
        stubOfficerContact(12345L, "enc-title", null);
        when(piiEncryptionService.safeDecrypt("enc-title")).thenReturn("Binod Nimoli");
        when(dailyReportPdfService.generate(any(), anyLong(), anyString(), anyString(), any(), anyList(), anyList()))
                .thenAnswer(inv -> reportPdf("daily_report_y.pdf"));
        when(objectStorageService.publicUrl(anyString(), anyString())).thenReturn(URI.create("https://storage.example.org/y.pdf"));
        when(whatsAppChannel.sendDailyReport(anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(ReportSendOutcome.failed(WhatsAppSendStage.TIMEOUT, null, "timed out"));

        router.route(DAILY_REPORT_JSON);

        verify(ledger).close(eq(LEDGER_REF), argThat(o -> o.status() == DispatchStatus.DELIVERY_UNCONFIRMED
                && "TIMEOUT".equals(o.failureStage())));
    }

    @Test
    void ledger_anSmsOtpIsClosedWithTheProvidersMessageId_offTheEventLoop() {
        when(ledger.open(any())).thenReturn(LEDGER_REF);
        when(ledger.schemaFor(any())).thenReturn("tenant_mp");
        when(smsSender.providerId()).thenReturn("sms-provider");
        when(smsSender.sendOtpForResult(anyString(), anyString(), anyInt(), any())).thenReturn(Mono.just(SMS_ACCEPTED));

        router.route("""
                {"eventType":"SEND_LOGIN_OTP","OTP":"123456","deliveryChannel":"SMS",
                 "officerPhoneNumber":"919876500040","tenantId":1,"tenantCode":"MP","userId":44}
                """);

        ArgumentCaptor<LedgerEntry> entry = ArgumentCaptor.forClass(LedgerEntry.class);
        verify(ledger).open(entry.capture());
        assertThat(entry.getValue().type()).isEqualTo(NotificationType.LOGIN_OTP);
        assertThat(entry.getValue().channel()).isEqualTo(LedgerChannel.SMS);
        assertThat(entry.getValue().provider()).isEqualTo("sms-provider");
        assertThat(entry.getValue().userId()).isEqualTo(44L);
        assertThat(entry.getValue().metadata()).doesNotContainValue("123456");
        verify(smsSender).sendOtpForResult("919876500040", "123456", 5, LEDGER_REF.trackingRef());
        verify(ledger, org.mockito.Mockito.timeout(2000)).close(eq(LEDGER_REF),
                argThat(o -> o.status() == DispatchStatus.ACCEPTED
                        && "sms-uuid-1".equals(o.acceptance().providerMessageId())));
    }

    @Test
    void ledger_anInviteCarriesItsTypeAndAdminUserToTheEmailService() {
        router.route("""
                {"eventType":"SEND_INVITE_EMAIL","to":"op@tenant.in","name":"Mohan","role":"STATE_ADMIN",
                 "inviteLink":"https://link","expiryHours":24,"tenantId":1,"tenantCode":"MP","adminUserId":9}
                """);

        verify(accountEmailService).sendInviteEmail(eq(new TenantRef(1, "MP")), anyString(), anyString(),
                anyString(), anyString(), anyInt(),
                argThat(e -> e.type() == NotificationType.INVITE && e.adminUserId() == 9L
                        && "STATE_ADMIN".equals(e.userType())));
    }

    @Test
    void ledger_aNudgeWithNoWayToReachTheOperatorIsRecordedWithoutTouchingTheProvider() {
        router.route("""
                {"eventType":"NUDGE","recipientPhone":"","operatorName":"Ramesh","tenantId":1,
                 "userId":10,"tenantSchema":"tenant_mp","nudgeDate":"2026-10-05"}
                """);

        verify(ledger).recordOutcome(argThat(e -> e.type() == NotificationType.NUDGE
                        && LocalDate.of(2026, 10, 5).equals(e.subjectDate())),
                argThat(o -> o.status() == DispatchStatus.SKIPPED_NO_CONTACT));
        verifyNoInteractions(whatsAppSender, whatsAppChannel);
    }

    @Test
    void ledger_aLanguageUpdateSendsNothingAndRecordsNothing() {
        stubContactLookup("mp", "919876543210",
                List.of(new NotificationEventRouter.UserContactInfo(42L, "Ramesh", 10L)));

        router.route("""
                {"eventType":"UPDATE_USER_LANGUAGE","tenantCode":"mp","whatsappLanguageId":3,
                 "pumpOperatorPhones":["919876543210"]}
                """);

        verifyNoInteractions(ledger);
    }
}
