package org.arghyam.jalsoochak.telemetry.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.arghyam.jalsoochak.telemetry.channel.MeterRegister;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannel;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannelResolver;
import org.arghyam.jalsoochak.telemetry.channel.ReportingChannel;
import org.arghyam.jalsoochak.telemetry.dto.requests.IntroRequest;
import org.arghyam.jalsoochak.telemetry.dto.requests.IssueReportRequest;
import org.arghyam.jalsoochak.telemetry.dto.requests.LocationReadingRequest;
import org.arghyam.jalsoochak.telemetry.dto.requests.ManualReadingRequest;
import org.arghyam.jalsoochak.telemetry.dto.requests.MeterChangeRequest;
import org.arghyam.jalsoochak.telemetry.dto.requests.UpdatedPreviousReadingRequest;
import org.arghyam.jalsoochak.telemetry.dto.response.CreateReadingResponse;
import org.arghyam.jalsoochak.telemetry.dto.response.IntroResponse;
import org.arghyam.jalsoochak.telemetry.dto.response.TelemetryErrorCode;
import org.arghyam.jalsoochak.telemetry.event.TelemetryEventPublisher;
import org.arghyam.jalsoochak.telemetry.repository.TenantAnomalyRecord;
import org.arghyam.jalsoochak.telemetry.repository.TenantConfigRepository;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryConfirmedReadingSnapshot;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryFlowReadingDetails;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryLatestFlowReadingRecord;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryOperatorWithSchema;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryPendingMeterChangeRecord;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryReadingRecord;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryTenantRepository;
import org.arghyam.jalsoochak.telemetry.service.capture.CaptureInput;
import org.arghyam.jalsoochak.telemetry.service.capture.CaptureOutcome;
import org.arghyam.jalsoochak.telemetry.service.capture.CapturedReading;
import org.arghyam.jalsoochak.telemetry.service.capture.PduDayLimit;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousGuard;
import org.arghyam.jalsoochak.telemetry.service.capture.SubmittedValueCapture;
import org.arghyam.jalsoochak.telemetry.service.location.LocationAffinityService;
import org.arghyam.jalsoochak.telemetry.service.location.LocationVerdict;
import org.arghyam.jalsoochak.telemetry.service.location.ReadingSubmission;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.arghyam.jalsoochak.telemetry.util.ReadingTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Service
@Slf4j
public class MeterReadingConversationService {
    /**
     * Allowlist for operator-supplied free-text issue reasons.
     *
     * <p>{@code \p{L}}, {@code \p{N}} and {@code \p{M}} are Unicode categories, so Devanagari and
     * every other Indic script pass while {@code <}, {@code >}, quotes, control characters and
     * zero-width or bidi-override characters are refused.
     *
     * <p><strong>{@code \p{M}} is not optional.</strong> Indic vowel signs and the virama are
     * combining marks in category {@code Mn}/{@code Mc}, not letters — "पानी" is
     * {@code Lo Mc Lo Mc}. Without {@code \p{M}} this pattern rejects essentially all real Hindi
     * text, which is what it did until a CWE-20 remediation added the category: Hindi-speaking
     * operators could not file a free-text reason at all. Any future edit here must be checked
     * against a non-Latin script, not just ASCII.
     *
     * <p><strong>A mark is only ever allowed after a base character.</strong> Every space-separated
     * token must open with a letter or number, and {@code \p{M}} is admitted only from the second
     * character of a token onwards. A combining mark carries no meaning alone — no real Indic word
     * starts with a vowel sign or a virama — and until this was tightened {@code \p{M}} sat in the
     * leading character class, so a reason consisting only of marks passed the allowlist and was
     * stored to be rendered stacked over whatever text displayed it.
     *
     * <p>Deliberately admits <strong>no punctuation</strong> — not even a comma — which is a
     * knowing trade-off: it keeps the rule identical across every free-text reason path, and the
     * localised operator-facing copy at {@code ConversationLocalizationService} ("Issue reason can only
     * contain letters, numbers, and spaces.") states this rule verbatim. <strong>Widening this
     * pattern to punctuation means rewriting that copy in every configured language</strong>; the
     * two must change together. Combining marks need no copy change — a reader sees them as part
     * of a letter.
     *
     * <p>Applied only to input that matched no configured reason — see
     * {@link #requireStorableIssueReason}.
     */
    private static final Pattern ISSUE_REASON_ALLOWED = Pattern.compile(
            "^[\\p{L}\\p{N}][\\p{L}\\p{N}\\p{M}]*(?: +[\\p{L}\\p{N}][\\p{L}\\p{N}\\p{M}]*)*$");
    /** A tenant's legacy issue-report prompt that is replaced by the built-in one. */
    private static final String LEGACY_ISSUE_PROMPT_ENGLISH =
            "Please type your issue in a few words.";
    private static final String LEGACY_ISSUE_PROMPT_HINDI =
            "कृपया अपनी समस्या संक्षेप में लिखें।";

    /** LOCATION-AFFINITY: {@code WHATSAPP_MESSAGE_TEMPLATES} screen holding the boundary warning. */
    private static final String LOCATION_BOUNDARY_SCREEN = "LOCATION_BOUNDARY";
    /** Legacy per-language config key, suffixed with the normalized language name. */
    private static final String LOCATION_BOUNDARY_CONFIG_KEY = "location_boundary_warning";

    private static final List<ConversationMessageCode> DEFAULT_ISSUE_REASONS = List.of(
            ConversationMessageCode.ISSUE_REASON_METER_REPLACED,
            ConversationMessageCode.ISSUE_REASON_METER_NOT_WORKING,
            ConversationMessageCode.ISSUE_REASON_METER_DAMAGE,
            ConversationMessageCode.ISSUE_REASON_INCORRECT_PREVIOUS_READING,
            ConversationMessageCode.ISSUE_REASON_NO_WATER_SUPPLY,
            ConversationMessageCode.ISSUE_REASON_OTHERS
    );
    private static final List<String> DEFAULT_ISSUE_REASON_SELECTION_KEYS = List.of(
            "meterReplaced",
            "meterNotWorking",
            "meterDamage",
            "incorrectReadingEnteredPreviously",
            "noWaterSupplied",
            "others"
    );
    private static final List<ConversationMessageCode> TELEMETRY_ISSUE_REASONS = List.of(
            ConversationMessageCode.ISSUE_REASON_METER_REPLACED,
            ConversationMessageCode.ISSUE_REASON_METER_NOT_WORKING,
            ConversationMessageCode.ISSUE_REASON_METER_DAMAGED,
            ConversationMessageCode.ISSUE_REASON_NO_WATER_SUPPLY,
            ConversationMessageCode.ISSUE_REASON_OTHERS
    );
    private static final List<String> TELEMETRY_ISSUE_REASON_SELECTION_KEYS = List.of(
            "meterReplaced",
            "meterNotWorking",
            "meterDamaged",
            "noWaterSupplied",
            "others"
    );
    private static final Set<String> ISSUE_REPORT_ANOMALY_SELECTION_KEYS = Set.of(
            "meterNotWorking",
            "meterDamage",
            "meterDamaged",
            "noReadingSubmission",
            "noWaterSupply",
            "noWaterSupplied",
            "others"
    );
    /**
     * The reasons tenant-service seeds into a tenant's {@code METER_CHANGE_REASONS} and
     * {@code SUPPLY_OUTAGE_REASONS}, by id: its {@code tenant.defaults} in application.yml.
     */
    private static final Map<String, ConversationMessageCode> DEFAULT_REASON_CODES = Map.ofEntries(
            Map.entry("METER_REPLACED", ConversationMessageCode.ISSUE_REASON_METER_REPLACED),
            Map.entry("METER_NOT_WORKING", ConversationMessageCode.ISSUE_REASON_METER_NOT_WORKING),
            Map.entry("METER_DAMAGED", ConversationMessageCode.ISSUE_REASON_METER_DAMAGED),
            Map.entry("ELECTRICITY_SUPPLY_DISCONNECTED", ConversationMessageCode.SUPPLY_REASON_ELECTRICITY_DISCONNECTED),
            Map.entry("NO_ELECTRICITY_SUPPLY_TODAY", ConversationMessageCode.SUPPLY_REASON_NO_ELECTRICITY_TODAY),
            Map.entry("PUMP_FAILURE", ConversationMessageCode.SUPPLY_REASON_PUMP_FAILURE),
            Map.entry("PIPELINE_BREAK", ConversationMessageCode.SUPPLY_REASON_PIPELINE_BREAK),
            Map.entry("WATER_QUALITY_ISSUES", ConversationMessageCode.SUPPLY_REASON_WATER_QUALITY),
            Map.entry("SOURCE_DRYING", ConversationMessageCode.SUPPLY_REASON_SOURCE_DRYING),
            Map.entry("NATURAL_CALAMITY", ConversationMessageCode.SUPPLY_REASON_NATURAL_CALAMITY),
            Map.entry("OTHERS", ConversationMessageCode.ISSUE_REASON_OTHERS)
    );

    private final OperatorContextService operatorContextService;
    private final ConversationLocalizationService localizationService;
    private final TenantConfigRepository tenantConfigRepository;
    private final ConversationTemplateService templatesService;
    private final TelemetryTenantRepository telemetryTenantRepository;
    private final TelemetryEventPublisher telemetryEventPublisher;
    private final ObjectMapper objectMapper;
    private final LocationAffinityService locationAffinityService;
    private final ReadingChannelResolver readingChannelResolver;
    private final ReadingRepublisher readingRepublisher;
    private final SubmittedValueCapture submittedValueCapture;
    private final PduDayLimit pduDayLimit;
    private final ConversationSchemeResolver conversationSchemeResolver;
    private final ConversationMessageResolver messageResolver;
    private final ReadingBelowPreviousGuard readingBelowPreviousGuard;

    public MeterReadingConversationService(OperatorContextService operatorContextService,
                                           ConversationLocalizationService localizationService,
                                           TenantConfigRepository tenantConfigRepository,
                                           ConversationTemplateService templatesService,
                                           TelemetryTenantRepository telemetryTenantRepository,
                                           TelemetryEventPublisher telemetryEventPublisher,
                                           ObjectMapper objectMapper,
                                           LocationAffinityService locationAffinityService,
                                           ReadingChannelResolver readingChannelResolver,
                                           ReadingRepublisher readingRepublisher,
                                           SubmittedValueCapture submittedValueCapture,
                                           PduDayLimit pduDayLimit,
                                           ConversationSchemeResolver conversationSchemeResolver,
                                           ConversationMessageResolver messageResolver,
                                           ReadingBelowPreviousGuard readingBelowPreviousGuard) {
        this.operatorContextService = operatorContextService;
        this.localizationService = localizationService;
        this.tenantConfigRepository = tenantConfigRepository;
        this.templatesService = templatesService;
        this.telemetryTenantRepository = telemetryTenantRepository;
        this.telemetryEventPublisher = telemetryEventPublisher;
        this.objectMapper = objectMapper;
        this.locationAffinityService = locationAffinityService;
        this.readingChannelResolver = readingChannelResolver;
        this.readingRepublisher = readingRepublisher;
        this.submittedValueCapture = submittedValueCapture;
        this.pduDayLimit = pduDayLimit;
        this.conversationSchemeResolver = conversationSchemeResolver;
        this.messageResolver = messageResolver;
        this.readingBelowPreviousGuard = readingBelowPreviousGuard;
    }

    public IntroResponse meterChangeMessage(IntroRequest request) {
        return meterChangeMessage(MeterChangeRequest.builder().contactId(request.getContactId()).build());
    }

    public IntroResponse meterChangeMessage(MeterChangeRequest request) {
        try {
            if (request.getContactId() == null || request.getContactId().isBlank()) {
                throw new IllegalStateException("contactId is required");
            }

            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());
            Integer tenantId = operatorWithSchema.operator().tenantId();
            if (tenantId == null) {
                throw new IllegalStateException("Operator tenant could not be resolved");
            }

            String languageKey = localizationService.normalizeLanguageKey(operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId));

            String prompt = tenantConfigRepository.findMeterChangePrompt(tenantId, languageKey)
                    .orElseThrow(() -> new IllegalStateException(
                            "meter change prompt is not configured. Add meter_change_prompt or meter_change_prompt_" + languageKey));

            List<String> reasons = tenantConfigRepository.findMeterChangeReasons(tenantId, languageKey);
            if (reasons.isEmpty()) {
                throw new IllegalStateException(
                        "No meter change reasons configured. Add meter_change_reason_1, meter_change_reason_2... or language-specific keys.");
            }

            StringBuilder message = new StringBuilder(prompt.trim());
            for (int i = 0; i < reasons.size(); i++) {
                message.append("\n")
                        .append(i + 1)
                        .append(". ")
                        .append(reasons.get(i));
            }

