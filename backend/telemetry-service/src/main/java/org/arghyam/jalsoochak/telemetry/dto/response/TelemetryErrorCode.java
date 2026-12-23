package org.arghyam.jalsoochak.telemetry.dto.response;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Stable, machine-readable error codes returned on telemetry reading responses
 * ({@link CreateReadingResponse} and {@link ReadingsDataResponse}).
 *
 * <p>This enum is the single source of truth for the {@code errorCode} field of the reading API.
 * Each constant serializes to its {@code UPPER_SNAKE_CASE} {@link #code()} value via {@link JsonValue};
 * the field is omitted from the JSON when {@code null} (the DTOs are annotated
 * {@code @JsonInclude(NON_NULL)}), so a code is present only on failure responses. The wire value
 * intentionally mirrors the constant name so the Java identifier and the JSON contract stay in step.
 *
 * <p><b>Contract note:</b> the wire values below are part of the public API. Consumers may branch on
 * them, so add new constants rather than repurposing existing ones, and do not rename a
 * {@link #code()} string once released.
 */
public enum TelemetryErrorCode {

    /** The OCR provider call threw / failed while extracting a reading from the image. */
    FLOW_VISION_FAILED("FLOW_VISION_FAILED"),

    /**
     * Reserved for an explicit OCR provider "REJECTED" status. Not currently emitted — the
     * unreadable-image path uses {@link #UNREADABLE_IMAGE}. Kept for forward compatibility.
     */
    FLOW_VISION_REJECTED("FLOW_VISION_REJECTED"),

    /** The OCR provider responded but produced no usable meter reading (image could not be read). */
    UNREADABLE_IMAGE("UNREADABLE_IMAGE"),

    /**
     * The OCR provider found no meter in the photo (the provider's no-meter status): the image is rotated,
     * unrelated or random. Distinct from {@link #UNREADABLE_IMAGE}, where a meter was seen but its
     * digits could not be read, so a caller can ask for a photo <em>of the meter</em> rather than a
     * clearer one.
     */
    NO_METER_DETECTED("NO_METER_DETECTED"),

    /**
     * The OCR provider found the meter, but its display shows another screen than the total the channel
     * reads (an ELM meter showing voltage, or kVAh while only kWh is read). Distinct from
     * {@link #UNREADABLE_IMAGE}, so a caller can ask for a photo of the right screen rather than a clearer one.
     */
    WRONG_METER_SCREEN("WRONG_METER_SCREEN"),

    /** The submitted image's extracted reading duplicates the previous confirmed reading. */
    DUPLICATE_IMAGE("DUPLICATE_IMAGE"),

    /** Request bean validation ({@code @Valid}) failed (e.g. a required field was blank). */
    VALIDATION_FAILED("VALIDATION_FAILED"),

    /** The request body could not be parsed (malformed JSON / unreadable message). */
    MALFORMED_REQUEST("MALFORMED_REQUEST"),

    /** Missing or invalid API key (HTTP 401), or a 400 whose reason references the API key. */
    INVALID_API_KEY("INVALID_API_KEY"),

    /**
     * The submission declared a {@code channel} that is not one of the supported reading channels
     * (BFM, ELM, PDU, IOT, MAN). Rejected rather than defaulted, so a mistyped channel cannot be
     * processed with another channel's arithmetic.
     */
    CHANNEL_NOT_SUPPORTED("CHANNEL_NOT_SUPPORTED"),

    /**
     * The submission's {@code reading_unit} is not one of the units its reading channel accepts, or it
     * came with a photo and no {@code confirmed_reading} and is not the unit OCR read the photo in (a
     * photo is read in m3 for BFM, and in kWh or kVAh for ELM), or a correction would move a reading read
     * from a photo to the other register. Rejected rather than ignored, so a value is never stored in the
     * wrong unit.
     */
    READING_UNIT_NOT_SUPPORTED("READING_UNIT_NOT_SUPPORTED"),

    /**
     * The submission sent only a meter photo, and its reading channel can't read one: PDU readings are
     * always typed in, and ELM photos wait for an ELM OCR model. A photo sent with a
     * {@code confirmed_reading} is accepted on every channel; the photo is kept and not read.
     */
    IMAGE_NOT_SUPPORTED_FOR_CHANNEL("IMAGE_NOT_SUPPORTED_FOR_CHANNEL"),

    /** Unclassified server-side failure while processing the reading. */
    PROCESSING_FAILED("PROCESSING_FAILED"),

    /** The operator is not mapped to the submitted (state/centre) scheme. */
    OPERATOR_NOT_MAPPED_TO_SCHEME("OPERATOR_NOT_MAPPED_TO_SCHEME"),

    /** The submitted scheme could not be found. */
    SCHEME_NOT_FOUND("SCHEME_NOT_FOUND"),

    /** The tenant named by the request's {@code X-Tenant-Code} could not be found. */
    TENANT_NOT_FOUND("TENANT_NOT_FOUND"),

    /** The operator could not be found. */
    OPERATOR_NOT_FOUND("OPERATOR_NOT_FOUND"),

    /** An internal server error (HTTP 500) surfaced as a business response. */
    SERVER_ERROR("SERVER_ERROR"),

    /** A client request error (HTTP 400) not matched by a more specific code. */
    BAD_REQUEST("BAD_REQUEST"),

    /** Fallback used when the failure could not be classified (e.g. null/blank reason). */
    REQUEST_FAILED("REQUEST_FAILED"),

    /**
     * The reading is not usable: the daily volume it implies is not plausible for the scheme that
     * produced it, or a PDU run, or a scheme's PDU runs on one day together, are longer than a day
     * (1,440 minutes).
     *
     * <p><b>Deliberately vaguer than the anomaly it comes from.</b> Internally the same rejection is
     * {@code AnomalyConstants.TYPE_IMPLAUSIBLE_WATER_SUPPLY} / {@code EscalationType
     * .IMPLAUSIBLE_WATER_SUPPLY}, which names the condition for the staff reading it on a dashboard.
     * On the wire it must not: naming it after water supply tells a caller the rejection is
     * volume-derived, and the accompanying message must never echo the ceiling — an API-key holder
     * could otherwise solve for the scheme's connection count and the per-person limit in two
     * submissions. The numbers stay in the anomaly row, the Kafka event and the server log.
     */
    ABNORMAL_READING("ABNORMAL_READING"),

    /**
     * A running-total reading (BFM, ELM) is lower than the scheme's last confirmed reading before its
     * day, and the tenant enforces the check.
     *
     * <p><b>Names no value.</b> Neither the message nor {@code lastConfirmedReading} carries the
     * previous reading, or an API-key holder could read any scheme's last reading by submitting a tiny
     * number. It stays in the anomaly row, the Kafka event and the server log.
     */
    READING_BELOW_PREVIOUS("READING_BELOW_PREVIOUS");

    private final String code;

    TelemetryErrorCode(String code) {
        this.code = code;
    }

    /** The stable {@code UPPER_SNAKE_CASE} value serialized to the {@code errorCode} JSON field. */
    @JsonValue
    public String code() {
        return code;
    }
}
