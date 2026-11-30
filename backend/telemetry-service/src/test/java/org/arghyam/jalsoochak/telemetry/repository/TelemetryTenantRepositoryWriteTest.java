package org.arghyam.jalsoochak.telemetry.repository;

import org.arghyam.jalsoochak.telemetry.channel.ReadingChannel;
import org.arghyam.jalsoochak.telemetry.channel.ReportingChannel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Write-path behaviour of {@link TelemetryTenantRepository}: the insert/update SQL it assembles per
 * tenant schema version, the placeholder/lenient-ingest provisioning, and the guards that make
 * tracking writes safe no-ops on schemas that predate a migration.
 */
@DisplayName("TelemetryTenantRepository — write paths")
class TelemetryTenantRepositoryWriteTest extends AbstractTelemetryTenantRepositoryTest {

    private static final LocalDateTime READING_AT = LocalDateTime.of(2026, 3, 1, 6, 30);
    private static final LocalDateTime UPDATED_AT = LocalDateTime.of(2026, 3, 1, 6, 30, 4, 567_000);

    @Nested
    @DisplayName("createFlowReading")
    class CreateFlowReading {

        @Test
        void usesPayloadJsonAndOcrCorrelationColumnsOnFullyMigratedSchema() {
            onColumnExists(true);
            onQuery("INSERT INTO", row("id", 501L, "updated_at", UPDATED_AT));

            Long id = repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    new BigDecimal("10"), new BigDecimal("11"), "corr-1", "ocr-1", "img", "reason", null, null, ReportingChannel.WHATSAPP).id();

            assertThat(id).isEqualTo(501L);
            String sql = capturedReturningRowSql();
            assertThat(sql).contains("payload_json").contains("ocr_correlation_id");
            assertThat(capturedReturningRowArgs()).contains("ocr-1");
        }

        @Test
        void omitsPayloadJsonOnLegacySchema() {
            onColumnExists(false);
            onQuery("INSERT INTO", row("id", 502L, "updated_at", UPDATED_AT));

            repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    new BigDecimal("10"), new BigDecimal("11"), "corr-1", null, "img", "reason", null, null, ReportingChannel.WHATSAPP);

