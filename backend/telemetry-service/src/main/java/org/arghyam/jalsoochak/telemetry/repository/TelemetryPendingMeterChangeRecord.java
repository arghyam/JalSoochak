package org.arghyam.jalsoochak.telemetry.repository;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * @param readingDate the row's {@code reading_date}: the day a value written over the row is stored on,
 *                    which may be earlier than today
 */
public record TelemetryPendingMeterChangeRecord(
        Long id,
        String correlationId,
        Long createdBy,
        BigDecimal extractedReading,
        LocalDate readingDate
) {
}