            return IntroResponse.builder()
                    .success(true)
                    .message(message.toString())
                    .build();
        } catch (Exception e) {
            logFailure("Error building meter change reasons", request.getContactId(), e);
            return IntroResponse.builder()
                    .success(false)
                    .message(messageResolver.get(ConversationMessageCode.METER_CHANGE_REASONS_NOT_PREPARED,
                            localizationService.resolveLanguageKeyForContact(request.getContactId())))
                    .build();
        }
    }

    public IntroResponse takeMeterReadingMessage(MeterChangeRequest request) {
        try {
            if (request.getContactId() == null || request.getContactId().isBlank()) {
                throw new IllegalStateException("contactId is required");
            }
            if (request.getReason() == null || request.getReason().isBlank()) {
                throw new IllegalStateException("meter change reason selection is required");
            }

            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());

            Integer tenantId = operatorWithSchema.operator().tenantId();
            if (tenantId == null) {
                throw new IllegalStateException("Operator tenant could not be resolved");
            }

            String languageKey = localizationService.normalizeLanguageKey(operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId));

            List<String> reasons = tenantConfigRepository.findMeterChangeReasons(tenantId, languageKey);
            if (reasons.isEmpty()) {
                throw new IllegalStateException(
                        "No meter change reasons configured. Add meter_change_reason_1, meter_change_reason_2... or language-specific keys.");
            }
            String selectedReason = resolveSelection(request.getReason(), reasons)
                    .orElseThrow(() -> new IllegalStateException("Invalid meter change reason selection"));

            Long schemeId = conversationSchemeResolver.require(operatorWithSchema);

            String correlationId = telemetryTenantRepository.upsertPendingMeterChangeRecord(
                    operatorWithSchema.schemaName(),
                    schemeId,
                    operatorWithSchema.operator().id(),
                    ReadingTime.now(),
                    selectedReason,
                    ReportingChannel.WHATSAPP
            );

            String prompt = tenantConfigRepository.findTakeMeterReadingPrompt(tenantId, languageKey)
                    .orElseGet(() -> messageResolver.get(ConversationMessageCode.TAKE_READING_PROMPT, languageKey));

            return IntroResponse.builder()
                    .success(true)
                    .message(prompt)
                    .correlationId(correlationId)
                    .build();
        } catch (Exception e) {
            logFailure("Error preparing take meter reading prompt", request.getContactId(), e);
            return IntroResponse.builder()
                    .success(false)
                    .message(messageResolver.get(ConversationMessageCode.TAKE_READING_PROMPT_NOT_PREPARED,
                            localizationService.resolveLanguageKeyForContact(request.getContactId())))
                    .build();
        }
    }

    public IntroResponse issueReportPromptMessage(IntroRequest request) {
        try {
            if (request.getContactId() == null || request.getContactId().isBlank()) {
                throw new IllegalStateException("contactId is required");
            }

            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());

            Integer tenantId = operatorWithSchema.operator().tenantId();
            if (tenantId == null) {
                throw new IllegalStateException("Operator tenant could not be resolved");
            }

            String languageKey = localizationService.normalizeLanguageKey(operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId));

            String prompt = resolveIssueReportPrompt(tenantId, languageKey);

            List<ConversationTemplateService.TemplateOption> templateReasons =
                    templatesService.resolveScreenReasons(tenantId, "ISSUE_REPORT");
            List<String> reasons;
            if (!templateReasons.isEmpty()) {
                String languageCode = templatesService.toTemplateLanguageCode(languageKey);
                reasons = templateReasons.stream().map(r -> r.labelFor(languageCode)).toList();
            } else {
                reasons = tenantConfigRepository.findIssueReportReasons(tenantId, languageKey);
                if (reasons.isEmpty()) {
                    reasons = localized(DEFAULT_ISSUE_REASONS, languageKey);
                }
            }

            StringBuilder message = new StringBuilder(prompt.trim());
            for (int i = 0; i < reasons.size(); i++) {
                message.append("\n")
                        .append(i + 1)
                        .append(". ")
                        .append(reasons.get(i));
            }

            return IntroResponse.builder()
                    .success(true)
                    .message(message.toString())
                    .build();
        } catch (Exception e) {
            logFailure("Error preparing issue report prompt", request.getContactId(), e);
            return IntroResponse.builder()
                    .success(false)
                    .message(messageResolver.get(ConversationMessageCode.ISSUE_PROMPT_NOT_PREPARED,
                            localizationService.resolveLanguageKeyForContact(request.getContactId())))
                    .build();
        }
    }

    /**
     * The nudge flow's "Select reason" menu: the issue-report prompt with exactly two options,
     * always in this order — {@code 1} no reading submission, {@code 2} no water supply. The flow
     * routes on the reply number itself (1 → the no-submission reasons, 2 → the supply-outage
     * reasons), so the order is fixed whatever the tenant's issue-report order. Labels are the
     * tenant's own ISSUE_REPORT labels for those reasons in the operator's language, else built-in.
     * Records nothing: the reason is stored by whichever reason list the operator picks next.
     */
    public IntroResponse issueReasonTypesMessage(IntroRequest request) {
        try {
            if (request.getContactId() == null || request.getContactId().isBlank()) {
                throw new IllegalStateException("contactId is required");
            }

            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());

            Integer tenantId = operatorWithSchema.operator().tenantId();
            if (tenantId == null) {
                throw new IllegalStateException("Operator tenant could not be resolved");
            }

            String languageKey = localizationService.normalizeLanguageKey(operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId));
            List<ConversationTemplateService.TemplateOption> templateReasons =
                    templatesService.resolveScreenReasons(tenantId, "ISSUE_REPORT");

            String noReadingSubmission = issueReasonLabel(templateReasons, Set.of("noReadingSubmission"), languageKey)
                    .orElseGet(() -> messageResolver.get(
                            ConversationMessageCode.ISSUE_REASON_NO_READING_SUBMISSION, languageKey));
            String noWaterSupply = issueReasonLabel(templateReasons, Set.of("noWaterSupply", "noWaterSupplied"), languageKey)
                    .orElseGet(() -> messageResolver.get(
                            ConversationMessageCode.ISSUE_REASON_NO_WATER_SUPPLY, languageKey));

            String message = resolveIssueReportPrompt(tenantId, languageKey)
                    + "\n1. " + noReadingSubmission
                    + "\n2. " + noWaterSupply;

            return IntroResponse.builder()
                    .success(true)
                    .message(message)
                    .build();
        } catch (Exception e) {
            logFailure("Error preparing issue reason types", request.getContactId(), e);
            return IntroResponse.builder()
                    .success(false)
                    .message(messageResolver.get(ConversationMessageCode.ISSUE_REASON_TYPES_NOT_PREPARED,
                            localizationService.resolveLanguageKeyForContact(request.getContactId())))
                    .build();
        }
    }

    /** The ISSUE_REPORT label of the template reason whose key (REASON_n normalized) is one of {@code keys}. */
    private Optional<String> issueReasonLabel(List<ConversationTemplateService.TemplateOption> templateReasons,
                                              Set<String> keys,
                                              String languageKey) {
        String languageCode = templatesService.toTemplateLanguageCode(languageKey);
        return templateReasons.stream()
                .filter(option -> option.key() != null
                        && keys.contains(normalizeIssueReportSelectedKey(option.key()).trim()))
                .map(option -> option.labelFor(languageCode))
                .filter(label -> label != null && !label.isBlank())
                .map(String::trim)
                .findFirst();
    }

    private String resolveIssueReportPrompt(Integer tenantId, String languageKey) {
        Optional<String> promptFromTemplate = templatesService.resolveScreenPrompt(tenantId, "ISSUE_REPORT", languageKey);
        if (promptFromTemplate.isPresent()) {
            return promptFromTemplate.get().trim();
        }
        return tenantConfigRepository.findIssueReportPrompt(tenantId, languageKey)
                .map(String::trim)
                .filter(p -> !p.equalsIgnoreCase(LEGACY_ISSUE_PROMPT_ENGLISH)
                        && !p.equals(LEGACY_ISSUE_PROMPT_HINDI))
                .orElseGet(() -> messageResolver.get(ConversationMessageCode.ISSUE_PROMPT, languageKey));
    }

    private List<String> localized(List<ConversationMessageCode> reasons, String languageKey) {
        return reasons.stream().map(reason -> messageResolver.get(reason, languageKey)).toList();
    }

    /**
     * A configured reason's label in the operator's language. A default reason still under its
     * seeded name takes the built-in translation; a renamed or custom one is the tenant's own copy,
     * shown as written, as is a default in a language that does not translate it.
     */
    private String reasonLabel(JsonNode reason, String name, String languageKey) {
        ConversationMessageCode code = DEFAULT_REASON_CODES.get(
                reason.path("id").asText().trim().toUpperCase(Locale.ROOT));
        if (code == null || messageResolver.isEnglish(languageKey)
                || !name.equalsIgnoreCase(messageResolver.english(code))) {
            return name;
        }
        return messageResolver.translation(code, languageKey).orElse(name);
    }

    public String issueReportTelemetryReasons(IntroRequest request) {
        if (request.getContactId() == null || request.getContactId().isBlank()) {
            throw new IllegalStateException("contactId is required");
        }

        TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());
        Integer tenantId = operatorWithSchema.operator().tenantId();
        if (tenantId == null) {
            throw new IllegalStateException("Operator tenant could not be resolved");
        }
        String languageKey = localizationService.normalizeLanguageKey(
                operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId)
        );

        String configValue = tenantConfigRepository.findConfigValue(tenantId, "SUPPLY_OUTAGE_REASONS")
                .orElseThrow(() -> new IllegalStateException("SUPPLY_OUTAGE_REASONS config is not configured"));

        JsonNode root;
        try {
            root = objectMapper.readTree(configValue);
        } catch (Exception e) {
            throw new IllegalStateException("SUPPLY_OUTAGE_REASONS config is not valid JSON", e);
        }

        JsonNode reasonsNode = root.path("reasons");
        if (!reasonsNode.isArray() || reasonsNode.isEmpty()) {
            throw new IllegalStateException("SUPPLY_OUTAGE_REASONS config has no reasons");
        }

        List<JsonNode> reasons = new java.util.ArrayList<>();
        reasonsNode.forEach(reasons::add);
        reasons.sort((a, b) -> Integer.compare(
                a.path("sequenceOrder").asInt(Integer.MAX_VALUE),
                b.path("sequenceOrder").asInt(Integer.MAX_VALUE)
        ));

        StringBuilder message = new StringBuilder(messageResolver.get(
                ConversationMessageCode.TELEMETRY_ISSUE_PROMPT, languageKey));
        for (int i = 0; i < reasons.size(); i++) {
            String name = reasons.get(i).path("name").asText();
            if (name == null || name.isBlank()) {
                continue;
            }
            message.append("\n")
                    .append(i + 1)
                    .append(". ")
                    .append(reasonLabel(reasons.get(i), name.trim(), languageKey));
        }

        try {
            return objectMapper.writeValueAsString(java.util.Map.of(
                    "success", true,
                    "message", message.toString()
            ));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize issue report reasons message", e);
        }
    }

    public String meterChangeReasons(IntroRequest request) {
        if (request.getContactId() == null || request.getContactId().isBlank()) {
            throw new IllegalStateException("contactId is required");
        }

        TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());
        Integer tenantId = operatorWithSchema.operator().tenantId();
        if (tenantId == null) {
            throw new IllegalStateException("Operator tenant could not be resolved");
        }
        String languageKey = localizationService.normalizeLanguageKey(
                operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId)
        );

        String configValue = tenantConfigRepository.findConfigValue(tenantId, "METER_CHANGE_REASONS")
                .orElseThrow(() -> new IllegalStateException("METER_CHANGE_REASONS config is not configured"));

        JsonNode root;
        try {
            root = objectMapper.readTree(configValue);
        } catch (Exception e) {
            throw new IllegalStateException("METER_CHANGE_REASONS config is not valid JSON", e);
        }

        JsonNode reasonsNode = root.path("reasons");
        if (!reasonsNode.isArray() || reasonsNode.isEmpty()) {
            throw new IllegalStateException("METER_CHANGE_REASONS config has no reasons");
        }

        List<JsonNode> reasons = new java.util.ArrayList<>();
        reasonsNode.forEach(reasons::add);
        reasons.sort((a, b) -> Integer.compare(
                a.path("sequenceOrder").asInt(Integer.MAX_VALUE),
                b.path("sequenceOrder").asInt(Integer.MAX_VALUE)
        ));

        StringBuilder message = new StringBuilder(messageResolver.get(
                ConversationMessageCode.METER_CHANGE_PROMPT, languageKey));
        for (int i = 0; i < reasons.size(); i++) {
            String name = reasons.get(i).path("name").asText();
            if (name == null || name.isBlank()) {
                continue;
            }
            message.append("\n")
                    .append(i + 1)
                    .append(". ")
                    .append(reasonLabel(reasons.get(i), name.trim(), languageKey));
        }

        try {
            return objectMapper.writeValueAsString(java.util.Map.of(
                    "success", true,
                    "message", message.toString()
            ));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize meter change reasons message", e);
        }
    }

    public IntroResponse meterChangeSubmitMessage(MeterChangeRequest request) {
        try {
            if (request.getContactId() == null || request.getContactId().isBlank()) {
                throw new IllegalStateException("contactId is required");
            }
            if (request.getReason() == null || request.getReason().isBlank()) {
                throw new IllegalStateException("meter change reason selection is required");
            }

            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());
            Integer tenantId = operatorWithSchema.operator().tenantId();
            if (tenantId == null) {
                throw new IllegalStateException("Operator tenant could not be resolved");
            }

            String languageKey = localizationService.normalizeLanguageKey(
                    operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId)
            );

            String configValue = tenantConfigRepository.findConfigValue(tenantId, "METER_CHANGE_REASONS")
                    .orElseThrow(() -> new IllegalStateException("METER_CHANGE_REASONS config is not configured"));

            JsonNode root;
            try {
                root = objectMapper.readTree(configValue);
            } catch (Exception e) {
                throw new IllegalStateException("METER_CHANGE_REASONS config is not valid JSON", e);
            }

            JsonNode reasonsNode = root.path("reasons");
            if (!reasonsNode.isArray() || reasonsNode.isEmpty()) {
                throw new IllegalStateException("METER_CHANGE_REASONS config has no reasons");
            }

            List<JsonNode> reasons = new java.util.ArrayList<>();
            reasonsNode.forEach(reasons::add);
            reasons.sort((a, b) -> Integer.compare(
                    a.path("sequenceOrder").asInt(Integer.MAX_VALUE),
                    b.path("sequenceOrder").asInt(Integer.MAX_VALUE)
            ));

            String rawSelection = request.getReason().trim();
            Integer selectedIndex = rawSelection.matches("^\\d+$") ? Integer.parseInt(rawSelection) : null;
            if (selectedIndex == null || selectedIndex < 1 || selectedIndex > reasons.size()) {
                return IntroResponse.builder()
                        .success(false)
                        .message(messageResolver.get(ConversationMessageCode.INVALID_CHOICE, languageKey))
                        .build();
            }

            JsonNode selectedReasonNode = reasons.get(selectedIndex - 1);
            String selectedReason = selectedReasonNode.path("name").asText().trim();
            String selectedKey = selectedReasonNode.path("id").asText().trim();

            Long schemeId = conversationSchemeResolver.require(operatorWithSchema);

            String correlationId = telemetryTenantRepository.upsertPendingMeterChangeRecord(
                    operatorWithSchema.schemaName(),
                    schemeId,
                    operatorWithSchema.operator().id(),
                    ReadingTime.now(),
                    selectedReason,
                    ReportingChannel.WHATSAPP
            );

            telemetryEventPublisher.publishMeterChangeReason(
                    tenantId,
                    schemeId,
                    operatorWithSchema.operator().id(),
                    ReadingTime.today(),
                    selectedReason
            );

            String confirmationMessage = templatesService
                    .resolveScreenConfirmationTemplate(tenantId, "METER_CHANGE", languageKey)
                    .or(() -> tenantConfigRepository.findMeterChangeConfirmationTemplate(tenantId, languageKey))
                    .orElseGet(() -> messageResolver.get(ConversationMessageCode.METER_CHANGE_SELECTED, languageKey));

            return IntroResponse.builder()
                    .success(true)
                    .message(confirmationMessage)
                    .correlationId(correlationId)
                    .selected(selectedKey)
                    .notOthers("OTHERS".equalsIgnoreCase(selectedKey))
                    .build();
        } catch (Exception e) {
            logFailure("Error saving meter change reason", request.getContactId(), e);
            return IntroResponse.builder()
                    .success(false)
                    .message(messageResolver.get(ConversationMessageCode.METER_CHANGE_REASON_NOT_SAVED,
                            localizationService.resolveLanguageKeyForContact(request.getContactId())))
                    .build();
        }
    }

    public IntroResponse issueReportSubmitMessage(IssueReportRequest request) {
        try {
            if (request.getContactId() == null || request.getContactId().isBlank()) {
                throw new IllegalStateException("contactId is required");
            }
            if (request.getIssueReason() == null || request.getIssueReason().isBlank()) {
                throw new IllegalStateException("issueReason is required");
            }

            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());

            Integer tenantId = operatorWithSchema.operator().tenantId();
            if (tenantId == null) {
                throw new IllegalStateException("Operator tenant could not be resolved");
            }
            String languageKey = localizationService.normalizeLanguageKey(
                    operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId)
            );
            String rawIssueReason = request.getIssueReason().trim();

            List<ConversationTemplateService.TemplateOption> templateReasons =
                    templatesService.resolveScreenReasons(tenantId, "ISSUE_REPORT");
            List<String> reasons;
            List<String> selectionKeys;
            if (!templateReasons.isEmpty()) {
                String languageCode = templatesService.toTemplateLanguageCode(languageKey);
                reasons = templateReasons.stream().map(r -> r.labelFor(languageCode)).toList();
                selectionKeys = templateReasons.stream().map(ConversationTemplateService.TemplateOption::key).toList();
            } else {
                reasons = tenantConfigRepository.findIssueReportReasons(tenantId, languageKey);
                if (reasons.isEmpty()) {
                    reasons = localized(DEFAULT_ISSUE_REASONS, languageKey);
                }
                selectionKeys = DEFAULT_ISSUE_REASON_SELECTION_KEYS;
            }
            if (rawIssueReason.matches("^\\d+$") && parseSelectionIndex(rawIssueReason, reasons.size()) == null) {
                return IntroResponse.builder()
                        .success(false)
                        .message(messageResolver.get(ConversationMessageCode.CHOOSE_NUMBER_IN_RANGE, languageKey,
                                reasons.size()))
                        .build();
            }
            String resolvedIssueReason = rawIssueReason;
            String selectedKey = null;
            boolean matchedConfiguredReason = false;
            if (!templateReasons.isEmpty()) {
                Integer index = parseSelectionIndex(rawIssueReason, templateReasons.size());
                ConversationTemplateService.TemplateOption matched = null;
                if (index != null) {
                    matched = templateReasons.get(index);
                } else {
                    for (ConversationTemplateService.TemplateOption option : templateReasons) {
                        if (option.matchesAnyLabel(rawIssueReason)) {
                            matched = option;
                            break;
                        }
                    }
                }
                if (matched != null) {
                    String label = matched.labelFor(templatesService.toTemplateLanguageCode(languageKey));
                    resolvedIssueReason = (label == null || label.isBlank()) ? matched.canonicalLabel() : label;
                    selectedKey = matched.key();
                    matchedConfiguredReason = true;
                }
            }
            if (selectedKey == null) {
                Optional<String> matchedReason = resolveSelection(rawIssueReason, reasons);
                matchedConfiguredReason = matchedReason.isPresent();
                resolvedIssueReason = matchedReason.orElse(rawIssueReason);
                selectedKey = resolveIssueSelectionKey(rawIssueReason, resolvedIssueReason, reasons, selectionKeys);
            }
            requireStorableIssueReason(resolvedIssueReason, matchedConfiguredReason);
            String responseSelectedKey = normalizeIssueReportSelectedKey(selectedKey);
            String anomalySelectedKey = isReasonKey(selectedKey) ? responseSelectedKey : selectedKey;

            Long schemeId = conversationSchemeResolver.require(operatorWithSchema);
            List<Long> analyticsUserIds = resolveAnalyticsUserIds(
                    operatorWithSchema.schemaName(),
                    schemeId,
                    operatorWithSchema.operator().id()
            );

            String correlationId = "issue-report-" + UUID.randomUUID();
            if (shouldStoreIssueAsAnomaly(anomalySelectedKey, rawIssueReason, ISSUE_REPORT_ANOMALY_SELECTION_KEYS)) {
                int anomalyType = ("noWaterSupply".equals(anomalySelectedKey) || "noWaterSupplied".equals(anomalySelectedKey))
                        ? AnomalyConstants.TYPE_NO_WATER_SUPPLY
                        : AnomalyConstants.TYPE_NO_SUBMISSION;
                telemetryTenantRepository.createTenantAnomalyRecord(
                        operatorWithSchema.schemaName(),
                        TenantAnomalyRecord.builder()
                                .userId(operatorWithSchema.operator().id())
                                .schemeId(schemeId)
                                .type(anomalyType)
                                .reason(resolvedIssueReason)
                                .status(AnomalyConstants.STATUS_OPEN)
                                .retries(0)
                                .build()
                );
                telemetryEventPublisher.publishAnomalyRecorded(
                        tenantId,
                        anomalyType,
                        operatorWithSchema.operator().id(),
                        schemeId,
                        null,
                        null,
                        null,
                        0,
                        null,
                        null,
                        0,
                        resolvedIssueReason,
                        AnomalyConstants.STATUS_OPEN,
                        correlationId,
                        // ANOMALY-SUBMISSION-LINK: NO_WATER_SUPPLY / NO_SUBMISSION come from the
                        // issue-report menu and mean nothing was submitted. createIssueReportRecord
                        // runs only in the else-branch below, for issues NOT stored as anomalies, so
                        // this branch writes no flow_reading_table row to link.
                        null,
                        Instant.now()
                );
                telemetryEventPublisher.publishOutageOrNonSubmissionReason(
                        tenantId,
                        schemeId,
                        operatorWithSchema.operator().id(),
                        ReadingTime.today(),
                        anomalyType,
                        resolvedIssueReason
                );
            } else {
                telemetryTenantRepository.createIssueReportRecord(
                        operatorWithSchema.schemaName(),
                        schemeId,
                        operatorWithSchema.operator().id(),
                        ReadingTime.now(),
                        correlationId,
                        resolvedIssueReason,
                        ReportingChannel.WHATSAPP
                );
            }

            String message;
            if ("meterReplace".equalsIgnoreCase(responseSelectedKey)
                    || "meterReplaced".equalsIgnoreCase(responseSelectedKey)
                    || "noWaterSupply".equalsIgnoreCase(responseSelectedKey)
                    || "noReadingSubmission".equalsIgnoreCase(responseSelectedKey)) {
                message = messageResolver.get(ConversationMessageCode.PLEASE_WAIT, languageKey);
            } else {
                message = templatesService
                        .resolveScreenConfirmationTemplate(tenantId, "ISSUE_REPORT", languageKey)
                        .or(() -> tenantConfigRepository.findIssueReportConfirmationTemplate(tenantId, languageKey))
                        .orElseGet(() -> messageResolver.get(ConversationMessageCode.ISSUE_REPORTED, languageKey));
            }

            return IntroResponse.builder()
                    .success(true)
                    .message(message)
                    .correlationId(correlationId)
                    .selected(responseSelectedKey)
                    .build();
        } catch (Exception e) {
            logFailure("Error saving issue report", request.getContactId(), e);
            return IntroResponse.builder()
                    .success(false)
                    .message(localizationService.resolveUserFacingErrorMessage(
                            e,
                            ConversationMessageCode.ISSUE_REPORT_NOT_SAVED,
                            localizationService.resolveLanguageKeyForContact(request.getContactId())
                    ))
                    .build();
        }
    }

    public IntroResponse othersPromptMessage(IntroRequest request) {
        try {
            if (request.getContactId() == null || request.getContactId().isBlank()) {
                throw new IllegalStateException("contactId is required");
            }

            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());
            Integer tenantId = operatorWithSchema.operator().tenantId();
            if (tenantId == null) {
                throw new IllegalStateException("Operator tenant could not be resolved");
            }

            String languageKey = localizationService.normalizeLanguageKey(
                    operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId)
            );
            String message = messageResolver.get(ConversationMessageCode.OTHERS_PROMPT, languageKey);

            return IntroResponse.builder()
                    .success(true)
                    .message(message)
                    .build();
        } catch (Exception e) {
            logFailure("Error preparing others prompt", request.getContactId(), e);
            return IntroResponse.builder()
                    .success(false)
                    .message(messageResolver.get(ConversationMessageCode.OTHERS_PROMPT_NOT_PREPARED,
                            localizationService.resolveLanguageKeyForContact(request.getContactId())))
                    .build();
        }
    }

    public IntroResponse issueReportTelemetryPromptMessage(IntroRequest request) {
        try {
            if (request.getContactId() == null || request.getContactId().isBlank()) {
                throw new IllegalStateException("contactId is required");
            }

            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());
            Integer tenantId = operatorWithSchema.operator().tenantId();
            if (tenantId == null) {
                throw new IllegalStateException("Operator tenant could not be resolved");
            }

            String languageKey = localizationService.normalizeLanguageKey(
                    operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId)
            );

            String prompt = messageResolver.get(ConversationMessageCode.ISSUE_PROMPT, languageKey);
            List<String> reasons = localized(TELEMETRY_ISSUE_REASONS, languageKey);

            StringBuilder message = new StringBuilder(prompt.trim());
            for (int i = 0; i < reasons.size(); i++) {
                message.append("\n")
                        .append(i + 1)
                        .append(". ")
                        .append(reasons.get(i));
            }

            return IntroResponse.builder()
                    .success(true)
                    .message(message.toString())
                    .build();
        } catch (Exception e) {
            logFailure("Error preparing telemetry issue report prompt", request.getContactId(), e);
            return IntroResponse.builder()
                    .success(false)
                    .message(messageResolver.get(ConversationMessageCode.ISSUE_PROMPT_NOT_PREPARED,
                            localizationService.resolveLanguageKeyForContact(request.getContactId())))
                    .build();
        }
    }

    public IntroResponse issueReportTelemetrySubmitMessage(IssueReportRequest request) {
        try {
            if (request.getContactId() == null || request.getContactId().isBlank()) {
                throw new IllegalStateException("contactId is required");
            }
            if (request.getIssueReason() == null || request.getIssueReason().isBlank()) {
                throw new IllegalStateException("issueReason is required");
            }

            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());
            Integer tenantId = operatorWithSchema.operator().tenantId();
            if (tenantId == null) {
                throw new IllegalStateException("Operator tenant could not be resolved");
            }
            String languageKey = localizationService.normalizeLanguageKey(
                    operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId)
            );

            String rawIssueReason = request.getIssueReason().trim();
            Optional<String> configValue = tenantConfigRepository.findConfigValue(tenantId, "SUPPLY_OUTAGE_REASONS");
            String resolvedIssueReason;
            String selectedKey;

            if (configValue.isPresent()) {
                JsonNode root = objectMapper.readTree(configValue.get());
                JsonNode reasonsNode = root.path("reasons");
                if (!reasonsNode.isArray() || reasonsNode.isEmpty()) {
                    throw new IllegalStateException("SUPPLY_OUTAGE_REASONS config has no reasons");
                }
                List<JsonNode> reasons = new java.util.ArrayList<>();
                reasonsNode.forEach(reasons::add);
                reasons.sort((a, b) -> Integer.compare(
                        a.path("sequenceOrder").asInt(Integer.MAX_VALUE),
                        b.path("sequenceOrder").asInt(Integer.MAX_VALUE)
                ));

                Integer selectedIndex = null;
                if (rawIssueReason.matches("^\\d+$")) {
                    selectedIndex = Integer.parseInt(rawIssueReason);
                }

                if (selectedIndex == null || selectedIndex < 1 || selectedIndex > reasons.size()) {
                    return IntroResponse.builder()
                            .success(false)
                            .message(messageResolver.get(ConversationMessageCode.INVALID_CHOICE, languageKey))
                            .build();
                }

                JsonNode selectedReasonNode = reasons.get(selectedIndex - 1);
                resolvedIssueReason = selectedReasonNode.path("name").asText().trim();
                selectedKey = selectedReasonNode.path("id").asText().trim();
                // A configured label, so the character allowlist does not apply — but the length
                // does: this name comes from tenant JSON and reaches analytics' VARCHAR(255).
                requireStorableIssueReason(resolvedIssueReason, true);
            } else {
                List<String> reasons = localized(TELEMETRY_ISSUE_REASONS, languageKey);
                Optional<String> matchedReason = resolveSelection(rawIssueReason, reasons);
                resolvedIssueReason = matchedReason.orElse(rawIssueReason);
                requireStorableIssueReason(resolvedIssueReason, matchedReason.isPresent());
                selectedKey = resolveIssueSelectionKey(
                        rawIssueReason,
                        resolvedIssueReason,
                        reasons,
                        TELEMETRY_ISSUE_REASON_SELECTION_KEYS
                );
            }

            Long schemeId = conversationSchemeResolver.require(operatorWithSchema);
            List<Long> analyticsUserIds = resolveAnalyticsUserIds(
                    operatorWithSchema.schemaName(),
                    schemeId,
                    operatorWithSchema.operator().id()
            );

            String correlationId = telemetryTenantRepository.upsertPendingIssueReportRecord(
                    operatorWithSchema.schemaName(),
                    schemeId,
                    operatorWithSchema.operator().id(),
                    ReadingTime.now(),
                    resolvedIssueReason,
                    ReportingChannel.WHATSAPP
            );
            int anomalyType = AnomalyConstants.TYPE_NO_WATER_SUPPLY;
            for (Long recipientUserId : analyticsUserIds) {
                telemetryEventPublisher.publishEscalationCreated(
                        tenantId,
                        schemeId,
                        recipientUserId,
                        anomalyType,
                        resolvedIssueReason,
                        correlationId,
                        AnomalyConstants.STATUS_OPEN,
                        null
                );
            }
            telemetryEventPublisher.publishOutageOrNonSubmissionReason(
                    tenantId,
                    schemeId,
                    operatorWithSchema.operator().id(),
                    ReadingTime.today(),
                    anomalyType,
                    resolvedIssueReason
            );

            String message = tenantConfigRepository.findIssueReportConfirmationTemplate(tenantId, languageKey)
                    .orElseGet(() -> messageResolver.get(ConversationMessageCode.ISSUE_REPORTED, languageKey));

            return IntroResponse.builder()
                    .success(true)
                    .message(message)
                    .correlationId(correlationId)
                    .selected(selectedKey)
                    .notOthers("OTHERS".equalsIgnoreCase(selectedKey) || "others".equalsIgnoreCase(selectedKey))
                    .build();
        } catch (Exception e) {
            logFailure("Error saving telemetry issue report", request.getContactId(), e);
            return IntroResponse.builder()
                    .success(false)
                    .message(localizationService.resolveUserFacingErrorMessage(
                            e,
                            ConversationMessageCode.ISSUE_REPORT_NOT_SAVED,
                            localizationService.resolveLanguageKeyForContact(request.getContactId())
                    ))
                    .build();
        }
    }

    public IntroResponse othersSubmittedMessage(IssueReportRequest request) {
        try {
            if (request.getContactId() == null || request.getContactId().isBlank()) {
                throw new IllegalStateException("contactId is required");
            }
            if (request.getIssueReason() == null || request.getIssueReason().isBlank()) {
                throw new IllegalStateException("issueReason is required");
            }

            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());
            Integer tenantId = operatorWithSchema.operator().tenantId();
            if (tenantId == null) {
                throw new IllegalStateException("Operator tenant could not be resolved");
            }

            Long schemeId = conversationSchemeResolver.require(operatorWithSchema);
            List<Long> analyticsUserIds = resolveAnalyticsUserIds(
                    operatorWithSchema.schemaName(),
                    schemeId,
                    operatorWithSchema.operator().id()
            );

            String correlationId = "issue-report-" + UUID.randomUUID();
            String issueReason = request.getIssueReason().trim();
            // Always free text on this endpoint — there is no menu behind /others/submitted.
            requireStorableIssueReason(issueReason, false);

            telemetryTenantRepository.createTenantAnomalyRecord(
                    operatorWithSchema.schemaName(),
                    TenantAnomalyRecord.builder()
                            .userId(operatorWithSchema.operator().id())
                            .schemeId(schemeId)
                            .type(AnomalyConstants.TYPE_NO_SUBMISSION)
                            .reason(issueReason)
                            .status(AnomalyConstants.STATUS_OPEN)
                            .retries(0)
                            .build()
            );
            telemetryEventPublisher.publishAnomalyRecorded(
                    tenantId,
                    AnomalyConstants.TYPE_NO_SUBMISSION,
                    operatorWithSchema.operator().id(),
                    schemeId,
                    null,
                    null,
                    null,
                    0,
                    null,
                    null,
                    0,
                    issueReason,
                    AnomalyConstants.STATUS_OPEN,
                    null,
                    // ANOMALY-SUBMISSION-LINK: /others/submitted is a free-text non-submission
                    // report — no reading was sent and no row is written.
                    null,
                    Instant.now()
            );
            telemetryEventPublisher.publishOutageOrNonSubmissionReason(
                    tenantId,
                    schemeId,
                    operatorWithSchema.operator().id(),
                    ReadingTime.today(),
                    AnomalyConstants.TYPE_NO_SUBMISSION,
                    issueReason
            );

            String languageKey = localizationService.normalizeLanguageKey(
                    operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId)
            );
            String message = templatesService
                    .resolveScreenConfirmationTemplate(tenantId, "ISSUE_REPORT", languageKey)
                    .or(() -> tenantConfigRepository.findIssueReportConfirmationTemplate(tenantId, languageKey))
                    .orElseGet(() -> messageResolver.get(ConversationMessageCode.ISSUE_REPORTED, languageKey));

            return IntroResponse.builder()
                    .success(true)
                    .message(message)
                    .correlationId(correlationId)
                    .selected("others")
                    .build();
        } catch (Exception e) {
            logFailure("Error saving others issue report", request.getContactId(), e);
            return IntroResponse.builder()
                    .success(false)
                    .message(localizationService.resolveUserFacingErrorMessage(
                            e,
                            ConversationMessageCode.ISSUE_REPORT_NOT_SAVED,
                            localizationService.resolveLanguageKeyForContact(request.getContactId())
                    ))
                    .build();
        }
    }

    /** The row a manual value was written to, and the correlation id of that row's submission. */
    private record ManualReadingRow(Long id, String correlationId) {
    }

    /**
     * Writes a manual value over the pending meter-change row, else over the operator's latest row
     * today, else as a new row.
     *
     * @param newRowCorrelationId the correlation id a new row is given, and the one kept when the
     *                            reused row today has none
     */
    private ManualReadingRow writeManualReading(TelemetryOperatorWithSchema operatorWithSchema,
                                                Long schemeId,
                                                LocalDate today,
                                                Optional<TelemetryPendingMeterChangeRecord> pendingOpt,
                                                BigDecimal value,
                                                CapturedReading captured,
                                                ReadingChannel channel,
                                                boolean isMeterReplaced,
                                                String meterChangeReason,
                                                String newRowCorrelationId) {
        if (pendingOpt.isPresent()) {
            // Manual reading submissions should only update confirmed_reading (never extracted_reading).
            // A pending meter-change row has confirmed_reading = 0 by query invariant, so it can never
            // carry rollover-resolved provenance — tag MANUAL unconditionally, folded into the same UPDATE.
            Long pendingId = pendingOpt.get().id();
            telemetryTenantRepository.updateConfirmedReading(
                    operatorWithSchema.schemaName(),
                    pendingId,
                    value,
                    operatorWithSchema.operator().id(),
                    RolloverResolutionService.SOURCE_MANUAL,
                    captured.submittedUnitCode(),
                    ReportingChannel.WHATSAPP
            );
            telemetryTenantRepository.updateFlowReadingChannel(
                    operatorWithSchema.schemaName(), pendingId, channel);
            if (isMeterReplaced) {
                telemetryTenantRepository.updateMeterChangeReason(
                        operatorWithSchema.schemaName(),
                        pendingId,
                        "METER_REPLACED",
                        operatorWithSchema.operator().id()
                );
            }
            return new ManualReadingRow(pendingId, pendingOpt.get().correlationId());
        }

        Optional<TelemetryFlowReadingDetails> todaysFlowOpt = telemetryTenantRepository.findLatestFlowReadingForDate(
                operatorWithSchema.schemaName(),
                schemeId,
                operatorWithSchema.operator().id(),
                today
        );
        if (todaysFlowOpt.isPresent()) {
            TelemetryFlowReadingDetails todaysFlow = todaysFlowOpt.get();
            // Manual reading submissions should only update confirmed_reading (never extracted_reading),
            // regardless of whether extracted_reading exists for today's row. Today's row may have been
            // rollover-resolved earlier, so retag MANUAL only when the value actually changes — a
            // same-value re-entry keeps SOURCE_ROLLOVER_RESOLVED. Folded into the same UPDATE.
            telemetryTenantRepository.updateConfirmedReading(
                    operatorWithSchema.schemaName(),
                    todaysFlow.id(),
                    value,
                    operatorWithSchema.operator().id(),
                    RolloverResolutionService.manualConfirmSource(value, todaysFlow.confirmedReading()),
                    captured.submittedUnitCode(),
                    ReportingChannel.WHATSAPP
            );
            telemetryTenantRepository.updateFlowReadingChannel(
                    operatorWithSchema.schemaName(), todaysFlow.id(), channel);
            if (isMeterReplaced) {
                telemetryTenantRepository.updateMeterChangeReason(
                        operatorWithSchema.schemaName(),
                        todaysFlow.id(),
                        "METER_REPLACED",
                        operatorWithSchema.operator().id()
                );
            }
            String correlationId = todaysFlow.correlationId() != null && !todaysFlow.correlationId().isBlank()
                    ? todaysFlow.correlationId()
                    : newRowCorrelationId;
            return new ManualReadingRow(todaysFlow.id(), correlationId);
        }

        // Nothing recorded for today yet, so the manual value opens the row: extracted_reading
        // keeps the 0 sentinel (nothing extracted it) and the row is tagged MANUAL. Without the
        // tag it would keep confirmed_reading_source at its DEFAULT 0 = AS_EXTRACTED and claim
        // the AI picked a number it never saw.
        //
        // Both writes go through the @Transactional persist helper rather than an insert
        // followed by a separate applyConfirmedReadingSource: a marker write that failed on its
        // own would commit exactly the mislabelled row this is here to prevent. NORMAL
        // ingestion with no submitted ids skips the tracking UPDATE, so this is the same two
        // statements the API path already runs, under one transaction. The channel and the
        // unit are written by the insert itself.
        Long newRowId = telemetryTenantRepository.persistFlowReadingWithTracking(
                operatorWithSchema.schemaName(),
                null,
                schemeId,
                operatorWithSchema.operator().id(),
                ReadingTime.now(),
                BigDecimal.ZERO,
                value,
                newRowCorrelationId,
                null,
                "",
                isMeterReplaced ? "METER_REPLACED" : meterChangeReason,
                IngestionSource.NORMAL,
                null,
                null,
                null,
                RolloverResolutionService.SOURCE_MANUAL,
                null,
                channel,
                captured.submittedUnitCode(),
                ReportingChannel.WHATSAPP
        ).id();
        return new ManualReadingRow(newRowId, newRowCorrelationId);
    }

    private CreateReadingResponse rejectedManualReading(String message,
                                                        String languageKey,
                                                        String correlationId,
                                                        BigDecimal manualReadingValue,
                                                        Long schemeId) {
        return CreateReadingResponse.builder()
                .success(false)
                .message(localizationService.localizeMessage(message, languageKey))
                .qualityStatus("REJECTED")
                .correlationId(correlationId)
                .meterReading(manualReadingValue)
                .schemeId(schemeId)
                .build();
    }

    /**
     * READING-BELOW-PREVIOUS: the operator's own submitted value and their scheme's previous reading,
     * in their language. The guard has already recorded the anomaly.
     */
    private CreateReadingResponse readingBelowPrevious(ReadingBelowPreviousGuard.Rejection rejection,
                                                       String languageKey,
                                                       String correlationId,
                                                       Long schemeId) {
        return CreateReadingResponse.builder()
                .success(false)
                .message(messageResolver.get(ConversationMessageCode.READING_BELOW_PREVIOUS_WITH_VALUES, languageKey,
                        toPlain(rejection.submitted()), toPlain(rejection.previous())))
                .qualityStatus("REJECTED")
                .errorCode(TelemetryErrorCode.READING_BELOW_PREVIOUS)
                .correlationId(correlationId)
                .meterReading(rejection.submitted())
                .lastConfirmedReading(rejection.previous())
                .schemeId(schemeId)
                .build();
    }

    /**
     * The row {@link #writeManualReading} writes the value over, picked as it picks it: the pending
     * meter-change row, else the operator's latest row today. Null when the value adds a row.
     */
    private Long rowTheManualValueReplaces(TelemetryOperatorWithSchema operatorWithSchema,
                                           Long schemeId,
                                           Optional<TelemetryPendingMeterChangeRecord> pendingOpt,
                                           LocalDate today) {
        return pendingOpt.map(TelemetryPendingMeterChangeRecord::id)
                .or(() -> telemetryTenantRepository.findLatestFlowReadingForDate(
                                operatorWithSchema.schemaName(), schemeId, operatorWithSchema.operator().id(), today)
                        .map(TelemetryFlowReadingDetails::id))
                .orElse(null);
    }

    /**
     * The register of the operator's row today when {@link #writeManualReading} writes the value over
     * it; empty when the value goes on the pending meter-change row or opens a row. A register the
     * operator's channel doesn't have, on a row another channel left, gives the standard one.
     */
    private Optional<MeterRegister> registerOfTodaysRowOverwritten(TelemetryOperatorWithSchema operatorWithSchema,
                                                                 Long schemeId,
                                                                 Optional<TelemetryPendingMeterChangeRecord> pendingOpt,
                                                                 LocalDate today,
                                                                 ReadingChannel channel) {
        if (pendingOpt.isPresent()) {
            return Optional.empty();
        }
        return telemetryTenantRepository.findLatestFlowReadingForDate(
                        operatorWithSchema.schemaName(), schemeId, operatorWithSchema.operator().id(), today)
                .map(row -> MeterRegister.of(row.submittedUnit()))
                .map(register -> channel.storedUnit(register).isPresent() ? register : MeterRegister.STANDARD);
    }

    public CreateReadingResponse manualReadingMessage(ManualReadingRequest request) {
        // schemeId is captured by lambdas, so the catch block reads this one.
        Long resolvedSchemeId = null;
        try {
            if (request.getContactId() == null || request.getContactId().isBlank()) {
                throw new IllegalStateException("contactId is required");
            }
            if (request.getManualReading() == null || request.getManualReading().isBlank()) {
                throw new IllegalStateException("manualReading is required");
            }
            boolean isMeterReplaced = Boolean.TRUE.equals(request.getIsMeterReplaced());

            String normalizedReading = request.getManualReading().trim().replace(",", "");
            if (!normalizedReading.matches("^\\d+(\\.\\d+)?$")) {
                throw new IllegalStateException("manualReading must be numeric");
            }
            BigDecimal manualReadingValue = new BigDecimal(normalizedReading);
            if (manualReadingValue.compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalStateException("manualReading must be greater than zero");
            }

            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());

            Integer tenantId = operatorWithSchema.operator().tenantId();
            if (tenantId == null) {
                throw new IllegalStateException("Operator tenant could not be resolved");
            }
            String languageKey = localizationService.normalizeLanguageKey(operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId));

            Long schemeId = conversationSchemeResolver.require(operatorWithSchema);
            resolvedSchemeId = schemeId;
            List<Long> analyticsUserIds = resolveAnalyticsUserIds(
                    operatorWithSchema.schemaName(),
                    schemeId,
                    operatorWithSchema.operator().id()
            );

            Optional<TelemetryPendingMeterChangeRecord> pendingOpt = telemetryTenantRepository.findLatestPendingMeterChangeRecord(
                    operatorWithSchema.schemaName(),
                    schemeId,
                    operatorWithSchema.operator().id()
            );
            String correlationId = (request.getCorrelationId() != null && !request.getCorrelationId().isBlank())
                    ? request.getCorrelationId().trim()
                    : "manual-" + UUID.randomUUID();

            // The manual value is a reading like any other, so its row carries the channel it was
            // taken on, resolved as on the photo path: the tenant's only channel, else the operator's
            // stored preference. The channel is settled first because it decides the rules the value
            // is checked against and its baseline.
            ReadingChannel resolvedChannel = readingChannelResolver.resolve(
                    tenantId, operatorWithSchema.schemaName(), request.getContactId());

            // The same rules as any other submitted value. WhatsApp has no unit field, so the value is
            // in the channel's standard unit, except over the operator's row today: there it corrects
            // that row and, like a correction with no unit, stays on its register, so a value typed over
            // a kVAh photo isn't stored in kWh beside OCR's kVAh reading.
            LocalDate today = ReadingTime.today();
            CaptureOutcome outcome = registerOfTodaysRowOverwritten(
                            operatorWithSchema, schemeId, pendingOpt, today, resolvedChannel)
                    .map(register -> submittedValueCapture.captureCorrection(
                            tenantId, resolvedChannel, register, manualReadingValue, null))
                    .orElseGet(() -> submittedValueCapture.capture(new CaptureInput(
                            operatorWithSchema.schemaName(),
                            tenantId,
                            operatorWithSchema.operator().id(),
                            schemeId,
                            resolvedChannel,
                            null,
                            manualReadingValue,
                            null,
                            false,
                            OcrRetryMode.NONE)));
            CapturedReading captured;
            switch (outcome) {
                case CaptureOutcome.Captured(CapturedReading reading) -> captured = reading;
                case CaptureOutcome.Rejected rejected -> {
                    return rejectedManualReading(rejected.message(), languageKey, correlationId, manualReadingValue,
                            schemeId);
                }
                case CaptureOutcome.Retry retry ->
                        throw new IllegalStateException("A submitted value is never retried");
            }

            // Validation baseline, from readings on the same channel and register only:
            // - If the meter is not replaced, compare against the most recent confirmed reading by default.
            // - If isManualReading=false, compare against the most recent confirmed reading strictly before today.
            // - If the meter is replaced, load latest snapshot for anomaly/audit context only.
            // - A PDU reading is one run's duration rather than a running total, so it has none.
            // The row this value is written over is never its own baseline: after a photo it holds the
            // OCR value the operator is correcting, so a misread low value would refuse the right one.
            boolean compareWithLatest = request.getIsManualReading() == null || Boolean.TRUE.equals(request.getIsManualReading());
            Optional<TelemetryConfirmedReadingSnapshot> previousSnapshotOpt;
            if (resolvedChannel == ReadingChannel.PDU) {
                previousSnapshotOpt = Optional.empty();
            } else if (isMeterReplaced || compareWithLatest) {
                previousSnapshotOpt = telemetryTenantRepository.findLatestConfirmedReadingSnapshot(
                        operatorWithSchema.schemaName(), schemeId, resolvedChannel, captured.register(),
                        rowTheManualValueReplaces(operatorWithSchema, schemeId, pendingOpt, today));
            } else {
                previousSnapshotOpt = telemetryTenantRepository.findLatestConfirmedReadingSnapshotBeforeDate(
                        operatorWithSchema.schemaName(), schemeId, resolvedChannel, captured.register(), today,
                        null);
            }

            BigDecimal effectiveConfirmedReading = captured.value();
            // READING-BELOW-PREVIOUS: the guard reads its own baseline, the last reading before the day
            // the value is stored on, whichever one isManualReading picked above. That day is the pending
            // row's when the value goes there: the row keeps its reading_date, which may be before today.
            LocalDate storedReadingDate = pendingOpt.map(TelemetryPendingMeterChangeRecord::readingDate)
                    .orElse(today);
            Optional<ReadingBelowPreviousGuard.Rejection> belowPrevious = readingBelowPreviousGuard.check(
                    ReadingBelowPreviousGuard.ProposedReading.builder()
                            .schemaName(operatorWithSchema.schemaName())
                            .tenantId(tenantId)
                            .operatorId(operatorWithSchema.operator().id())
                            .schemeId(schemeId)
                            .channel(resolvedChannel)
                            .register(captured.register())
                            .readingDate(storedReadingDate)
                            .value(effectiveConfirmedReading)
                            .meterReplaced(isMeterReplaced)
                            .path(ReadingBelowPreviousGuard.Path.WHATSAPP_TYPED)
                            .aiReading(pendingOpt.map(TelemetryPendingMeterChangeRecord::extractedReading)
                                    .orElse(null))
                            .build());
            if (belowPrevious.isPresent()) {
                return readingBelowPrevious(belowPrevious.get(), languageKey, correlationId, schemeId);
            }

            // Tenant-configured water supply threshold validation (relative to WATER_NORM).
            // Validate against the effective confirmed value after baseline clamping. The maximum
            // measures a water volume against a meter total, which only a BFM reading is.
            if (!isMeterReplaced && resolvedChannel == ReadingChannel.BFM) {
                Optional<WaterSupplyThreshold> thresholdOpt = loadWaterSupplyThreshold(tenantId);
                Optional<BigDecimal> waterNormOpt = loadWaterNorm(tenantId);
                if (thresholdOpt.isPresent() && waterNormOpt.isPresent()) {
                    WaterSupplyThreshold threshold = thresholdOpt.get();
                    BigDecimal waterNorm = waterNormOpt.get();

                    BigDecimal minAllowed = waterNorm
                            .multiply(BigDecimal.valueOf(100.0d - threshold.undersupplyThresholdPercent()))
                            .divide(BigDecimal.valueOf(100.0d), 6, RoundingMode.HALF_UP);
                    BigDecimal maxAllowed = waterNorm
                            .multiply(BigDecimal.valueOf(100.0d + threshold.oversupplyThresholdPercent()))
                            .divide(BigDecimal.valueOf(100.0d), 6, RoundingMode.HALF_UP);

                    BigDecimal previousConfirmed = previousSnapshotOpt.map(TelemetryConfirmedReadingSnapshot::confirmedReading).orElse(null);
                    LocalDateTime previousConfirmedAt = previousSnapshotOpt.map(TelemetryConfirmedReadingSnapshot::createdAt).orElse(null);
                    BigDecimal baselineReading = previousConfirmed != null ? previousConfirmed : BigDecimal.ZERO;
                    BigDecimal minAllowedReading = baselineReading.add(minAllowed);
                    BigDecimal maxAllowedReading = baselineReading.add(maxAllowed);

//                    if (effectiveConfirmedReading.compareTo(minAllowedReading) < 0) {
//                        telemetryTenantRepository.createTenantAnomalyRecord(
//                                operatorWithSchema.schemaName(),
//                                operatorWithSchema.operator().id(),
//                                schemeId,
//                                AnomalyConstants.TYPE_LOW_WATER_SUPPLY,
//                                "Manual reading is below allowed minimum reading (" + toPlain(minAllowedReading) + ").",
//                                AnomalyConstants.STATUS_OPEN
//                        );
//                        telemetryEventPublisher.publishAnomalyRecorded(
//                                tenantId,
//                                AnomalyConstants.TYPE_LOW_WATER_SUPPLY,
//                                operatorWithSchema.operator().id(),
//                                schemeId,
//                                pendingOpt.map(TelemetryPendingMeterChangeRecord::extractedReading).orElse(null),
//                                null,
//                                effectiveConfirmedReading,
//                                0,
//                                previousConfirmed,
//                                previousConfirmedAt,
//                                0,
//                                "Manual reading is below allowed minimum reading (" + toPlain(minAllowedReading) + ").",
//                                AnomalyConstants.STATUS_OPEN,
//                                null
//                        );
//                        telemetryEventPublisher.publishOutageOrNonSubmissionReason(
//                                tenantId,
//                                schemeId,
//                                operatorWithSchema.operator().id(),
//                                today,
//                                AnomalyConstants.TYPE_LOW_WATER_SUPPLY,
//                                "Manual reading is below allowed minimum reading (" + toPlain(minAllowedReading) + ")."
//                        );
//                        return CreateReadingResponse.builder()
//                                .success(false)
//                                .message(localizationService.localizeMessage(
//                                        "Reading rejected because it is below the allowed minimum. Submitted: " + toPlain(effectiveConfirmedReading)
//                                                + ". Minimum allowed reading: " + toPlain(minAllowedReading) + ".",
//                                        languageKey
//                                ))
//                                .qualityStatus("REJECTED")
//                                .correlationId(correlationId)
//                                .meterReading(effectiveConfirmedReading)
//                                .lastConfirmedReading(previousConfirmed)
//                                .build();
//                    }
                    if (effectiveConfirmedReading.compareTo(maxAllowedReading) > 0) {
                        telemetryTenantRepository.createTenantAnomalyRecord(
                                operatorWithSchema.schemaName(),
                                TenantAnomalyRecord.builder()
                                        .userId(operatorWithSchema.operator().id())
                                        .schemeId(schemeId)
                                        .type(AnomalyConstants.TYPE_OVER_WATER_SUPPLY)
                                        .reason("Manual reading is above allowed maximum reading ("
                                                + toPlain(maxAllowedReading) + ").")
                                        .status(AnomalyConstants.STATUS_OPEN)
                                        .aiReading(pendingOpt.map(TelemetryPendingMeterChangeRecord::extractedReading)
                                                .orElse(null))
                                        .overriddenReading(effectiveConfirmedReading)
                                        .retries(0)
                                        .previousReading(previousConfirmed)
                                        .previousReadingDate(previousConfirmedAt)
                                        // ANOMALY-SUBMISSION-LINK: the rejected manual value is never
                                        // stored, but the pending row it was entered against is the
                                        // submission this anomaly is about — the same rule the refused
                                        // correction on the BFM path follows. Null when the operator
                                        // typed a value with no pending row open.
                                        .flowReadingId(pendingOpt
                                                .map(TelemetryPendingMeterChangeRecord::id).orElse(null))
                                        .build()
                        );
                        telemetryEventPublisher.publishAnomalyRecorded(
                                tenantId,
                                AnomalyConstants.TYPE_OVER_WATER_SUPPLY,
                                operatorWithSchema.operator().id(),
                                schemeId,
                                pendingOpt.map(TelemetryPendingMeterChangeRecord::extractedReading).orElse(null),
                                null,
                                effectiveConfirmedReading,
                                0,
                                previousConfirmed,
                                previousConfirmedAt,
                                0,
                                "Manual reading is above allowed maximum reading (" + toPlain(maxAllowedReading) + ").",
                                AnomalyConstants.STATUS_OPEN,
                                null,
                                pendingOpt.map(TelemetryPendingMeterChangeRecord::correlationId).orElse(null),
                                Instant.now()
                        );
                        // THRESHOLD-DISCLOSURE: the reply says the value was too high but not what the
                        // limit is. Echoing "Maximum allowed reading: N" let any caller read the tenant's
                        // configured WATER_NORM and oversupply threshold straight off the API — two
                        // submissions are enough to solve for both. The numbers stay in the anomaly
                        // record, the Kafka event and the server log, which are all staff-side.
                        log.warn("manual_reading_rejected tenantId={} schemeId={} operatorId={} submitted={} maxAllowed={}",
                                tenantId, schemeId, operatorWithSchema.operator().id(),
                                toPlain(effectiveConfirmedReading), toPlain(maxAllowedReading));
                        return CreateReadingResponse.builder()
                                .success(false)
                                .message(messageResolver.get(ConversationMessageCode.READING_ABOVE_SCHEME_MAXIMUM,
                                        languageKey, toPlain(effectiveConfirmedReading)))
                                .qualityStatus("REJECTED")
                                .correlationId(correlationId)
                                .meterReading(effectiveConfirmedReading)
                                .lastConfirmedReading(previousConfirmed)
                                .schemeId(schemeId)
                                .build();
                    }
                }
            }

            // ANOMALY-SUBMISSION-LINK: the flow_reading_table row the manual value lands on, which the
            // MANUAL_OVERRIDE anomaly recorded below points at. Every branch of the write ends with a real
            // row — one reused, one updated, one created — so it is never null.
            String newRowCorrelationId = correlationId;
            Supplier<ManualReadingRow> write = () -> writeManualReading(operatorWithSchema, schemeId, today, pendingOpt,
                    effectiveConfirmedReading, captured, resolvedChannel, isMeterReplaced,
                    request.getMeterChangeReason(), newRowCorrelationId);
            ManualReadingRow manualReadingRow;
            if (resolvedChannel == ReadingChannel.PDU) {
                Optional<ManualReadingRow> written = pduDayLimit.writeWithinLimit(
                        operatorWithSchema.schemaName(), schemeId, today, effectiveConfirmedReading,
                        () -> rowTheManualValueReplaces(operatorWithSchema, schemeId, pendingOpt, today), write);
                if (written.isEmpty()) {
                    return rejectedManualReading(
                            PduDayLimit.EXCEEDED.message(), languageKey, correlationId, manualReadingValue, schemeId);
                }
                manualReadingRow = written.get();
            } else {
                manualReadingRow = write.get();
            }
            Long manualReadingId = manualReadingRow.id();
            correlationId = manualReadingRow.correlationId();

            // Analytics has to receive the manual value: without this the row exists in telemetry
            // only, with no fact row and no water quantity for the day. Published straight after the
            // write, so a failure in the checks below cannot leave a stored reading unpublished.
            readingRepublisher.republish(operatorWithSchema.schemaName(), tenantId, manualReadingId);

            // LOCATION-AFFINITY: the manual path never reaches BfmReadingService.createReading, so it
            // needs its own call or an operator who types the reading in — typically after an
            // unreadable photo — escapes the boundary check entirely. No coordinates are passed: the
            // operator shared them in a separate /location message and they are already on
            // manualReadingId, which the service reads back.
            locationAffinityService.recordMismatchIfAny(
                    operatorWithSchema.schemaName(),
                    tenantId,
                    operatorWithSchema.operator().id(),
                    schemeId,
                    new ReadingSubmission(manualReadingId, correlationId, today),
                    null,
                    null,
                    LocationAffinityService.Path.MANUAL_READING
            );

            int unreadableRetryCountToday = telemetryTenantRepository.countAnomaliesByTypeForToday(
                    operatorWithSchema.schemaName(),
                    operatorWithSchema.operator().id(),
                    schemeId,
                    AnomalyConstants.TYPE_UNREADABLE_IMAGE
            );

            telemetryTenantRepository.createTenantAnomalyRecord(
                    operatorWithSchema.schemaName(),
                    TenantAnomalyRecord.builder()
                            .userId(operatorWithSchema.operator().id())
                            .schemeId(schemeId)
                            .type(AnomalyConstants.TYPE_MANUAL_OVERRIDE)
                            .reason("Manual reading submitted as override.")
                            .status(AnomalyConstants.STATUS_OPEN)
                            .aiReading(pendingOpt.map(TelemetryPendingMeterChangeRecord::extractedReading)
                                    .orElse(null))
                            .overriddenReading(manualReadingValue)
                            .retries(unreadableRetryCountToday)
                            .previousReading(previousSnapshotOpt
                                    .map(TelemetryConfirmedReadingSnapshot::confirmedReading).orElse(null))
                            .previousReadingDate(previousSnapshotOpt
                                    .map(TelemetryConfirmedReadingSnapshot::createdAt).orElse(null))
                            // ANOMALY-SUBMISSION-LINK: the row the manual value was just written to,
                            // captured across the three branches above. This is the one anomaly type
                            // that always has a submission, and the link was previously dropped even
                            // though the id was in scope a few lines up.
                            .flowReadingId(manualReadingId)
                            .build()
            );
            telemetryEventPublisher.publishAnomalyRecorded(
                    tenantId,
                    AnomalyConstants.TYPE_MANUAL_OVERRIDE,
                    operatorWithSchema.operator().id(),
                    schemeId,
                    pendingOpt.map(TelemetryPendingMeterChangeRecord::extractedReading).orElse(null),
                    null,
                    manualReadingValue,
                    unreadableRetryCountToday,
                    previousSnapshotOpt.map(TelemetryConfirmedReadingSnapshot::confirmedReading).orElse(null),
                    previousSnapshotOpt.map(TelemetryConfirmedReadingSnapshot::createdAt).orElse(null),
                    0,
                    "Manual reading submitted as override.",
                    AnomalyConstants.STATUS_OPEN,
                    null,
                    // ANOMALY-SUBMISSION-LINK: correlationId here is already the submission's own —
                    // reused from the pending row or today's row a few lines up, or minted for the
                    // row just created — so the warehouse gets the same value the fact row carries.
                    correlationId,
                    Instant.now()
            );

            int consecutiveOverrideDays = calculateConsecutiveDays(
                    telemetryTenantRepository.findAnomalyDatesByType(
                            operatorWithSchema.schemaName(),
                            operatorWithSchema.operator().id(),
                            schemeId,
                            AnomalyConstants.TYPE_MANUAL_OVERRIDE,
                            10
                    ),
                    ReadingTime.today()
            );

            if (consecutiveOverrideDays >= 5) {
                telemetryTenantRepository.createTenantAnomalyRecord(
                        operatorWithSchema.schemaName(),
                        TenantAnomalyRecord.builder()
                                .userId(operatorWithSchema.operator().id())
                                .schemeId(schemeId)
                                .type(AnomalyConstants.TYPE_CONSECUTIVE_OVERRIDE_5_DAYS)
                                .reason("Manual overrides recorded for five or more consecutive days.")
                                .status(AnomalyConstants.STATUS_OPEN)
                                .retries(0)
                                // The only anomaly that counts an override run, and so the only one
                                // with a real value for the column named after it.
                                .consecutiveDaysOverridden(consecutiveOverrideDays)
                                .build()
                );
                for (Long recipientUserId : analyticsUserIds) {
                    telemetryEventPublisher.publishEscalationCreated(
                            tenantId,
                            schemeId,
                            recipientUserId,
                            AnomalyConstants.TYPE_CONSECUTIVE_OVERRIDE_5_DAYS,
                            "Manual overrides recorded for five or more consecutive days.",
                            correlationId,
                            AnomalyConstants.STATUS_OPEN,
                            null
                    );
                }
            }

            CreateReadingResponse response = CreateReadingResponse.builder()
                    .success(true)
                    .correlationId(correlationId)
                    .meterReading(manualReadingValue)
                    .qualityStatus("CONFIRMED")
                    .schemeId(schemeId)
                    .build();

            String reading = manualReadingValue.stripTrailingZeros().toPlainString();
            response.setMessage(tenantConfigRepository.findManualReadingConfirmationTemplate(tenantId, languageKey)
                    .map(template -> template.replace("{reading}", reading))
                    .orElseGet(() -> messageResolver.get(ConversationMessageCode.MANUAL_READING_SAVED, languageKey,
                            reading)));

            if (response.getCorrelationId() == null || response.getCorrelationId().isBlank()) {
                response.setCorrelationId(UUID.randomUUID().toString());
            }
            return response;
        } catch (Exception e) {
            logFailure("Error processing manual reading", request.getContactId(), e);
            String languageKey = localizationService.resolveLanguageKeyForContact(request.getContactId());
            String descriptiveMessage = localizationService.resolveUserFacingErrorMessage(
                    e, ConversationMessageCode.MANUAL_READING_NOT_SAVED, languageKey);
            return CreateReadingResponse.builder()
                    .success(false)
                    .message(descriptiveMessage)
                    .qualityStatus("REJECTED")
                    .correlationId(request.getContactId())
                    .schemeId(resolvedSchemeId)
                    .build();
        }
    }

    public CreateReadingResponse locationReadingMessage(LocationReadingRequest request) {
        try {
            String contactId = request != null ? request.resolveContactId() : null;
            if (contactId == null || contactId.isBlank()) {
                throw new IllegalStateException("contactId is required");
            }
            if (request.getLatitude() == null) {
                throw new IllegalStateException("latitude is required");
            }
            if (request.getLongitude() == null) {
                throw new IllegalStateException("longitude is required");
            }

            BigDecimal latitude = request.getLatitude();
            BigDecimal longitude = request.getLongitude();
            if (latitude.compareTo(BigDecimal.valueOf(-90)) < 0 || latitude.compareTo(BigDecimal.valueOf(90)) > 0) {
                throw new IllegalStateException("latitude must be between -90 and 90");
            }
            if (longitude.compareTo(BigDecimal.valueOf(-180)) < 0 || longitude.compareTo(BigDecimal.valueOf(180)) > 0) {
                throw new IllegalStateException("longitude must be between -180 and 180");
            }

            // The chatbot supplies organization_id; use it as a tenant hint when resolving operator
            // across tenants.
            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(
                    contactId,
                    request.getOrganizationId()
            );
            Long operatorId = operatorWithSchema.operator().id();
            String languageKey = localizationService.normalizeLanguageKey(
                    operatorContextService.resolveOperatorLanguage(operatorWithSchema, operatorWithSchema.operator().tenantId())
            );

            // The scheme selected earlier in this conversation, as the image and manual-reading paths
            // resolve it. The first mapped scheme is only a fallback: checking it for an operator
            // with several schemes measured the boundary of a scheme they were not submitting for.
            Long schemeId = conversationSchemeResolver.require(operatorWithSchema);

            String correlationId = null;
            Long readingId = null;
            Optional<TelemetryFlowReadingDetails> today = telemetryTenantRepository.findLatestFlowReadingForDate(
                    operatorWithSchema.schemaName(),
                    schemeId,
                    operatorId,
                    ReadingTime.today()
            );
            if (today.isPresent()) {
                readingId = today.get().id();
                correlationId = today.get().correlationId();
            }

            if (readingId == null) {
                correlationId = "location-" + UUID.randomUUID();
                readingId = telemetryTenantRepository.createFlowReading(
                        operatorWithSchema.schemaName(),
                        schemeId,
                        operatorId,
                        ReadingTime.now(),
                        BigDecimal.ZERO,
                        BigDecimal.ZERO,
                        correlationId,
                        null,
                        "",
                        null,
                        null,
                        null,
                        ReportingChannel.WHATSAPP
                ).id();
            }

            telemetryTenantRepository.updateReadingLocation(
                    operatorWithSchema.schemaName(),
                    readingId,
                    latitude,
                    longitude,
                    operatorId
            );

            // LOCATION-AFFINITY: evaluate only. No reading exists yet — the operator has not been
            // asked for a photo — so recording an anomaly here would leave one behind for someone
            // who sees the warning and cancels. The mismatch is recorded later, if and when a
            // reading actually lands on this row.
            LocationVerdict verdict = locationAffinityService.assess(
                    operatorWithSchema.schemaName(),
                    operatorWithSchema.operator().tenantId(),
                    schemeId,
                    latitude,
                    longitude,
                    LocationAffinityService.Path.LOCATION_WEBHOOK
            );
            boolean outsideBoundary = verdict instanceof LocationVerdict.Outside;

            return CreateReadingResponse.builder()
                    .success(true)
                    .locationMismatch(outsideBoundary)
                    .message(outsideBoundary
                            ? resolveBoundaryWarning(operatorWithSchema.operator().tenantId(), languageKey)
                            : messageResolver.get(ConversationMessageCode.LOCATION_SAVED, languageKey))
                    // Unchanged on a mismatch: the coordinates WERE saved, and the flow in the
                    // chatbot may already route on this value. The new branch reads
                    // locationMismatch instead.
                    .qualityStatus("CONFIRMED")
                    .build();
        } catch (Exception e) {
            String safeContactId = request != null ? request.resolveContactId() : null;
            logFailure("Error processing location", safeContactId, e);
            String languageKey = localizationService.resolveLanguageKeyForContact(safeContactId);
            String descriptiveMessage = localizationService.resolveUserFacingErrorMessage(
                    e, ConversationMessageCode.LOCATION_NOT_SAVED, languageKey);
            return CreateReadingResponse.builder()
                    .success(false)
                    .message(descriptiveMessage)
                    .qualityStatus("REJECTED")
                    .correlationId(safeContactId)
                    .build();
        }
    }

    /**
     * LOCATION-AFFINITY: the wording an operator sees when their location is outside the scheme
     * boundary, in their own language.
     *
     * <p>Resolved the same way as every other operator-facing screen — the tenant's
     * {@code WHATSAPP_MESSAGE_TEMPLATES} JSON first, then the legacy per-key config rows, then the
     * English floor — so a tenant that configures nothing still gets a usable sentence.
     *
     * <p>The {@code Yes | No} choices are deliberately absent. They are chatbot quick-reply buttons
     * rendered by the flow; folding them into this string would force every tenant to translate
     * button labels inside a sentence, and would break the moment the flow's button wording changed.
     */
    private String resolveBoundaryWarning(Integer tenantId, String languageKey) {
        // Each source is filtered on its own: a blank template string or an empty config row is not a
        // configured wording, and filtering only the end of the chain would let one short-circuit the
        // fallbacks behind it and drop the operator straight to the English floor.
        return templatesService.resolveScreenMessage(tenantId, LOCATION_BOUNDARY_SCREEN, languageKey)
                .filter(text -> !text.isBlank())
                .or(() -> tenantConfigRepository.findConfigValue(
                                tenantId, LOCATION_BOUNDARY_CONFIG_KEY + "_" + languageKey)
                        .filter(text -> !text.isBlank()))
                .or(() -> tenantConfigRepository.findConfigValue(tenantId, LOCATION_BOUNDARY_CONFIG_KEY)
                        .filter(text -> !text.isBlank()))
                .orElseGet(() -> messageResolver.get(ConversationMessageCode.LOCATION_BOUNDARY_WARNING, languageKey));
    }

    public CreateReadingResponse updatePreviousReadingMessage(UpdatedPreviousReadingRequest request) {
        // schemeId is captured by lambdas, so the catch block reads this one.
        Long resolvedSchemeId = null;
        try {
            if (request.getContactId() == null || request.getContactId().isBlank()) {
                throw new IllegalStateException("contactId is required");
            }
            if (request.getReading() == null || request.getReading().isBlank()) {
                throw new IllegalStateException("reading is required");
            }

            String normalizedReading = request.getReading().trim().replace(",", "");
            if (!normalizedReading.matches("^\\d+(\\.\\d+)?$")) {
                throw new IllegalStateException("reading must be numeric");
            }
            BigDecimal readingValue = new BigDecimal(normalizedReading);
            if (readingValue.compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalStateException("reading must be greater than zero");
            }

            TelemetryOperatorWithSchema operatorWithSchema = operatorContextService.resolveOperatorWithSchema(request.getContactId());
            Long operatorId = operatorWithSchema.operator().id();
            Integer tenantId = operatorWithSchema.operator().tenantId();
            if (tenantId == null) {
                throw new IllegalStateException("Operator tenant could not be resolved");
            }
            String languageKey = localizationService.normalizeLanguageKey(
                    operatorContextService.resolveOperatorLanguage(operatorWithSchema, tenantId)
            );

            Long schemeId = conversationSchemeResolver.require(operatorWithSchema);
            resolvedSchemeId = schemeId;

            LocalDate today = ReadingTime.today();

            Optional<TelemetryLatestFlowReadingRecord> targetDayRecordOpt = telemetryTenantRepository
                    .findLatestCompletedFlowReadingBeforeDate(operatorWithSchema.schemaName(), schemeId, operatorId, today);
            if (targetDayRecordOpt.isEmpty()) {
                return CreateReadingResponse.builder()
                        .success(false)
                        .message(messageResolver.get(ConversationMessageCode.NO_PREVIOUS_READING, languageKey))
                        .qualityStatus("REJECTED")
                        .correlationId(request.getContactId())
                        .schemeId(schemeId)
                        .build();
            }
            TelemetryLatestFlowReadingRecord targetDayRecord = targetDayRecordOpt.get();

            // The corrected value follows the rules of the target row's channel, as a submission on it
            // would. WhatsApp has no unit field, so the value stays on the row's register: kVAh on a kVAh
            // row, the channel's standard unit otherwise.
            ReadingChannel channel = ReadingChannel.fromCode(targetDayRecord.channel());
            CapturedReading captured;
            switch (submittedValueCapture.captureCorrection(tenantId, channel,
                    MeterRegister.of(targetDayRecord.submittedUnit()), readingValue, null)) {
                case CaptureOutcome.Captured(CapturedReading correction) -> captured = correction;
                case CaptureOutcome.Rejected rejected -> {
                    return rejectedManualReading(rejected.message(), languageKey, request.getContactId(), readingValue,
                            schemeId);
                }
                case CaptureOutcome.Retry retry ->
                        throw new IllegalStateException("A submitted value is never retried");
            }
            BigDecimal correctedReading = captured.value();

            // READING-BELOW-PREVIOUS: the corrected row is never its own baseline; it holds the value
            // being replaced.
            Optional<ReadingBelowPreviousGuard.Rejection> belowPrevious = readingBelowPreviousGuard.check(
                    ReadingBelowPreviousGuard.ProposedReading.builder()
                            .schemaName(operatorWithSchema.schemaName())
                            .tenantId(tenantId)
                            .operatorId(operatorId)
                            .schemeId(schemeId)
                            .channel(channel)
                            .register(captured.register())
                            .readingDate(targetDayRecord.readingDate())
                            .value(correctedReading)
                            .excludeReadingId(targetDayRecord.id())
                            .path(ReadingBelowPreviousGuard.Path.WHATSAPP_UPDATE_PREVIOUS)
                            .build());
            if (belowPrevious.isPresent()) {
                return readingBelowPrevious(belowPrevious.get(), languageKey, request.getContactId(), schemeId);
            }

            // A hand-typed correction moves confirmed_reading only. This used to call
            // updateReadingValues, which also overwrote extracted_reading and so destroyed the only
            // record of what the OCR provider read off that day's photo. Retag MANUAL only when the value
            // actually moves, so restating the stored number keeps an existing ROLLOVER_RESOLVED or
            // EXTERNALLY_ASSERTED marker.
            Supplier<Long> write = () -> {
                telemetryTenantRepository.updateConfirmedReading(
                        operatorWithSchema.schemaName(),
                        targetDayRecord.id(),
                        correctedReading,
                        operatorId,
                        RolloverResolutionService.manualConfirmSource(
                                correctedReading, targetDayRecord.confirmedReading()),
                        captured.submittedUnitCode(),
                        ReportingChannel.WHATSAPP
                );
                return targetDayRecord.id();
            };
            if (channel == ReadingChannel.PDU) {
                // The row's old minutes don't count towards its day.
                if (pduDayLimit.writeWithinLimit(operatorWithSchema.schemaName(), schemeId,
                        targetDayRecord.readingDate(), correctedReading, targetDayRecord::id, write).isEmpty()) {
                    return rejectedManualReading(
                            PduDayLimit.EXCEEDED.message(), languageKey, request.getContactId(), readingValue, schemeId);
                }
            } else {
                write.get();
            }

            // Analytics recalculates the corrected day and the day after it from the stored readings, so
            // the corrected row is published again rather than a water quantity worked out here. This
            // path doesn't release a quarantined row, so one stays unpublished.
            readingRepublisher.republish(operatorWithSchema.schemaName(), tenantId, targetDayRecord.id());

            String correlationId = targetDayRecord.correlationId();
            if (correlationId == null || correlationId.isBlank()) {
                correlationId = "previous-day-" + UUID.randomUUID();
            }

            return CreateReadingResponse.builder()
                    .success(true)
                    .message(messageResolver.get(ConversationMessageCode.PREVIOUS_READING_UPDATED, languageKey))
                    .qualityStatus("CONFIRMED")
                    .correlationId(correlationId)
                    .meterReading(correctedReading)
                    .schemeId(schemeId)
                    .build();
        } catch (Exception e) {
            logFailure("Error updating previous day reading", request.getContactId(), e);
            String languageKey = localizationService.resolveLanguageKeyForContact(request.getContactId());
            String descriptiveMessage = localizationService.resolveUserFacingErrorMessage(
                    e,
                    ConversationMessageCode.PREVIOUS_READING_NOT_UPDATED,
                    languageKey
            );
            return CreateReadingResponse.builder()
                    .success(false)
                    .message(descriptiveMessage)
                    .qualityStatus("REJECTED")
                    .correlationId(request.getContactId())
                    .schemeId(resolvedSchemeId)
                    .build();
        }
    }

    private Optional<BigDecimal> loadWaterNorm(Integer tenantId) {
        if (tenantId == null) {
            return Optional.empty();
        }
        return safeFindConfigValue(tenantId, "WATER_NORM")
                .flatMap(raw -> {
                    try {
                        JsonNode root = objectMapper.readTree(raw);
                        String value = root != null ? root.path("value").asText(null) : null;
                        if (value == null || value.isBlank()) {
                            return Optional.empty();
                        }
                        // WATER_NORM is stored as string; tolerate commas/spaces.
                        String normalized = value.trim().replace(",", "");
                        if (!normalized.matches("^\\d+(\\.\\d+)?$")) {
                            return Optional.empty();
                        }
                        BigDecimal norm = new BigDecimal(normalized);
                        return norm.compareTo(BigDecimal.ZERO) > 0 ? Optional.of(norm) : Optional.empty();
                    } catch (Exception e) {
                        log.warn("Invalid WATER_NORM config for tenantId {}: {}", tenantId, e.getMessage());
                        return Optional.empty();
                    }
                });
    }

    private Optional<String> safeFindConfigValue(Integer tenantId, String key) {
        Optional<String> opt = tenantConfigRepository.findConfigValue(tenantId, key);
        // Some mocks may return null; treat as empty.
        return opt == null ? Optional.empty() : opt;
    }

    private Optional<WaterSupplyThreshold> loadWaterSupplyThreshold(Integer tenantId) {
        if (tenantId == null) {
            return Optional.empty();
        }
        // Prefer tenant-specific override keys, then tenant-level default, then system default (tenant_id = 0).
        Optional<String> rawOpt = safeFindConfigValue(tenantId, "TENANT_WATER_QUANTITY_SUPPLY_THRESHOLD")
                .or(() -> safeFindConfigValue(tenantId, "WATER_QUANTITY_SUPPLY_THRESHOLD"))
                .or(() -> safeFindConfigValue(0, "WATER_QUANTITY_SUPPLY_THRESHOLD"));
        if (rawOpt.isEmpty()) {
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(rawOpt.get());
            if (root == null || root.isNull() || !root.isObject()) {
                return Optional.empty();
            }
            double under = root.path("undersupplyThresholdPercent").asDouble(Double.NaN);
            double over = root.path("oversupplyThresholdPercent").asDouble(Double.NaN);
            if (!Double.isFinite(under) || !Double.isFinite(over)) {
                return Optional.empty();
            }
            if (under < 0.0d || under > 100.0d) {
                return Optional.empty();
            }
            if (over < 0.0d || over > 1000.0d) {
                return Optional.empty();
            }
            return Optional.of(new WaterSupplyThreshold(under, over));
        } catch (Exception e) {
            log.warn("Invalid water supply threshold config for tenantId {}: {}", tenantId, e.getMessage());
            return Optional.empty();
        }
    }

    private static String toPlain(BigDecimal value) {
        if (value == null) {
            return "";
        }
        return value.stripTrailingZeros().toPlainString();
    }

    private record WaterSupplyThreshold(double undersupplyThresholdPercent, double oversupplyThresholdPercent) {
    }

    /**
     * The single guard every resolved issue reason passes before it is stored or published.
     *
     * <p>Must be called <em>after</em> reason resolution and <em>before</em> any database write or
     * Kafka publish, so a rejected reason leaves no trace. Two rules, with deliberately different
     * scopes — keep both here rather than splitting them, so a new resolution path cannot pick up
     * one and miss the other:
     *
     * <p><strong>Length, unconditionally.</strong> {@code IssueReportRequest} caps the field the
     * operator types, but a resolved reason need not be operator input: the template path takes a
     * label from {@code TemplateOption}, the config paths take one from
     * {@code findIssueReportReasons} or the {@code SUPPLY_OUTAGE_REASONS} JSON, and all three
     * arrive from the database unmeasured. Over
     * {@link IssueReportRequest#MAX_ISSUE_REASON_LENGTH} the value still writes fine to the
     * {@code TEXT} columns on this side and then fails the analytics consumer's insert into
     * {@code VARCHAR(255)} {@code fact_water_quantity_table.outage_reason} — the reason is lost
     * where it is actually reported on, and lost asynchronously, so nothing surfaces here.
     * Rejecting the whole submission is the point: truncating would silently corrupt a reason a
     * tenant configured, and the tenant needs to fix the label instead.
     *
     * <p><strong>Characters, only for free text.</strong> {@code matchedConfiguredReason} is why
     * this parameter exists: a reason the operator picked from the menu is constrained to the
     * configured set already, and tenant-configured labels may legitimately contain punctuation
     * that {@link #ISSUE_REASON_ALLOWED} forbids. Applying the allowlist unconditionally would
     * false-reject a valid menu pick. Note this cannot be simplified to
     * {@code reasons.contains(resolvedIssueReason)} — the template path can fall back to
     * {@code TemplateOption.canonicalLabel()}, which is not a member of the label list.
     *
     * @throws IllegalStateException for an over-length reason, with a message the localiser
     *                               deliberately does not recognise: an operator cannot fix a
     *                               misconfigured label, so they get the caller's generic reply
     *                               while the suppressed detail is logged for ops. For a
     *                               disallowed character, with the message the localiser maps to
     *                               "Issue reason can only contain letters, numbers, and spaces."
     */
    private static void requireStorableIssueReason(String resolvedIssueReason,
                                                   boolean matchedConfiguredReason) {
        if (resolvedIssueReason != null
                && resolvedIssueReason.length() > IssueReportRequest.MAX_ISSUE_REASON_LENGTH) {
            throw new IllegalStateException("issueReason exceeds the maximum storable length of "
                    + IssueReportRequest.MAX_ISSUE_REASON_LENGTH + " characters");
        }
        if (matchedConfiguredReason) {
            return;
        }
        if (!ISSUE_REASON_ALLOWED.matcher(resolvedIssueReason).matches()) {
            throw new IllegalStateException("issueReason contains invalid characters");
        }
    }

    private Optional<String> resolveSelection(String rawSelection, List<String> options) {
        String value = rawSelection.trim();
        Integer index = parseSelectionIndex(value, options.size());
        if (index != null) {
            return Optional.of(options.get(index));
        }
        return options.stream().filter(v -> v.equalsIgnoreCase(value)).findFirst();
    }

    private boolean shouldStoreIssueAsAnomaly(String selectedKey, String rawIssueReason, Set<String> anomalySelectionKeys) {
        // Primary: selection key resolved from templates/config by index or label match.
        if (selectedKey != null) {
            String normalizedKey = selectedKey.trim();
            if (anomalySelectionKeys.contains(normalizedKey)) {
                return true;
            }
            if (isReasonKey(normalizedKey)) {
                return false;
            }
        }
        // Fallback: raw numeric selection (legacy clients can send only the number).
        if (rawIssueReason == null) {
            return false;
        }
        String trimmed = rawIssueReason.trim();
        return "2".equals(trimmed) || "3".equals(trimmed) || "5".equals(trimmed);
    }

    private boolean isReasonKey(String key) {
        if (key == null) {
            return false;
        }
        String normalized = key.trim().toUpperCase(Locale.ROOT);
        return normalized.startsWith("REASON_");
    }

    private String normalizeIssueReportSelectedKey(String selectedKey) {
        if (selectedKey == null || selectedKey.isBlank()) {
            return selectedKey;
        }
        String key = selectedKey.trim().toUpperCase(Locale.ROOT);
        return switch (key) {
            case "REASON_1" -> "meterReplace";
            case "REASON_2" -> "incorrectReadingEnteredPreviously";
            case "REASON_3" -> "noReadingSubmission";
            case "REASON_4" -> "noWaterSupply";
            default -> selectedKey;
        };
    }

    private String resolveIssueSelectionKey(String rawIssueReason,
                                            String resolvedIssueReason,
                                            List<String> reasons,
                                            List<String> selectionKeys) {
        String raw = rawIssueReason == null ? "" : rawIssueReason.trim();
        Integer index = parseSelectionIndex(raw, reasons.size());
        if (index != null) {
            if (index >= 0 && index < selectionKeys.size()) {
                return selectionKeys.get(index);
            }
            if (index >= 0 && index < reasons.size()) {
                return toLowerCamelToken(reasons.get(index));
            }
        }

        for (int i = 0; i < reasons.size(); i++) {
            if (reasons.get(i).equalsIgnoreCase(resolvedIssueReason)) {
                if (i < selectionKeys.size()) {
                    return selectionKeys.get(i);
                }
                return toLowerCamelToken(resolvedIssueReason);
            }
        }

        String selected = toLowerCamelToken(resolvedIssueReason);
        return selected == null || selected.isBlank() ? "others" : selected;
    }

    private Integer parseSelectionIndex(String rawSelection, int optionCount) {
        if (rawSelection == null || rawSelection.isBlank()) {
            return null;
        }

        String trimmed = rawSelection.trim();
        int digitEnd = 0;
        while (digitEnd < trimmed.length() && Character.isDigit(trimmed.charAt(digitEnd))) {
            digitEnd++;
        }
        if (digitEnd > 0) {
            int oneBased = Integer.parseInt(trimmed.substring(0, digitEnd));
            if (oneBased >= 1 && oneBased <= optionCount) {
                return oneBased - 1;
            }
            return null;
        }

        String normalized = trimmed.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{Nd}]+", "");
        int oneBased = switch (normalized) {
            case "one", "first", "ek", "एक" -> 1;
            case "two", "second", "do", "दो" -> 2;
            case "three", "third", "teen", "तीन" -> 3;
            case "four", "fourth", "char", "चार" -> 4;
            case "five", "fifth", "paanch", "panch", "पांच", "पाँच" -> 5;
            default -> -1;
        };
        if (oneBased >= 1 && oneBased <= optionCount) {
            return oneBased - 1;
        }
        return null;
    }

    private String toLowerCamelToken(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        String sanitized = input.replaceAll("[^A-Za-z0-9]+", " ").trim();
        if (sanitized.isBlank()) {
            return null;
        }
        String[] parts = sanitized.split("\\s+");
        if (parts.length == 0) {
            return null;
        }
        StringBuilder out = new StringBuilder(parts[0].toLowerCase(Locale.ROOT));
        for (int i = 1; i < parts.length; i++) {
            if (parts[i].isBlank()) {
                continue;
            }
            String lower = parts[i].toLowerCase(Locale.ROOT);
            out.append(Character.toUpperCase(lower.charAt(0)));
            if (lower.length() > 1) {
                out.append(lower.substring(1));
            }
        }
        return out.toString();
    }

    private List<Long> resolveAnalyticsUserIds(String schemaName, Long schemeId, Long fallbackUserId) {
        List<Long> subDivisionalOfficerIds = telemetryTenantRepository.findSubDivisionalOfficerUserIdsForScheme(schemaName, schemeId);
        if (subDivisionalOfficerIds != null && !subDivisionalOfficerIds.isEmpty()) {
            return subDivisionalOfficerIds;
        }
        List<Long> sectionOfficerIds = telemetryTenantRepository.findSectionOfficerUserIdsForScheme(schemaName, schemeId);
        if (sectionOfficerIds != null && !sectionOfficerIds.isEmpty()) {
            return sectionOfficerIds;
        }
        return List.of(fallbackUserId);
    }

    private List<Long> resolveSdoUserIds(String schemaName, Long schemeId) {
        List<Long> subDivisionalOfficerIds = telemetryTenantRepository.findSubDivisionalOfficerUserIdsForScheme(schemaName, schemeId);
        return subDivisionalOfficerIds == null ? List.of() : subDivisionalOfficerIds;
    }

    private int calculateConsecutiveDays(List<LocalDate> dates, LocalDate startDate) {
        if (dates == null || dates.isEmpty() || startDate == null) {
            return 0;
        }
        int count = 0;
        LocalDate cursor = startDate;
        for (LocalDate date : dates) {
            if (date == null) {
                continue;
            }
            if (date.isEqual(cursor)) {
                count++;
                cursor = cursor.minusDays(1);
            } else if (date.isBefore(cursor)) {
                break;
            }
        }
        return count;
    }

    /**
     * Logs a failed chatbot answer. {@link IllegalStateException} is what this service throws for an
     * expected outcome — an operator's invalid input, a missing mapping or config — so it is a WARN
     * without a stack trace; anything else is unexpected and keeps its ERROR and stack trace. Either
     * way the phone is masked: phone numbers are PII and appear raw only at DEBUG.
     */
    private static void logFailure(String what, String contactId, Exception e) {
        if (e instanceof IllegalStateException) {
            log.warn("{} for contact {}: {}", what, maskPhone(contactId), e.getMessage());
        } else {
            log.error("{} for contact {}: {}", what, maskPhone(contactId), e.getMessage(), e);
        }
        log.debug("{} for contactId {}", what, contactId);
    }

    private static String maskPhone(String phone) {
        if (phone == null || phone.isBlank()) {
            return "n/a";
        }
        String digits = phone.replaceAll("\\D", "");
        return digits.length() <= 4 ? "****" : "****" + digits.substring(digits.length() - 4);
    }
}
