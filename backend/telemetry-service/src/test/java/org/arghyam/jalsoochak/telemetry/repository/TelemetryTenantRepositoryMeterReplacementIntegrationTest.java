package org.arghyam.jalsoochak.telemetry.repository;

import org.arghyam.jalsoochak.telemetry.channel.ReadingChannel;
import org.arghyam.jalsoochak.telemetry.service.PiiEncryptionService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link TelemetryTenantRepository#existsMeterReplacementAfter} against a real PostgreSQL instance:
 * whether a reading's baseline is the old meter's, because the meter was replaced after it.
 */
@Testcontainers
class TelemetryTenantRepositoryMeterReplacementIntegrationTest {

    private static final String SCHEMA = "tenant_as";
    private static final long SCHEME = 1L;
    private static final long OTHER_SCHEME = 2L;
    private static final long OPERATOR = 9L;
    private static final String METER_REPLACED = "METER_REPLACED";
    private static final LocalDate DAY = LocalDate.of(2026, 11, 20);
    private static final LocalDateTime BASELINE_AT = DAY.minusDays(1).atTime(7, 0);

    @Container
    static final PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withInitScript("sql/test-schema.sql");

    private static JdbcTemplate jdbcTemplate;

    private TelemetryTenantRepository repository;

    @BeforeAll
    static void connect() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        dataSource.setDriverClassName("org.postgresql.Driver");
        jdbcTemplate = new JdbcTemplate(dataSource);
    }

    @BeforeEach
    void clean() {
        jdbcTemplate.execute("DELETE FROM " + SCHEMA + ".flow_reading_table");
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        repository = new TelemetryTenantRepository(jdbcTemplate, new PiiEncryptionService(key, key));
        repository.invalidateMetadataCaches();
    }

    private void insert(long scheme, LocalDateTime at, ReadingChannel channel, String reason, boolean deleted) {
        jdbcTemplate.update("INSERT INTO " + SCHEMA + ".flow_reading_table "
                        + "(scheme_id, reading_at, reading_date, extracted_reading, confirmed_reading, "
                        + " correlation_id, channel_id, meter_change_reason, created_by, deleted_at) "
                        + "VALUES (?, ?, ?, 0, ?, 'corr-1', ?, ?, ?, ?)",
                scheme, at, at.toLocalDate(), new BigDecimal("5"), channel == null ? null : channel.getCode(),
                reason, OPERATOR, deleted ? at : null);
    }

    private void replacement(LocalDateTime at) {
        insert(SCHEME, at, ReadingChannel.BFM, METER_REPLACED, false);
    }

    private boolean exists(ReadingChannel channel, LocalDateTime after) {
        return repository.existsMeterReplacementAfter(SCHEMA, SCHEME, channel, after, DAY);
    }

    @Test
    @DisplayName("a replacement after the baseline, up to the end of the reading's day, counts")
    void replacementBetweenBaselineAndEndOfDay_counts() {
        replacement(DAY.atTime(23, 59));

        assertThat(exists(ReadingChannel.BFM, BASELINE_AT)).isTrue();
    }

    @Test
    @DisplayName("a replacement after the baseline and before the reading's day counts")
    void replacementBeforeTheDay_counts() {
        replacement(BASELINE_AT.plusHours(8));

        assertThat(exists(ReadingChannel.BFM, BASELINE_AT)).isTrue();
    }

    @Test
    @DisplayName("the replacement reading that is the baseline itself doesn't count")
    void replacementThatIsTheBaseline_doesNotCount() {
        replacement(BASELINE_AT);

        assertThat(exists(ReadingChannel.BFM, BASELINE_AT)).isFalse();
    }

    @Test
    @DisplayName("a replacement after the reading's day doesn't count")
    void replacementAfterTheDay_doesNotCount() {
        replacement(DAY.plusDays(1).atStartOfDay());

        assertThat(exists(ReadingChannel.BFM, BASELINE_AT)).isFalse();
    }

    @Test
    @DisplayName("only the same channel counts, a row with no channel being a legacy BFM one")
    void onlyTheSameChannel_counts() {
        insert(SCHEME, DAY.atTime(9, 0), ReadingChannel.ELM, METER_REPLACED, false);

        assertThat(exists(ReadingChannel.BFM, BASELINE_AT)).isFalse();
        assertThat(exists(ReadingChannel.ELM, BASELINE_AT)).isTrue();

        insert(SCHEME, DAY.atTime(10, 0), null, METER_REPLACED, false);

        assertThat(exists(ReadingChannel.BFM, BASELINE_AT)).isTrue();
    }

    @Test
    @DisplayName("another scheme, another meter-change reason or a deleted row doesn't count")
    void otherRows_doNotCount() {
        insert(OTHER_SCHEME, DAY.atTime(9, 0), ReadingChannel.BFM, METER_REPLACED, false);
        insert(SCHEME, DAY.atTime(9, 0), ReadingChannel.BFM, "Meter faulty", false);
        insert(SCHEME, DAY.atTime(10, 0), ReadingChannel.BFM, METER_REPLACED, true);

        assertThat(exists(ReadingChannel.BFM, BASELINE_AT)).isFalse();
    }

    @Test
    @DisplayName("with no lower bound, any replacement up to the end of the day counts")
    void noLowerBound_countsAnyEarlierReplacement() {
        replacement(DAY.minusDays(30).atTime(9, 0));

        assertThat(exists(ReadingChannel.BFM, null)).isTrue();
    }
}