            String sql = capturedReturningRowSql();
            assertThat(sql).doesNotContain("payload_json").contains("correlation_id, quantity");
            assertThat(sql).contains("reading_at");
        }

        @Test
        void usesPayloadJsonOnlyWhenOcrCorrelationColumnAbsent() {
            onColumnsExisting("payload_json", "observation_time");
            onQuery("INSERT INTO", row("id", 503L, "updated_at", UPDATED_AT));

            repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    new BigDecimal("10"), new BigDecimal("11"), "corr-1", null, "img", "reason", null, null, ReportingChannel.WHATSAPP);

            String sql = capturedReturningRowSql();
            assertThat(sql).contains("payload_json")
                    .contains("correlation_id, quantity")
                    .contains("observation_time");
        }

        @Test
        void usesOcrCorrelationColumnOnlyWhenPayloadJsonAbsent() {
            onColumnsExisting("ocr_correlation_id");
            onQuery("INSERT INTO", row("id", 504L, "updated_at", UPDATED_AT));

            repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    new BigDecimal("10"), new BigDecimal("11"), "corr-1", "ocr-1", "img", "reason", null, null, ReportingChannel.WHATSAPP);

            String sql = capturedReturningRowSql();
            assertThat(sql).contains("ocr_correlation_id").doesNotContain("payload_json");
        }

        @Test
        void prefersObservationTimeOverLegacyReadingAt() {
            onColumnsExisting("observation_time");
            onQuery("INSERT INTO", row("id", 505L, "updated_at", UPDATED_AT));

            repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    BigDecimal.ONE, BigDecimal.ONE, "c", null, "", null, null, null, ReportingChannel.WHATSAPP);

            assertThat(capturedReturningRowSql()).contains("observation_time");
        }

        @Test
        void substitutesEmptyStringForNullImageUrl() {
            onColumnExists(false);
            onQuery("INSERT INTO", row("id", 506L, "updated_at", UPDATED_AT));

            repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    BigDecimal.ONE, BigDecimal.ONE, "c", null, null, null, null, null, ReportingChannel.WHATSAPP);

            assertThat(capturedReturningRowArgs()).contains("");
        }

        /**
         * The version is the updated_at the insert itself wrote, returned by the same statement, so
         * the event published for this row never pairs its values with another write's version.
         */
        @Test
        void returnsTheIdAndTheVersionTheInsertWrote() {
            onColumnExists(true);
            onQuery("INSERT INTO", row("id", 508L, "updated_at", UPDATED_AT));

            FlowReadingVersion version = repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    BigDecimal.ONE, BigDecimal.ONE, "c", null, "img", null, ReadingChannel.ELM, "kW.h", ReportingChannel.WHATSAPP);

            assertThat(version).isEqualTo(new FlowReadingVersion(508L, UPDATED_AT));
            assertThat(capturedReturningRowSql())
                    .contains("RETURNING id, updated_at")
                    .contains("clock_timestamp()");
        }

        @Test
        void writesTheChannelAndSubmittedUnitWithTheRow() {
            onColumnExists(true);
            onQuery("INSERT INTO", row("id", 509L, "updated_at", UPDATED_AT));

            repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    BigDecimal.ONE, BigDecimal.ONE, "c", null, "img", null, ReadingChannel.PDU, "min", ReportingChannel.WHATSAPP);

            assertThat(capturedReturningRowSql())
                    .contains("quantity, channel_id, submitted_unit, reported_via_id, meter_change_reason");
            assertThat(capturedReturningRowArgs()).containsSequence(3, "min", 6);
        }

        @Test
        void writesHowTheRowWasReportedWithTheRow() {
            onColumnExists(true);
            onQuery("INSERT INTO", row("id", 512L, "updated_at", UPDATED_AT));

            repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    BigDecimal.ONE, BigDecimal.ONE, "c", null, "img", null, ReadingChannel.BFM, "m3", ReportingChannel.API);

            assertThat(capturedReturningRowArgs()).containsSequence(1, "m3", ReportingChannel.API.getCode());
        }

        /** A pre-V61 schema has no reported_via_id column: how the row was reported is dropped. */
        @Test
        void dropsHowTheRowWasReportedOnAPreV61Schema() {
            onColumnsExisting("payload_json", "submitted_unit");
            onQuery("INSERT INTO", row("id", 513L, "updated_at", UPDATED_AT));

            repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    BigDecimal.ONE, BigDecimal.ONE, "c", null, "img", null, ReadingChannel.BFM, "m3", ReportingChannel.API);

            assertThat(capturedReturningRowSql()).doesNotContain("reported_via_id").contains("submitted_unit");
            assertThat(capturedReturningRowArgs()).doesNotContain(ReportingChannel.API.getCode());
        }

        /** A pre-V56 schema has no submitted_unit column: the unit is dropped, the channel is not. */
        @Test
        void dropsTheSubmittedUnitOnAPreV56Schema() {
            onColumnsExisting("payload_json");
            onQuery("INSERT INTO", row("id", 510L, "updated_at", UPDATED_AT));

            repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    BigDecimal.ONE, BigDecimal.ONE, "c", null, "img", null, ReadingChannel.ELM, "kW.h", ReportingChannel.WHATSAPP);

            assertThat(capturedReturningRowSql()).doesNotContain("submitted_unit").contains("quantity, channel_id");
            assertThat(capturedReturningRowArgs()).contains(2).doesNotContain("kW.h");
        }

        /**
         * Rows that hold no reading (scheme selection, location) keep a NULL channel, as before, and
         * still record how they were reported.
         */
        @Test
        void rowWithNoReadingStoresNoChannel() {
            onColumnExists(true);
            onQuery("INSERT INTO", row("id", 511L, "updated_at", UPDATED_AT));

            Long id = repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    BigDecimal.ZERO, BigDecimal.ZERO, "c", null, "", null, null, null, ReportingChannel.WHATSAPP).id();

            assertThat(id).isEqualTo(511L);
            assertThat(capturedReturningRowArgs()).containsSequence("c", null, null, null, 6);
        }

        @Test
        void derivesReadingDateFromReadingTimestamp() {
            onColumnExists(false);
            onQuery("INSERT INTO", row("id", 507L, "updated_at", UPDATED_AT));

            repository.createFlowReading(SCHEMA, 7L, 2L, READING_AT,
                    BigDecimal.ONE, BigDecimal.ONE, "c", null, "", null, null, null, ReportingChannel.WHATSAPP);

            assertThat(capturedReturningRowArgs()).contains(LocalDate.of(2026, 3, 1));
        }
    }

    @Nested
    @DisplayName("lenient ingest provisioning")
    class LenientIngest {

        @Test
        void getOrCreatePlaceholderSchemeReusesExistingPlaceholder() {
            onQuery("is_auto_provisioned = TRUE", row("id", 900L));

            assertThat(repository.getOrCreatePlaceholderScheme(SCHEMA, "S-1", "C-1")).isEqualTo(900L);
            Mockito.verify(jdbcTemplate, Mockito.never())
                    .queryForObject(ArgumentMatchers.contains("INSERT INTO"),
                            ArgumentMatchers.eq(Number.class), ArgumentMatchers.any(Object[].class));
        }

        // LENIENT-INGEST: placeholders must be created Non-Operative so they never inflate
        // operative-scheme dashboards, and flagged is_auto_provisioned so they stay discoverable for
        // reconciliation. The retired is_active column is deliberately absent from the insert.
        @Test
        void getOrCreatePlaceholderSchemeInsertsNonOperativeAutoProvisionedRow() {
            onScalar("INSERT INTO", Number.class, 901L);

            assertThat(repository.getOrCreatePlaceholderScheme(SCHEMA, "S-1", "C-1")).isEqualTo(901L);
            assertThat(capturedInsertSql())
                    .contains("is_auto_provisioned")
                    .doesNotContain("is_active")
                    .contains("0, 0, TRUE");
        }

        @Test
        void getOrCreatePlaceholderSchemeLabelsByStateIdWhenPresent() {
            onScalar("INSERT INTO", Number.class, 902L);

            repository.getOrCreatePlaceholderScheme(SCHEMA, " S-1 ", "C-1");

            assertThat(capturedInsertArgs())
                    .contains("Auto-provisioned scheme (state:S-1)");
        }

        @Test
        void getOrCreatePlaceholderSchemeLabelsByCentreIdWhenStateIdBlank() {
            onScalar("INSERT INTO", Number.class, 903L);

            repository.getOrCreatePlaceholderScheme(SCHEMA, null, "C-9");

            assertThat(capturedInsertArgs())
                    .contains("Auto-provisioned scheme (centre:C-9)");
        }

        @Test
        void getOrCreatePlaceholderSchemeRecoversFromInsertRace() {
            // Another request inserted the same placeholder between our SELECT and our INSERT: the
            // first lookup misses, the insert hits the unique constraint, the re-read finds their row.
            failInsertWithDuplicateKey();
            onQuerySequence("is_auto_provisioned = TRUE",
                    java.util.List.of(),
                    java.util.List.of(row("id", 904L)));

            assertThat(repository.getOrCreatePlaceholderScheme(SCHEMA, "S-1", "C-1")).isEqualTo(904L);
        }

        @Test
        void getOrCreatePlaceholderSchemeRethrowsWhenRaceLookupAlsoFindsNothing() {
            // The constraint violation was not a race, so there is nothing to recover to.
            failInsertWithDuplicateKey();

            assertThatThrownBy(() -> repository.getOrCreatePlaceholderScheme(SCHEMA, "S-1", "C-1"))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }

        @Test
        void getOrCreateUnknownOperatorReusesExistingSentinel() {
            onQuery("is_auto_provisioned = TRUE", row("id", 910L));

            assertThat(repository.getOrCreateUnknownOperatorUserId(SCHEMA, 3)).isEqualTo(910L);
        }

        @Test
        void getOrCreateUnknownOperatorInsertsSentinelWithInvalidEmail() {
            onScalar("INSERT INTO", Number.class, 911L);

            assertThat(repository.getOrCreateUnknownOperatorUserId(SCHEMA, 3)).isEqualTo(911L);
            assertThat(capturedInsertArgs())
                    .contains("unknown-operator@auto.jalsoochak.invalid");
            assertThat(capturedInsertSql()).contains("'Unknown Operator'");
        }

        @Test
        void getOrCreateUnknownOperatorRecoversFromInsertRace() {
            failInsertWithDuplicateKey();
            onQuerySequence("is_auto_provisioned = TRUE",
                    java.util.List.of(),
                    java.util.List.of(row("id", 912L)));

            assertThat(repository.getOrCreateUnknownOperatorUserId(SCHEMA, 3)).isEqualTo(912L);
        }

        @Test
        void getOrCreateUnknownOperatorRethrowsWhenRaceLookupFindsNothing() {
            failInsertWithDuplicateKey();

            assertThatThrownBy(() -> repository.getOrCreateUnknownOperatorUserId(SCHEMA, 3))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }

        /** Makes the RETURNING-id insert fail the way a concurrent duplicate insert would. */
        private void failInsertWithDuplicateKey() {
            Mockito.doThrow(new DataIntegrityViolationException("duplicate key"))
                    .when(jdbcTemplate)
                    .queryForObject(ArgumentMatchers.contains("INSERT INTO"),
                            ArgumentMatchers.eq(Number.class),
                            ArgumentMatchers.any(Object[].class));
        }
    }

    @Nested
    @DisplayName("ingestion tracking")
    class IngestionTracking {

        @Test
        void applyIngestionTrackingIsNoOpForNullReadingId() {
            onColumnExists(true);

            repository.applyIngestionTracking(SCHEMA, null, 3, "S-1", "C-1", "hash");

            Mockito.verify(jdbcTemplate, Mockito.never())
                    .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(Object[].class));
        }

        @Test
        void applyIngestionTrackingIsNoOpOnPreMigrationSchema() {
            onColumnExists(false);

            repository.applyIngestionTracking(SCHEMA, 5L, 3, "S-1", "C-1", "hash");

            Mockito.verify(jdbcTemplate, Mockito.never())
                    .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(Object[].class));
        }

        @Test
        void applyIngestionTrackingWritesBitmaskAndSubmittedIds() {
            onColumnExists(true);

            repository.applyIngestionTracking(SCHEMA, 5L, 3, " S-1 ", "C-1", "hash");

            assertThat(capturedUpdateSql()).contains("ingestion_source");
            assertThat(capturedUpdateArgs()).containsExactly(3, "S-1", "C-1", "hash", 5L);
        }

        @Test
        void applyIngestionTrackingNormalisesBlankSubmittedValuesToNull() {
            onColumnExists(true);

            repository.applyIngestionTracking(SCHEMA, 5L, 1, "  ", null, "");

            assertThat(capturedUpdateArgs()).containsExactly(1, null, null, null, 5L);
        }

        @Test
        void applyConfirmedReadingSourceIsNoOpOnPreMigrationSchema() {
            onColumnExists(false);

            repository.applyConfirmedReadingSource(SCHEMA, 5L, 2, "{}");

            Mockito.verify(jdbcTemplate, Mockito.never())
                    .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(Object[].class));
        }

        @Test
        void applyConfirmedReadingSourceIsNoOpForNullReadingId() {
            onColumnExists(true);

            repository.applyConfirmedReadingSource(SCHEMA, null, 2, "{}");

            Mockito.verify(jdbcTemplate, Mockito.never())
                    .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(Object[].class));
        }

        @Test
        void applyConfirmedReadingSourceWritesProvenanceOnly_whenAuditJsonBlank() {
            onColumnsExisting("confirmed_reading_source");

            repository.applyConfirmedReadingSource(SCHEMA, 5L, 2, "   ");

            assertThat(allUpdateSql()).hasSize(1);
            assertThat(allUpdateSql().get(0)).contains("confirmed_reading_source");
        }

        @Test
        void applyConfirmedReadingSourceFoldsAuditJsonIntoPayload() {
            onColumnsExisting("confirmed_reading_source", "payload_json");

            repository.applyConfirmedReadingSource(SCHEMA, 5L, 2, "{\"k\":1}");

            assertThat(allUpdateSql()).hasSize(2);
            assertThat(allUpdateSql().get(1)).contains("rollover_resolution");
        }

        @Test
        void applyConfirmedReadingSourceSwallowsAuditJsonFailure() {
            onColumnsExisting("confirmed_reading_source", "payload_json");
            Mockito.when(jdbcTemplate.update(ArgumentMatchers.contains("rollover_resolution"),
                            ArgumentMatchers.any(Object[].class)))
                    .thenThrow(new QueryTimeoutException("statement timeout"));

            // A malformed or slow audit write must never fail an otherwise successful submission.
            repository.applyConfirmedReadingSource(SCHEMA, 5L, 2, "{\"k\":1}");
        }
    }

    @Nested
    @DisplayName("scheme id mismatch reconciliation")
    class SchemeIdMismatch {

        @Test
        void isNoOpWhenOnlyOneSubmittedIdIsPresent() {
            repository.recordSchemeIdMismatchIfAny(SCHEMA, 5L, "S-1", null);
            repository.recordSchemeIdMismatchIfAny(SCHEMA, 5L, null, "C-1");
            repository.recordSchemeIdMismatchIfAny(SCHEMA, 5L, "  ", "C-1");

            Mockito.verify(jdbcTemplate, Mockito.never())
                    .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(Object[].class));
        }

        @Test
        void isNoOpWhenSchemeIdIsNull() {
            repository.recordSchemeIdMismatchIfAny(SCHEMA, null, "S-1", "C-1");

            Mockito.verify(jdbcTemplate, Mockito.never())
                    .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(Object[].class));
        }

        @Test
        void recordsBothSubmittedIdsAndSkipsAutoProvisionedSchemes() {
            repository.recordSchemeIdMismatchIfAny(SCHEMA, 5L, " S-1 ", " C-1 ");

            assertThat(capturedUpdateSql()).contains("is_auto_provisioned = FALSE");
            assertThat(capturedUpdateArgs())
                    .containsExactly("S-1", "S-1", "C-1", "C-1", 5L, "S-1", "S-1", "C-1", "C-1");
        }

        @Test
        void swallowsDatabaseFailureSoIngestionIsNeverBroken() {
            Mockito.when(jdbcTemplate.update(ArgumentMatchers.anyString(), ArgumentMatchers.any(Object[].class)))
                    .thenThrow(new QueryTimeoutException("statement timeout"));

            repository.recordSchemeIdMismatchIfAny(SCHEMA, 5L, "S-1", "C-1");
        }
    }

    @Nested
    @DisplayName("persistFlowReadingWithTracking")
    class PersistWithTracking {

        @Test
        void insertsNewRowWhenNoPlaceholderExists() {
            onColumnExists(true);
            onQuery("INSERT INTO", row("id", 601L, "updated_at", UPDATED_AT));

            Long id = repository.persistFlowReadingWithTracking(SCHEMA, null, 7L, 2L, READING_AT,
                    new BigDecimal("10"), new BigDecimal("11"), "corr-1", "img", "reason",
                    3, "S-1", "C-1", "hash");

            assertThat(id).isEqualTo(601L);
            assertThat(allUpdateSql()).anySatisfy(sql -> assertThat(sql).contains("ingestion_source"));
        }

        @Test
        void updatesPlaceholderRowInPlaceWhenReadingIdSupplied() {
            onColumnExists(true);

            Long id = repository.persistFlowReadingWithTracking(SCHEMA, 42L, 7L, 2L, READING_AT,
                    new BigDecimal("10"), new BigDecimal("11"), "corr-1", "img", "reason",
                    3, "S-1", "C-1", "hash");

            assertThat(id).isEqualTo(42L);
            Mockito.verify(jdbcTemplate, Mockito.never())
                    .queryForObject(ArgumentMatchers.contains("INSERT INTO"),
                            ArgumentMatchers.any(org.springframework.jdbc.core.RowMapper.class),
                            ArgumentMatchers.any(Object[].class));
        }

        @Test
        void writesTheConfirmedReadingSourceAlongsideTheInsert() {
            // READING-PROVENANCE: the EXTERNALLY_ASSERTED marker is committed with the row, not after it.
            onColumnExists(true);
            onQuery("INSERT INTO", row("id", 602L, "updated_at", UPDATED_AT));

            repository.persistFlowReadingWithTracking(SCHEMA, null, 7L, 2L, READING_AT,
                    new BigDecimal("10"), new BigDecimal("11"), "corr-1", null, "img", "reason",
                    0, null, null, null, 3);

            assertThat(allUpdateSql()).anySatisfy(sql -> assertThat(sql).contains("confirmed_reading_source"));
        }

        @Test
        void returnsTheVersionOfTheInsertWithItsChannelAndUnit() {
            onColumnExists(true);
            onQuery("INSERT INTO", row("id", 606L, "updated_at", UPDATED_AT));

            FlowReadingVersion version = repository.persistFlowReadingWithTracking(SCHEMA, null, 7L, 2L,
                    READING_AT, BigDecimal.ZERO, new BigDecimal("11"), "corr-1", null, "", null,
                    0, null, null, null, 3, null, ReadingChannel.BFM, "m3", ReportingChannel.WHATSAPP);

            assertThat(version).isEqualTo(new FlowReadingVersion(606L, UPDATED_AT));
            assertThat(capturedReturningRowArgs()).containsSequence(1, "m3");
        }

        @Test
        void skipsTheIngestionTrackingUpdateWhenThereIsNothingToTrack() {
            onColumnExists(true);
            onQuery("INSERT INTO", row("id", 603L, "updated_at", UPDATED_AT));

            repository.persistFlowReadingWithTracking(SCHEMA, null, 7L, 2L, READING_AT,
                    new BigDecimal("10"), new BigDecimal("11"), "corr-1", null, "img", "reason",
                    0, null, null, null, 3);

            assertThat(allUpdateSql()).noneSatisfy(sql -> assertThat(sql).contains("ingestion_source"));
        }
    }

    @Nested
    @DisplayName("quarantine marker (SUPPLY-PLAUSIBILITY)")
    class QuarantineMarker {

        @Test
        void applyQuarantineReasonIsNoOpOnPreMigrationSchema() {
            onColumnExists(false);

            repository.applyQuarantineReason(SCHEMA, 5L, 1);

            Mockito.verify(jdbcTemplate, Mockito.never())
                    .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(Object[].class));
        }

        @Test
        void applyQuarantineReasonIsNoOpForNullReadingId() {
            onColumnExists(true);

            repository.applyQuarantineReason(SCHEMA, null, 1);

            Mockito.verify(jdbcTemplate, Mockito.never())
                    .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(Object[].class));
        }

        @Test
        void applyQuarantineReasonWritesTheMarker() {
            onColumnsExisting("quarantine_reason");

            repository.applyQuarantineReason(SCHEMA, 5L, 1);

            assertThat(capturedUpdateSql()).contains("quarantine_reason");
            assertThat(capturedUpdateArgs()).containsExactly(1, 5L);
        }

        @Test
        void applyQuarantineReasonClearsTheMarkerOnRelease() {
            onColumnsExisting("quarantine_reason");

            repository.applyQuarantineReason(SCHEMA, 5L, 0);

            assertThat(capturedUpdateArgs()).containsExactly(0, 5L);
        }

        @Test
        void persistFlowReadingWithTrackingCommitsTheMarkerWithTheRow() {
            // The marker is what stops the row becoming a later baseline, so it must land with the
            // insert rather than in a separate write that could fail on its own.
            onColumnExists(true);
            onQuery("INSERT INTO", row("id", 604L, "updated_at", UPDATED_AT));

            repository.persistFlowReadingWithTracking(SCHEMA, null, 7L, 2L, READING_AT,
                    new BigDecimal("10"), new BigDecimal("11"), "corr-1", null, "img", "reason",
                    0, null, null, null, 3, 1);

            assertThat(allUpdateSql()).anySatisfy(sql -> assertThat(sql).contains("quarantine_reason"));
        }

        @Test
        void persistFlowReadingWithTrackingLeavesTheColumnAtItsDefaultWhenNoReasonGiven() {
            onColumnExists(true);
            onQuery("INSERT INTO", row("id", 605L, "updated_at", UPDATED_AT));

            repository.persistFlowReadingWithTracking(SCHEMA, null, 7L, 2L, READING_AT,
                    new BigDecimal("10"), new BigDecimal("11"), "corr-1", null, "img", "reason",
                    0, null, null, null, 3, null);

            assertThat(allUpdateSql()).noneSatisfy(sql -> assertThat(sql).contains("quarantine_reason"));
        }
    }

    @Nested
    @DisplayName("pending meter-change and issue-report records")
    class PendingRecords {

        @Test
        void findLatestPendingMeterChangeRecordMapsProjection() {
            onQuery("meter_change_reason IS NOT NULL", row(
                    "id", 5L, "correlation_id", "meter-change-1",
                    "created_by", 2L, "extracted_reading", BigDecimal.ZERO,
                    "reading_date", LocalDate.of(2026, 3, 1)));

            assertThat(repository.findLatestPendingMeterChangeRecord(SCHEMA, 7L, 2L))
                    .hasValueSatisfying(r -> {
                        assertThat(r.correlationId()).isEqualTo("meter-change-1");
                        assertThat(r.readingDate()).isEqualTo(LocalDate.of(2026, 3, 1));
                    });
        }

        @Test
        void findLatestPendingIssueReportRecordMapsProjection() {
            onQuery("issue_report_reason IS NOT NULL", row(
                    "id", 6L, "correlation_id", "issue-report-1", "created_by", 2L));

            assertThat(repository.findLatestPendingIssueReportRecord(SCHEMA, 7L, 2L, LocalDate.of(2026, 3, 1)))
                    .hasValueSatisfying(r -> assertThat(r.id()).isEqualTo(6L));
        }

        @Test
        void findPendingMeterChangeRecordByCorrelationMapsProjection() {
            onQuery("correlation_id = ?", row(
                    "id", 7L, "correlation_id", "meter-change-2",
                    "created_by", 2L, "extracted_reading", BigDecimal.ZERO,
                    "reading_date", LocalDate.of(2026, 3, 1)));

            assertThat(repository.findPendingMeterChangeRecordByCorrelation(
                    SCHEMA, 7L, 2L, "meter-change-2"))
                    .hasValueSatisfying(r -> assertThat(r.readingDate()).isEqualTo(LocalDate.of(2026, 3, 1)));
        }

        @Test
        void upsertPendingMeterChangeRecordUpdatesExistingAndKeepsCorrelationId() {
            onQuery("meter_change_reason IS NOT NULL", row(
                    "id", 5L, "correlation_id", "meter-change-1",
                    "created_by", 2L, "extracted_reading", BigDecimal.ZERO));

            String correlationId = repository.upsertPendingMeterChangeRecord(
                    SCHEMA, 7L, 2L, READING_AT, "Meter replaced", ReportingChannel.WHATSAPP);

            assertThat(correlationId).isEqualTo("meter-change-1");
            // The update, plus the cleanup that soft-deletes any other pending rows.
            assertThat(allUpdateSql()).hasSize(2);
            assertThat(allUpdateSql().get(1)).contains("deleted_at = NOW()");
        }

        @Test
        void supersededMeterChangeRowsAreSoftDeletedWithoutAnAdminDeleter() {
            // flow_reading_table.deleted_by references tenant_admin_user_master_table, but the chatbot
            // acts as a pump operator (a user_table id). Writing the operator's id there failed the
            // foreign key, so every second no-reading report of the day was answered "could not be
            // saved". The operator is still recorded, in updated_by.
            onQuery("meter_change_reason IS NOT NULL", row(
                    "id", 5L, "correlation_id", "meter-change-1",
                    "created_by", 2L, "extracted_reading", BigDecimal.ZERO));

            repository.upsertPendingMeterChangeRecord(SCHEMA, 7L, 2L, READING_AT, "Meter replaced", ReportingChannel.WHATSAPP);

            String cleanup = allUpdateSql().get(1);
            assertThat(cleanup).contains("deleted_at = NOW()").contains("updated_by = ?");
            assertThat(cleanup).doesNotContain("deleted_by");
        }

        @Test
        void upsertPendingMeterChangeRecordCreatesNewRecordWithGeneratedCorrelationId() {
            onScalar("INSERT INTO", Number.class, 610L);

            String correlationId = repository.upsertPendingMeterChangeRecord(
                    SCHEMA, 7L, 2L, READING_AT, "Meter replaced", ReportingChannel.WHATSAPP);

            assertThat(correlationId).startsWith("meter-change-");
        }

        @Test
        void upsertPendingIssueReportRecordUpdatesExisting() {
            onQuery("issue_report_reason IS NOT NULL", row(
                    "id", 6L, "correlation_id", "issue-report-1", "created_by", 2L));

            String correlationId = repository.upsertPendingIssueReportRecord(
                    SCHEMA, 7L, 2L, READING_AT, "No water", ReportingChannel.WHATSAPP);

            assertThat(correlationId).isEqualTo("issue-report-1");
            assertThat(capturedUpdateSql()).contains("issue_report_reason = ?");
        }

        @Test
        void upsertPendingIssueReportRecordCreatesNewRecord() {
            onScalar("INSERT INTO", Number.class, 611L);

            assertThat(repository.upsertPendingIssueReportRecord(
                    SCHEMA, 7L, 2L, READING_AT, "No water", ReportingChannel.WHATSAPP)).startsWith("issue-report-");
        }

        @Test
        void updatePendingMeterChangeReadingWritesPayloadJsonWhenAvailable() {
            onColumnsExisting("payload_json");

            repository.updatePendingMeterChangeReading(SCHEMA, 5L, new BigDecimal("99"), 2L);

            assertThat(capturedUpdateSql()).contains("payload_json");
            assertThat(capturedUpdateArgs()).hasSize(6);
        }

        @Test
        void updatePendingMeterChangeReadingOmitsPayloadJsonOnLegacySchema() {
            onColumnExists(false);

            repository.updatePendingMeterChangeReading(SCHEMA, 5L, new BigDecimal("99"), 2L);

            assertThat(capturedUpdateSql()).doesNotContain("payload_json");
            assertThat(capturedUpdateArgs()).hasSize(4);
        }

        @Test
        void updateMeterChangeReasonWritesReasonAndAuditColumns() {
            repository.updateMeterChangeReason(SCHEMA, 5L, "Meter replaced", 2L);

            assertThat(capturedUpdateSql()).contains("meter_change_reason = ?");
            assertThat(capturedUpdateArgs()).containsExactly("Meter replaced", 2L, 5L);
        }
    }

    @Nested
    @DisplayName("issue report records")
    class IssueReportRecords {

        @Test
        void createIssueReportRecordUpdatesSameDayRowWhenPresent() {
            onQuery("SELECT id", row("id", 700L));

            assertThat(repository.createIssueReportRecord(
                    SCHEMA, 7L, 2L, READING_AT, "corr", "No water", ReportingChannel.WHATSAPP)).isEqualTo(700L);
            assertThat(capturedUpdateSql()).contains("issue_report_reason = ?");
        }

        @Test
        void createIssueReportRecordInsertsWhenNoSameDayRow() {
            onScalar("INSERT INTO", Number.class, 701L);

            assertThat(repository.createIssueReportRecord(
                    SCHEMA, 7L, 2L, READING_AT, "corr", "No water", ReportingChannel.WHATSAPP)).isEqualTo(701L);
        }

        @Test
        void createMeterChangeReasonRecordInsertsWithPayloadJsonWhenAvailable() {
            onColumnsExisting("payload_json");
            onScalar("INSERT INTO", Number.class, 702L);

            assertThat(repository.createMeterChangeReasonRecord(
                    SCHEMA, 7L, 2L, READING_AT, "corr", "Meter replaced", ReportingChannel.WHATSAPP)).isEqualTo(702L);
            assertThat(capturedInsertSql()).contains("payload_json");
        }

        @Test
        void createMeterChangeReasonRecordInsertsWithoutPayloadJsonOnLegacySchema() {
            onColumnExists(false);
            onScalar("INSERT INTO", Number.class, 703L);

            repository.createMeterChangeReasonRecord(SCHEMA, 7L, 2L, READING_AT, "corr", "Meter replaced", ReportingChannel.WHATSAPP);

            assertThat(capturedInsertSql()).doesNotContain("payload_json").doesNotContain("reported_via_id");
        }

        @Test
        void createMeterChangeReasonRecordWritesHowItWasReported() {
            onColumnExists(true);
            onScalar("INSERT INTO", Number.class, 704L);

            repository.createMeterChangeReasonRecord(SCHEMA, 7L, 2L, READING_AT, "corr", "Meter replaced", ReportingChannel.WHATSAPP);

            assertThat(capturedInsertSql()).contains("image_url, reported_via_id, created_by");
            assertThat(capturedInsertArgs()).containsSequence("corr", "Meter replaced", null, 6, 2L, 2L);
        }

        @Test
        void createIssueReportRecordWritesHowANewRowWasReported() {
            onColumnExists(true);
            onScalar("INSERT INTO", Number.class, 705L);

            repository.createIssueReportRecord(SCHEMA, 7L, 2L, READING_AT, "corr", "No water", ReportingChannel.WHATSAPP);

            assertThat(capturedInsertArgs()).containsSequence("corr", null, "No water", 6, 2L, 2L);
        }

        /** The reason is added to a row that may hold a reading, which keeps how that was reported. */
        @Test
        void createIssueReportRecordLeavesHowAnExistingRowWasReported() {
            onColumnExists(true);
            onQuery("SELECT id", row("id", 700L));

            repository.createIssueReportRecord(SCHEMA, 7L, 2L, READING_AT, "corr", "No water", ReportingChannel.WHATSAPP);

            assertThat(capturedUpdateSql()).doesNotContain("reported_via_id");
        }
    }

    @Nested
    @DisplayName("scheme selection records")
    class SchemeSelection {

        @Test
        void findLatestPendingSchemeSelectionForDateMapsProjection() {
            onQuery("correlation_id LIKE ?", row(
                    "id", 5L, "scheme_id", 7L, "correlation_id", "scheme-selection-abc"));

            assertThat(repository.findLatestPendingSchemeSelectionForDate(
                    SCHEMA, 2L, LocalDate.of(2026, 3, 1)))
                    .hasValueSatisfying(r -> assertThat(r.schemeId()).isEqualTo(7L));
        }

        @Test
        void upsertPendingSchemeSelectionUpdatesExistingRecord() {
            onQuery("correlation_id LIKE ?", row(
                    "id", 5L, "scheme_id", 7L, "correlation_id", "scheme-selection-abc"));

            assertThat(repository.upsertPendingSchemeSelectionRecord(SCHEMA, 9L, 2L, READING_AT, ReportingChannel.WHATSAPP))
                    .isEqualTo("scheme-selection-abc");
            assertThat(capturedUpdateSql()).contains("scheme_id = ?");
        }

        @Test
        void upsertPendingSchemeSelectionCreatesZeroValuedPlaceholderReading() {
            onQuery("INSERT INTO", row("id", 800L, "updated_at", UPDATED_AT));

            String correlationId =
                    repository.upsertPendingSchemeSelectionRecord(SCHEMA, 9L, 2L, READING_AT, ReportingChannel.WHATSAPP);

            assertThat(correlationId).startsWith("scheme-selection-");
            assertThat(capturedReturningRowArgs()).contains(BigDecimal.ZERO);
        }
    }

    @Nested
    @DisplayName("reading value updates")
    class ReadingUpdates {

        @Test
        void updateFlowReadingChannelIsNoOpForNullReadingId() {
            repository.updateFlowReadingChannel(SCHEMA, null, ReadingChannel.BFM);

            Mockito.verify(jdbcTemplate, Mockito.never())
                    .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(Object[].class));
        }

        @Test
        void updateFlowReadingChannelWritesTheChannelId() {
            repository.updateFlowReadingChannel(SCHEMA, 5L, ReadingChannel.ELM);

            assertThat(capturedUpdateSql()).contains("SET channel_id = ?");
            assertThat(capturedUpdateArgs()).containsExactly(2, 5L);
        }

        @Test
        void touchLatestAnomalyByTypeForTodayReturnsAffectedRowCount() {
            Mockito.when(jdbcTemplate.update(ArgumentMatchers.contains("anomaly_table"),
                    ArgumentMatchers.any(Object[].class))).thenReturn(1);

            assertThat(repository.touchLatestAnomalyByTypeForToday(SCHEMA, 1L, 2L, 3)).isEqualTo(1);
        }

        private TenantAnomalyRecord.TenantAnomalyRecordBuilder anomaly() {
            return TenantAnomalyRecord.builder().userId(1L).schemeId(2L).type(3).status(0);
        }

        @Test
        void createTenantAnomalyRecordWritesBothReasonAndDetailWhenAvailable() {
            onColumnsExisting("detail", "reason");

            repository.createTenantAnomalyRecord(SCHEMA, anomaly().reason("Rollover").build());

            assertThat(capturedUpdateSql()).contains("reason, detail");
            assertThat(capturedUpdateArgs()).containsExactly(1L, 2L, 3, 0, "Rollover", "Rollover");
        }

        @Test
        void createTenantAnomalyRecordWritesDetailOnlyWhenReasonColumnAbsent() {
            onColumnsExisting("detail");

            repository.createTenantAnomalyRecord(SCHEMA, anomaly().reason("Rollover").build());

            assertThat(capturedUpdateSql()).contains("detail").doesNotContain("reason");
            assertThat(capturedUpdateArgs()).containsExactly(1L, 2L, 3, 0, "Rollover");
        }

        @Test
        void createTenantAnomalyRecordFallsBackToTheIdentifyingColumnsOnly() {
            onColumnExists(false);

            repository.createTenantAnomalyRecord(SCHEMA, anomaly().reason("Rollover").build());

            assertThat(capturedUpdateSql()).contains("user_id, scheme_id, type, status");
            assertThat(capturedUpdateArgs()).containsExactly(1L, 2L, 3, 0);
        }

        /**
         * The regression this method was changed for: the structured columns were dropped on the way
         * to the tenant schema while the Kafka event carried them, so the two anomaly stores
         * disagreed about what value had been refused.
         */
        @Test
        void createTenantAnomalyRecordWritesTheStructuredColumns() {
            onColumnExists(true);

            repository.createTenantAnomalyRecord(SCHEMA, anomaly()
                    .reason("Correction rejected.")
                    .overriddenReading(new BigDecimal("1100"))
                    .previousReading(new BigDecimal("900"))
                    .previousReadingDate(READING_AT)
                    .aiReading(new BigDecimal("310.7"))
                    .aiConfidencePercentage(new BigDecimal("82"))
                    .retries(2)
                    .consecutiveDaysOverridden(5)
                    .build());

            assertThat(capturedUpdateSql())
                    .contains("overridden_reading")
                    .contains("previous_reading")
                    .contains("previous_reading_date")
                    .contains("ai_reading")
                    .contains("ai_confidence_percentage")
                    .contains("retries")
                    .contains("consecutive_days_overridden");
            assertThat(capturedUpdateArgs()).contains(new BigDecimal("1100"), new BigDecimal("900"), READING_AT);
        }

        /**
         * An unsupplied value is left out of the column list rather than written as NULL, so the
         * table's {@code DEFAULT 0} still applies to the counters.
         */
        @Test
        void createTenantAnomalyRecordOmitsUnsuppliedColumns() {
            onColumnExists(true);

            repository.createTenantAnomalyRecord(SCHEMA, anomaly().reason("No submission.").build());

            assertThat(capturedUpdateSql())
                    .doesNotContain("overridden_reading")
                    .doesNotContain("previous_reading")
                    .doesNotContain("retries");
            assertThat(capturedUpdateArgs()).containsExactly(1L, 2L, 3, 0, "No submission.", "No submission.");
        }

        @Test
        void createTenantAnomalyRecordRejectsAMissingNotNullField() {
            assertThatThrownBy(() -> TenantAnomalyRecord.builder().schemeId(2L).type(3).status(0).build())
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("userId");
        }
    }
}
