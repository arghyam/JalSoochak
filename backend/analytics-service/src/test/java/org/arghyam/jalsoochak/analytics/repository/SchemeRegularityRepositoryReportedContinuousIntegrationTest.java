package org.arghyam.jalsoochak.analytics.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.LocalDate;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * REPORTED-METRIC: validates the reported-days continuous SQL against a real Postgres for ALL THREE
 * scopes — LGD, department and user — which now share one "reported day" definition. A scheme is
 * continuous when it reported on AT LEAST ONE day in the range (reported_days &gt;= 1). Exercises the
 * three UNION branches (readings / image-reject and quarantined-submission anomalies / submission_attempt)
 * each in isolation, the IST day-boundary shift, lever A (any reading — even a 0-supply reading — counts
 * as reported), that a refused correction is not a reported day, a scheme with no events (not continuous),
 * that the count (list=false) agrees with the list (list=true), and that LGD / department / user scopes
 * return the same schemes.
 */
@JdbcTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration(FlywayAutoConfiguration.class)
@Import(SchemeRegularityRepository.class)
class SchemeRegularityRepositoryReportedContinuousIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("postgis/postgis:16-3.4").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("analytics_reported_continuous_test")
            .withUsername("postgres")
            .withPassword("postgres");

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
        registry.add("spring.flyway.schemas", () -> "analytics_schema");
        // Aggregation-focused IT: disable the dashboard work_status filter so seeded schemes
        // (which do not all carry the handed-over work_status) are included. Filter behaviour is
        // covered separately by SchemeRegularityRepositoryWorkStatusFilterIntegrationTest.
        registry.add("analytics.dashboard.included-work-statuses", () -> "");
    }

    @org.springframework.beans.factory.annotation.Autowired
    private JdbcTemplate jdbcTemplate;
    @org.springframework.beans.factory.annotation.Autowired
    private SchemeRegularityRepository repository;

    private static final int TENANT = 1;
    private static final int LGD = 100;                 // level 1
    private static final int DEPARTMENT = 1;            // level 1 (schemes carry level_1_dept_id = 1)
    private static final int USER = 11;
    private static final LocalDate D1 = LocalDate.of(2026, 1, 1);
    private static final LocalDate D3 = LocalDate.of(2026, 1, 3);

    /** The anomaly reasons telemetry-service writes (AnomalyConstants.REASON_IMPLAUSIBLE_SUPPLY_*). */
    private static final String QUARANTINED_SUBMISSION =
            "Submitted reading implies an implausible daily water supply for this scheme.";
    private static final String CORRECTION_REFUSED_OVER_PUBLISHED =
            "Correction rejected: implies an implausible daily water supply. The published reading is unchanged.";
    private static final String CORRECTION_REFUSED_OVER_QUARANTINED =
            "Correction rejected: implies an implausible daily water supply. The reading remains quarantined.";
    /** AnomalyConstants.REASON_READING_LESS_THAN_PREVIOUS*. */
    private static final String BELOW_PREVIOUS_SUBMISSION =
            "Submitted reading is less than previous confirmed reading.";
    private static final String BELOW_PREVIOUS_CORRECTION_REFUSED =
            "Correction rejected: less than previous confirmed reading. The stored reading is unchanged.";

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("""
                TRUNCATE TABLE
                    analytics_schema.submission_attempt_table,
                    analytics_schema.fact_anomaly_table,
                    analytics_schema.fact_meter_reading_table,
                    analytics_schema.dim_user_scheme_mapping_table,
                    analytics_schema.dim_user_table,
                    analytics_schema.dim_scheme_table,
                    analytics_schema.dim_department_location_table,
                    analytics_schema.dim_lgd_location_table,
                    analytics_schema.dim_tenant_table
                RESTART IDENTITY CASCADE
                """);
        seedTenantAndLgd();
        seedDepartment();
        seedSchemes(10, 20, 30, 40, 50, 60, 70, 80, 90, 100);
        seedUserAndMappings(10, 20, 30, 40, 50, 60, 70, 80, 90, 100);

        // New definition: continuous = reported on AT LEAST ONE day in the range. Each scheme qualifies
        // (or not) via exactly one lever so the branches stay independently covered.
        // Scheme 10: one supplied reading (branch A) -> continuous
        reading(10, D1, 5);
        // Scheme 20: ONLY a duplicate-image reject at 2026-01-02 20:00 UTC -> + 5:30 = 2026-01-03 01:30 -> day 3
        // (branch B + IST boundary; created_at is plain TIMESTAMP holding UTC after V41, so +5:30 is
        // session-independent). No reading row, so it can only be continuous via lever B.
        anomaly(20, "DUPLICATE_IMAGE_SUBMISSION", "2026-01-02 20:00:00");
        // Scheme 30: ONLY a submission_attempt on day 3 (branch C), no reading row -> continuous via lever C
        submissionAttempt(30, "2026-01-03 06:00:00");
        // Scheme 40: no events at all -> reported 0 -> NOT continuous
        // Scheme 50: ONLY a 0-supply reading (branch A "any reading") -> continuous: reported even without supply
        reading(50, D1, 0);
        // Scheme 60: ONLY a reading quarantined as an implausible supply (branch B). Telemetry stored it but
        // never published it, so there is no reading row -> continuous via lever B
        anomaly(60, "IMPLAUSIBLE_WATER_SUPPLY", QUARANTINED_SUBMISSION, "2026-01-02 06:00:00");
        // Schemes 70 and 80: ONLY a refused correction, of the same anomaly type. A correction is not a
        // submission -> NOT continuous
        anomaly(70, "IMPLAUSIBLE_WATER_SUPPLY", CORRECTION_REFUSED_OVER_PUBLISHED, "2026-01-02 06:00:00");
        anomaly(80, "IMPLAUSIBLE_WATER_SUPPLY", CORRECTION_REFUSED_OVER_QUARANTINED, "2026-01-02 06:00:00");
        // Scheme 90: ONLY a submission refused as below the previous reading -> continuous via lever B.
        // Scheme 100: ONLY a correction refused for the same reason -> NOT continuous
        anomaly(90, "READING_LESS_THAN_PREVIOUS", BELOW_PREVIOUS_SUBMISSION, "2026-01-02 06:00:00");
        anomaly(100, "READING_LESS_THAN_PREVIOUS", BELOW_PREVIOUS_CORRECTION_REFUSED, "2026-01-02 06:00:00");
    }

    @Test
    void reportedContinuousCount_countsReadingsAndRejectsAndAttempts_atLeastOneDay() {
        long count = repository.getContinuousSchemeCountByLgd(TENANT, LGD, D1, D3);
        // 10 (reading), 20 (reject on IST day 3), 30 (attempt day 3), 50 (0-supply reading still reports),
        // 60 (quarantined reading), 90 (refused submission) => 6. 40 (no reported days) and 70, 80, 100
        // (refused corrections) are excluded.
        assertThat(count).isEqualTo(6L);
    }

    @Test
    void listMatchesCount_sameReportedContinuitySchemes() {
        List<SchemeRegularityRepository.ContinuousSchemeRow> rows =
                repository.getContinuousSchemesByLgd(TENANT, LGD, D1, D3, 100, 0);
        List<Integer> ids = rows.stream()
                .map(SchemeRegularityRepository.ContinuousSchemeRow::schemeId)
                .collect(Collectors.toList());
        assertThat(ids).containsExactlyInAnyOrder(10, 20, 30, 50, 60, 90);
    }

    @Test
    void reportedContinuousCount_byDepartment_matchesLgdDefinition() {
        // Department scope now uses the same reported_events levers A/B/C as LGD -> same 6 schemes.
        long count = repository.getContinuousSchemeCountByDepartment(TENANT, DEPARTMENT, D1, D3);
        assertThat(count).isEqualTo(6L);
    }

    @Test
    void listMatchesCount_byDepartment_sameReportedContinuitySchemes() {
        List<Integer> ids = repository.getContinuousSchemesByDepartment(TENANT, DEPARTMENT, D1, D3, 100, 0)
                .stream()
                .map(SchemeRegularityRepository.ContinuousSchemeRow::schemeId)
                .collect(Collectors.toList());
        assertThat(ids).containsExactlyInAnyOrder(10, 20, 30, 50, 60, 90);
    }

    @Test
    void reportedContinuousCount_byUser_matchesLgdDefinition() {
        // User scope now uses the same reported_events levers A/B/C as LGD -> same 6 schemes.
        long count = repository.getContinuousSchemeCountByUserSchemes(TENANT, USER, D1, D3);
        assertThat(count).isEqualTo(6L);
    }

    @Test
    void listMatchesCount_byUser_sameReportedContinuitySchemes() {
        List<Integer> ids = repository.getContinuousSchemesByUserSchemes(TENANT, USER, D1, D3, 100, 0)
                .stream()
                .map(SchemeRegularityRepository.ContinuousSchemeRow::schemeId)
                .collect(Collectors.toList());
        assertThat(ids).containsExactlyInAnyOrder(10, 20, 30, 50, 60, 90);
    }

    // ---- seed helpers ----

    private void seedTenantAndLgd() {
        jdbcTemplate.update("""
                INSERT INTO analytics_schema.dim_tenant_table
                (tenant_id, state_code, title, country_code, status, required_lpcd, person_count_per_household,
                 over_supply_range_percentage, under_supply_range_percentage, created_at, updated_at)
                VALUES (?, 't1', 'Tenant 1', 'IN', 1, 1, 1, 0, 0, NOW(), NOW())
                """, TENANT);
        jdbcTemplate.update("""
                INSERT INTO analytics_schema.dim_lgd_location_table
                (lgd_id, tenant_id, lgd_code, lgd_c_name, title, lgd_level,
                 level_1_lgd_id, level_2_lgd_id, level_3_lgd_id, level_4_lgd_id, level_5_lgd_id, level_6_lgd_id,
                 created_at, updated_at)
                VALUES (?, ?, 'L100', 'District', 'District', 1, ?, ?, NULL, NULL, NULL, NULL, NOW(), NOW())
                """, LGD, TENANT, LGD, LGD);
    }

    private void seedDepartment() {
        jdbcTemplate.update("""
                INSERT INTO analytics_schema.dim_department_location_table
                (department_id, tenant_id, department_c_name, title, department_level,
                 level_1_dept_id, level_2_dept_id, level_3_dept_id, level_4_dept_id, level_5_dept_id, level_6_dept_id,
                 created_at, updated_at)
                VALUES (?, ?, 'Dept', 'Dept', 1, ?, NULL, NULL, NULL, NULL, NULL, NOW(), NOW())
                """, DEPARTMENT, TENANT, DEPARTMENT);
    }

    private void seedUserAndMappings(int... schemeIds) {
        jdbcTemplate.update("""
                INSERT INTO analytics_schema.dim_user_table
                (user_id, tenant_id, email, user_type, created_at, updated_at)
                VALUES (?, ?, ?, 1, NOW(), NOW())
                """, USER, TENANT, "user" + USER + "@example.com");
        for (int s : schemeIds) {
            jdbcTemplate.update("""
                    INSERT INTO analytics_schema.dim_user_scheme_mapping_table
                    (uuid, tenant_id, user_id, scheme_id, ai_reading, created_at, updated_at, status)
                    VALUES (gen_random_uuid(), ?, ?, ?, NULL, NOW(), NOW(), 1)
                    """, TENANT, USER, s);
        }
    }

    private void seedSchemes(int... schemeIds) {
        for (int s : schemeIds) {
            jdbcTemplate.update("""
                    INSERT INTO analytics_schema.dim_scheme_table
                    (scheme_id, tenant_id, scheme_name, state_scheme_id, centre_scheme_id, longitude, latitude,
                     parent_lgd_location_id, level_1_lgd_id, level_2_lgd_id, level_3_lgd_id, level_4_lgd_id, level_5_lgd_id, level_6_lgd_id,
                     parent_department_location_id, level_1_dept_id, level_2_dept_id, level_3_dept_id, level_4_dept_id, level_5_dept_id, level_6_dept_id,
                     operating_status, fhtc_count, planned_fhtc, house_hold_count, created_at, updated_at)
                    VALUES
                    (?, ?, ?, ?, ?, 0.0, 0.0, ?, ?, ?, NULL, NULL, NULL, NULL, 1, 1, 1, NULL, NULL, NULL, NULL, 1, 10, 10, 10, NOW(), NOW())
                    """, s, TENANT, "S" + s, 1000 + s, 2000 + s, LGD, LGD, LGD);
        }
    }

    private void reading(int schemeId, LocalDate date, int confirmed) {
        jdbcTemplate.update("""
                INSERT INTO analytics_schema.fact_meter_reading_table
                (tenant_id, scheme_id, user_id, extracted_reading, confirmed_reading, reading_at, reading_date, created_at)
                VALUES (?, ?, 11, ?, ?, ?, ?, NOW())
                """, TENANT, schemeId, confirmed, confirmed, date.atTime(10, 0), date);
    }

    private void anomaly(int schemeId, String type, String createdAtUtc) {
        anomaly(schemeId, type, null, createdAtUtc);
    }

    private void anomaly(int schemeId, String type, String reason, String createdAtUtc) {
        jdbcTemplate.update("""
                INSERT INTO analytics_schema.fact_anomaly_table
                (uuid, type, scheme_id, tenant_id, status, reason, created_at)
                VALUES (?, ?, ?, ?, 1, ?, ?::timestamp)
                """, "u-" + schemeId + "-" + type, type, schemeId, TENANT, reason, createdAtUtc);
    }

    private void submissionAttempt(int schemeId, String attemptedAt) {
        jdbcTemplate.update("""
                INSERT INTO analytics_schema.submission_attempt_table
                (tenant_id, scheme_id, attempted_at)
                VALUES (?, ?, ?::timestamp)
                """, TENANT, schemeId, attemptedAt);
    }
}
