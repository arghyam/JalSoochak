package org.arghyam.jalsoochak.telemetry.dto.response;

/**
 * Why an OCR provider asked for a new photo of a meter it did find. Each provider maps its own codes
 * onto these, so capture can tell the submitter what to change without knowing the provider.
 */
public enum OcrRetakeReason {

    /** The display shows another screen or unit, not the total the channel reads. */
    WRONG_SCREEN,

    /** The display shows the kVAh total, and the provider reads only kWh. */
    KVAH_SCREEN,

    /** No unit label is visible, so it is not certain which total is shown. */
    UNIT_LABEL_NOT_VISIBLE
}
