package org.arghyam.jalsoochak.telemetry.service.capture;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.arghyam.jalsoochak.telemetry.channel.MeterRegister;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannel;
import org.arghyam.jalsoochak.telemetry.event.TelemetryEventPublisher;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryConfirmedReadingSnapshot;
import org.arghyam.jalsoochak.telemetry.repository.TelemetryTenantRepository;
import org.arghyam.jalsoochak.telemetry.repository.TenantAnomalyRecord;
import org.arghyam.jalsoochak.telemetry.service.AnomalyConstants;
import org.arghyam.jalsoochak.telemetry.service.IngestionSource;
import org.arghyam.jalsoochak.telemetry.service.capture.ReadingBelowPreviousPolicy.Mode;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * READING-BELOW-PREVIOUS: whether a cumulative meter reading (BFM, ELM) may be lower than the scheme's
 * last confirmed reading before its day. A meter's running total only stays level or rises until the
 * meter is replaced, so a lower value is a misread or mistyped one. An equal value is a day with no
 * supply and always passes.
 *
 * <p>What happens to a lower reading is the {@link ReadingBelowPreviousPolicy} mode:
 * <ul>
 *   <li>OFF: nothing is checked, and no baseline is read.</li>
 *   <li>AUDIT: it is logged and counted, then accepted. No anomaly is recorded, so dashboards don't move
 *       while the problem is sized.</li>
 *   <li>ENFORCE: this records a {@code READING_LESS_THAN_PREVIOUS} anomaly, with no reading row behind
 *       it, publishes {@code ANOMALY_RECORDED} and returns a {@link Rejection}; the caller writes
 *       nothing and replies.</li>
 * </ul>
 *
 * <p>Not checked: a channel that isn't a running total; a meter-replacement reading, which starts a new
 * baseline; a reading whose baseline is older than a meter replacement recorded by the end of its day,
 * since that baseline is the old meter's; and a lenient-ingestion submission, whose placeholder scheme
 * mixes readings of unrelated schemes. Callers apply it to operator submissions and the partner API only. Officer corrections,
 * quarantine release, backfill and reset are how a bad earlier reading gets fixed, so they must stay open.
 *
 * <p>The baseline is the latest confirmed, non-quarantined, non-zero reading on the same channel and
 * register strictly before the reading's day, which is the one analytics measures the day's volume from.
 * A reading earlier the same day never counts, so a correction later in the day is judged as the first
 * value was.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReadingBelowPreviousGuard {

    static final String METRIC = "reading_below_previous";

    /** Which entry point asked. A metric tag, so the values are fixed and few. */
    public enum Path {
        /** A WhatsApp meter photo. */
        WHATSAPP_PHOTO("whatsapp_photo"),
        /** A reading the operator typed on WhatsApp. */
        WHATSAPP_TYPED("whatsapp_typed"),
        /** The operator's correction of their own earlier reading on WhatsApp. */
        WHATSAPP_UPDATE_PREVIOUS("whatsapp_update_previous"),
        /** {@code POST /readings} on the partner API. */
        API_SUBMISSION("api_submission"),
        /** {@code PUT /readings} on the partner API. */
        API_CORRECTION("api_correction");

        private final String tag;

        Path(String tag) {
            this.tag = tag;
        }

        /** A correction of a stored reading, whose refusal analytics must not count as a submission. */
        boolean isCorrection() {
            return this == WHATSAPP_UPDATE_PREVIOUS || this == API_CORRECTION;
        }

        public String tag() {
            return tag;
        }
    }

    /**
     * A reading about to be stored.
     *
     * @param operatorId             who the anomaly is filed against
     * @param register               null reads as {@link MeterRegister#STANDARD}
     * @param readingDate            the day the reading is for; its baseline is from an earlier day
     * @param value                  in its stored unit; null is not checked
     * @param meterReplaced          true when this reading starts a new meter's baseline
     * @param ingestionSource        an {@link IngestionSource} bitmask; null reads as NORMAL
     * @param excludeReadingId       the row this value corrects, which is never its own baseline
     * @param aiReading              the value OCR extracted, for the anomaly; null when nothing was read
     * @param aiConfidencePercentage OCR's confidence, for the anomaly
     */
    @Builder
    public record ProposedReading(
            String schemaName,
            Integer tenantId,
            Long operatorId,
            Long schemeId,
            ReadingChannel channel,
            MeterRegister register,
            LocalDate readingDate,
            BigDecimal value,
            boolean meterReplaced,
            Integer ingestionSource,
            Long excludeReadingId,
            Path path,
            BigDecimal aiReading,
            BigDecimal aiConfidencePercentage
    ) {
        public ProposedReading {
            Objects.requireNonNull(schemaName, "schemaName");
            Objects.requireNonNull(schemeId, "schemeId");
            Objects.requireNonNull(channel, "channel");
            Objects.requireNonNull(readingDate, "readingDate");
            Objects.requireNonNull(path, "path");
            if (register == null) {
                register = MeterRegister.STANDARD;
            }
        }
    }

    /**
     * A reading rejected under ENFORCE, its anomaly already recorded. The values are for the operator's
     * reply only: a partner API response must not carry them, or an API key could read any scheme's last
     * reading by submitting a tiny number.
     */
    public record Rejection(BigDecimal submitted, BigDecimal previous) {
    }

    private final ReadingBelowPreviousPolicy policy;
    private final TelemetryTenantRepository telemetryTenantRepository;
    private final TelemetryEventPublisher telemetryEventPublisher;
    private final MeterRegistry meterRegistry;

    /** @return the rejection under ENFORCE; empty when the reading may be stored */
    public Optional<Rejection> check(ProposedReading reading) {
        if (!reading.channel().isCumulative()) {
            return Optional.empty();
        }
        Mode mode = policy.modeFor(reading.tenantId());
        if (mode == Mode.OFF) {
            return Optional.empty();
        }
        if (reading.meterReplaced() || isLenientIngestion(reading) || reading.value() == null) {
            count(mode, reading, "skipped");
            return Optional.empty();
        }

        Optional<TelemetryConfirmedReadingSnapshot> baselineOpt =
                telemetryTenantRepository.findLatestConfirmedReadingSnapshotBeforeDate(
                        reading.schemaName(),
                        reading.schemeId(),
                        reading.channel(),
                        reading.register(),
                        reading.readingDate(),
                        reading.excludeReadingId());
        if (baselineOpt.isEmpty()) {
            count(mode, reading, "no_baseline");
            return Optional.empty();
        }
        TelemetryConfirmedReadingSnapshot baseline = baselineOpt.get();
        if (reading.value().compareTo(baseline.confirmedReading()) >= 0) {
            count(mode, reading, "accepted");
            return Optional.empty();
        }
        // Looked up only for a lower reading, which is rare. This catches a second reading on the day a
        // meter is replaced, and a correction of the replacement reading itself, whose baseline is the
        // old meter's total.
        if (telemetryTenantRepository.existsMeterReplacementAfter(
                reading.schemaName(),
                reading.schemeId(),
                reading.channel(),
                baseline.readingAt(),
                reading.readingDate())) {
            count(mode, reading, "skipped");
            return Optional.empty();
        }

        boolean enforcing = mode == Mode.ENFORCE;
        log.warn("{} mode={} path={} tenantId={} schemeId={} operatorId={} channel={} register={} readingDate={} "
                        + "submitted={} previous={} previousCreatedAt={}",
                enforcing ? "reading_below_previous_rejected" : "reading_below_previous_would_reject",
                mode, reading.path().tag(), reading.tenantId(), reading.schemeId(), reading.operatorId(),
                reading.channel(), reading.register(), reading.readingDate(),
                reading.value().toPlainString(), baseline.confirmedReading().toPlainString(), baseline.createdAt());
        if (!enforcing) {
            count(mode, reading, "would_reject");
            return Optional.empty();
        }
        recordAnomaly(reading, baseline);
        count(mode, reading, "rejected");
        return Optional.of(new Rejection(reading.value(), baseline.confirmedReading()));
    }

    private static boolean isLenientIngestion(ProposedReading reading) {
        return reading.ingestionSource() != null && reading.ingestionSource() != IngestionSource.NORMAL;
    }

    /**
     * The tenant row and the {@code ANOMALY_RECORDED} event carry the same numbers. The event gets a
     * fresh correlation id and no submission's: the reading is refused before any row is written, as on
     * the duplicate-image path.
     */
    private void recordAnomaly(ProposedReading reading, TelemetryConfirmedReadingSnapshot baseline) {
        String reason = reading.path().isCorrection()
                ? AnomalyConstants.REASON_READING_LESS_THAN_PREVIOUS_CORRECTION_REJECTED
                : AnomalyConstants.REASON_READING_LESS_THAN_PREVIOUS;
        telemetryTenantRepository.createTenantAnomalyRecord(
                reading.schemaName(),
                TenantAnomalyRecord.builder()
                        .userId(reading.operatorId())
                        .schemeId(reading.schemeId())
                        .type(AnomalyConstants.TYPE_READING_LESS_THAN_PREVIOUS)
                        .reason(reason)
                        .status(AnomalyConstants.STATUS_OPEN)
                        .aiReading(reading.aiReading())
                        .aiConfidencePercentage(reading.aiConfidencePercentage())
                        .overriddenReading(reading.value())
                        .retries(0)
                        .previousReading(baseline.confirmedReading())
                        .previousReadingDate(baseline.createdAt())
                        .flowReadingId(null)
                        .build());
        telemetryEventPublisher.publishAnomalyRecorded(
                reading.tenantId(),
                AnomalyConstants.TYPE_READING_LESS_THAN_PREVIOUS,
                reading.operatorId(),
                reading.schemeId(),
                reading.aiReading(),
                reading.aiConfidencePercentage(),
                reading.value(),
                0,
                baseline.confirmedReading(),
                baseline.createdAt(),
                0,
                reason,
                AnomalyConstants.STATUS_OPEN,
                UUID.randomUUID().toString(),
                null,
                Instant.now());
    }

    private void count(Mode mode, ProposedReading reading, String outcome) {
        Counter.builder(METRIC)
                .tag("mode", mode.name())
                .tag("channel", reading.channel().name())
                .tag("path", reading.path().tag())
                .tag("outcome", outcome)
                .register(meterRegistry)
                .increment();
    }
}
