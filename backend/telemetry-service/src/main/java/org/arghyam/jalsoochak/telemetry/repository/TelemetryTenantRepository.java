package org.arghyam.jalsoochak.telemetry.repository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.arghyam.jalsoochak.telemetry.channel.MeterRegister;
import org.arghyam.jalsoochak.telemetry.channel.ReadingChannel;
import org.arghyam.jalsoochak.telemetry.channel.ReadingUnit;
import org.arghyam.jalsoochak.telemetry.channel.ReportingChannel;
import org.arghyam.jalsoochak.telemetry.service.PiiEncryptionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Repository
@RequiredArgsConstructor
public class TelemetryTenantRepository {

    private final JdbcTemplate jdbcTemplate;
    private final PiiEncryptionService piiEncryptionService;
    private static final String SCHEME_SELECTION_CORRELATION_PREFIX = "scheme-selection-";
    private static final String OCR_CORRELATION_COLUMN = "ocr_correlation_id";
    private static final String SUBMITTED_UNIT_COLUMN = "submitted_unit";
    private static final String REPORTED_VIA_COLUMN = "reported_via_id";
    /** The {@code meter_change_reason} the chatbot writes on the first reading of a new meter. */
    private static final String METER_REPLACED_REASON = "METER_REPLACED";
    private static final int OPERATOR_LOOKUP_CACHE_SIZE = 10_000;
    /** Mirrors {@code IngestionSource.NORMAL} — the column default, so it needs no tracking UPDATE. */
    private static final int NORMAL_INGESTION_SOURCE = 0;
    private final Map<String, String> phoneToSchemaCache = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > OPERATOR_LOOKUP_CACHE_SIZE;
                }
            }
    );
    @Value("${telemetry.cache.metadata.enabled:true}")
    private boolean metadataCacheEnabled = true;
    @Value("${telemetry.cache.tenant-schemas-ttl-ms:300000}")
    private long tenantSchemaListCacheTtlMs = 300_000L;
    @Value("${telemetry.cache.column-exists-ttl-ms:600000}")
    private long columnExistsCacheTtlMs = 600_000L;
    private final Object metadataCacheLock = new Object();
    private final Map<String, TimedCacheValue<Boolean>> columnExistsCache = new ConcurrentHashMap<>();
    private volatile List<String> tenantSchemasCache = List.of();
    private volatile long tenantSchemasCacheExpiresAtMs = 0L;

    public boolean existsSchemeById(String schemaName, Long schemeId) {
        validateSchemaName(schemaName);
        String sql = String.format("SELECT EXISTS (SELECT 1 FROM %s.scheme_master_table WHERE id = ?)", schemaName);
        Boolean exists = jdbcTemplate.queryForObject(sql, Boolean.class, schemeId);
        return Boolean.TRUE.equals(exists);
    }

    public Optional<Long> findSchemeIdByStateSchemeId(String schemaName, String stateSchemeId) {
        validateSchemaName(schemaName);
        if (stateSchemeId == null || stateSchemeId.isBlank()) {
            return Optional.empty();
        }
        String sql = String.format("""
                SELECT id
                FROM %s.scheme_master_table
                WHERE state_scheme_id = ?
                  AND deleted_at IS NULL%s
                ORDER BY id
                LIMIT 1
                """, schemaName, realSchemeOnlyFilter(schemaName));
        List<Long> rows = jdbcTemplate.query(sql, (rs, n) -> toLong(rs.getObject("id")), stateSchemeId.trim());
        return rows.stream().findFirst();
    }

    public Optional<Long> findSchemeIdByCentreSchemeId(String schemaName, String centreSchemeId) {
        validateSchemaName(schemaName);
        if (centreSchemeId == null || centreSchemeId.isBlank()) {
            return Optional.empty();
        }
        String sql = String.format("""
                SELECT id
                FROM %s.scheme_master_table
                WHERE centre_scheme_id = ?
                  AND deleted_at IS NULL%s
                ORDER BY id
                LIMIT 1
                """, schemaName, realSchemeOnlyFilter(schemaName));
        List<Long> rows = jdbcTemplate.query(sql, (rs, n) -> toLong(rs.getObject("id")), centreSchemeId.trim());
        return rows.stream().findFirst();
    }

    /**
     * SCHEME-ID-MISMATCH: records, on an existing (real) scheme row, a submitted state/centre scheme
     * id that disagrees with our master data. The reading matching logic is unchanged — this only
     * cross-checks the *other* submitted id after the reading has already resolved to {@code schemeId}.
     *
     * <p>Only acts when the request carried BOTH ids (a single-id submission has nothing to
     * cross-check) and the matched scheme is not an auto-provisioned placeholder. It is a no-op on the
     * hot reading path once a scheme is already flagged with the same value, so it does not repeatedly
     * write the master table. Best-effort: any failure is logged and swallowed so reconciliation
     * tracking can never break reading ingestion.
     */
    public void recordSchemeIdMismatchIfAny(String schemaName,
                                            Long schemeId,
                                            String submittedStateSchemeId,
                                            String submittedCentreSchemeId) {
        validateSchemaName(schemaName);
        if (schemeId == null
                || submittedStateSchemeId == null || submittedStateSchemeId.isBlank()
                || submittedCentreSchemeId == null || submittedCentreSchemeId.isBlank()) {
            return;
        }
        String state = submittedStateSchemeId.trim();
        String centre = submittedCentreSchemeId.trim();
        // Record only the side that disagrees with our stored id; the id the reading matched on equals
        // the stored value, so its CASE branch is a no-op. The WHERE guard fires only when a genuinely
        // new mismatching value is seen, keeping this a no-op for already-flagged schemes.
        String sql = String.format("""
                UPDATE %s.scheme_master_table
                   SET submitted_state_scheme_id_mismatch =
                           CASE WHEN state_scheme_id  IS DISTINCT FROM ? THEN ? ELSE submitted_state_scheme_id_mismatch END,
                       submitted_centre_scheme_id_mismatch =
                           CASE WHEN centre_scheme_id IS DISTINCT FROM ? THEN ? ELSE submitted_centre_scheme_id_mismatch END,
                       id_mismatch_last_seen_at = NOW()
                 WHERE id = ?
                   AND is_auto_provisioned = FALSE
                   AND (
                         (state_scheme_id  IS DISTINCT FROM ? AND submitted_state_scheme_id_mismatch  IS DISTINCT FROM ?)
                      OR (centre_scheme_id IS DISTINCT FROM ? AND submitted_centre_scheme_id_mismatch IS DISTINCT FROM ?)
                       )
                """, schemaName);
        try {
            int updated = jdbcTemplate.update(sql,
                    state, state, centre, centre,
                    schemeId,
                    state, state, centre, centre);
            if (updated > 0) {
                log.info("scheme_id_mismatch_recorded schemeId={} submittedStateSchemeId={} submittedCentreSchemeId={}",
                        schemeId, state, centre);
            }
        } catch (DataAccessException e) {
            log.warn("Failed to record scheme id mismatch for schemeId={} in schema={}: {}",
                    schemeId, schemaName, e.getMessage());
        }
    }

    public Optional<TelemetryOperator> findOperatorById(String schemaName, Long operatorId) {
        validateSchemaName(schemaName);
        String languageColumn = resolveSelectColumn(schemaName, "user_table", "language_id", "NULL::integer AS language_id");
        String sql = String.format("""
                SELECT id, tenant_id, title, email, phone_number, language_id
                FROM %s.user_table
                WHERE id = ?
                LIMIT 1
                """, schemaName);
        sql = sql.replace("language_id", languageColumn);
        List<TelemetryOperator> rows = jdbcTemplate.query(sql, (rs, n) -> mapOperator(rs), operatorId);
        return rows.stream().findFirst();
    }

    public Optional<TelemetryOperatorWithSchema> findOperatorByPhoneAcrossTenants(String phoneNumber) {
        return findOperatorByPhoneAcrossTenants(phoneNumber, null);
    }

    public Optional<TelemetryOperatorWithSchema> findOperatorByPhoneAcrossTenants(String phoneNumber, Integer preferredTenantId) {
        String normalizedPhone = normalizePhone(phoneNumber);
        if (normalizedPhone == null || normalizedPhone.isBlank()) {
            return Optional.empty();
        }

        if (preferredTenantId != null) {
            Optional<String> preferredSchema = findSchemaByTenantId(preferredTenantId);
            if (preferredSchema.isPresent()) {
                Optional<TelemetryOperator> preferredMatch = findOperatorByPhone(
                        preferredSchema.get(),
                        phoneNumber,
                        normalizedPhone
                );
                if (preferredMatch.isPresent()) {
                    phoneToSchemaCache.put(normalizedPhone, preferredSchema.get());
                    return Optional.of(new TelemetryOperatorWithSchema(preferredSchema.get(), preferredMatch.get()));
                }
            }
        }

        String cachedSchema = phoneToSchemaCache.get(normalizedPhone);
        if (cachedSchema != null) {
            Optional<TelemetryOperator> cachedMatch = findOperatorByPhone(cachedSchema, phoneNumber, normalizedPhone);
            if (cachedMatch.isPresent()) {
                return Optional.of(new TelemetryOperatorWithSchema(cachedSchema, cachedMatch.get()));
            }
            phoneToSchemaCache.remove(normalizedPhone);
        }

        List<String> schemas = getTenantSchemasCached();
        TelemetryOperatorWithSchema firstMatch = null;
        for (String schemaName : schemas) {
            Optional<TelemetryOperator> operator = findOperatorByPhone(schemaName, phoneNumber, normalizedPhone);
            if (operator.isEmpty()) {
                continue;
            }

            TelemetryOperatorWithSchema match = new TelemetryOperatorWithSchema(schemaName, operator.get());
            if (preferredTenantId != null && preferredTenantId.equals(match.operator().tenantId())) {
                phoneToSchemaCache.put(normalizedPhone, schemaName);
                return Optional.of(match);
            }

            if (preferredTenantId == null) {
                phoneToSchemaCache.put(normalizedPhone, schemaName);
                return Optional.of(match);
            }

            if (firstMatch == null) {
                firstMatch = match;
            }
        }
        if (firstMatch != null) {
            phoneToSchemaCache.put(normalizedPhone, firstMatch.schemaName());
        }
        return Optional.ofNullable(firstMatch);
    }

    public Optional<TelemetryOperatorWithSchema> findOperatorByPhoneHashAcrossTenants(String phoneHash, Integer preferredTenantId) {
        if (phoneHash == null || phoneHash.isBlank()) {
            return Optional.empty();
        }
        String normalizedHash = phoneHash.trim().toLowerCase();
        if (!normalizedHash.matches("^[a-f0-9]{64}$")) {
            return Optional.empty();
        }

        if (preferredTenantId != null) {
            Optional<String> preferredSchema = findSchemaByTenantId(preferredTenantId);
            if (preferredSchema.isPresent()) {
                Optional<TelemetryOperator> preferredMatch = findOperatorByPhoneHashValue(preferredSchema.get(), normalizedHash);
                if (preferredMatch.isPresent()) {
                    return Optional.of(new TelemetryOperatorWithSchema(preferredSchema.get(), preferredMatch.get()));
                }
            }
        }

        List<String> schemas = getTenantSchemasCached();
        TelemetryOperatorWithSchema firstMatch = null;
        for (String schemaName : schemas) {
            Optional<TelemetryOperator> operator = findOperatorByPhoneHashValue(schemaName, normalizedHash);
            if (operator.isEmpty()) {
                continue;
            }

            TelemetryOperatorWithSchema match = new TelemetryOperatorWithSchema(schemaName, operator.get());
            if (preferredTenantId != null && preferredTenantId.equals(match.operator().tenantId())) {
                return Optional.of(match);
            }
            if (firstMatch == null) {
                firstMatch = match;
            }
        }
        return Optional.ofNullable(firstMatch);
    }

    public Optional<Long> findFirstSchemeForUser(String schemaName, Long userId) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                SELECT usm.scheme_id
                FROM %s.user_scheme_mapping_table usm
                JOIN %s.scheme_master_table sm ON sm.id = usm.scheme_id
                WHERE usm.user_id = ?
                  AND usm.status = 1
                  AND usm.deleted_at IS NULL
                  AND sm.deleted_at IS NULL
                ORDER BY usm.id
                LIMIT 1
                """, schemaName, schemaName);
        List<Long> rows = jdbcTemplate.query(sql, (rs, n) -> toLong(rs.getObject("scheme_id")), userId);
        return rows.stream().findFirst();
    }

    public List<TelemetrySchemeOption> findSchemesForUser(String schemaName, Long userId) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                SELECT usm.scheme_id AS id,
                       sm.scheme_name AS name,
                       MIN(usm.id) AS mapping_order
                FROM %s.user_scheme_mapping_table usm
                JOIN %s.scheme_master_table sm ON sm.id = usm.scheme_id
                WHERE usm.user_id = ?
                  AND usm.status = 1
                  AND usm.deleted_at IS NULL
                  AND sm.deleted_at IS NULL
                GROUP BY usm.scheme_id, sm.scheme_name
                ORDER BY mapping_order
                """, schemaName, schemaName);
        return jdbcTemplate.query(
                sql,
                (rs, n) -> new TelemetrySchemeOption(
                        toLong(rs.getObject("id")),
                        rs.getString("name")
                ),
                userId
        );
    }

    public Optional<TelemetrySchemeSelectionRecord> findLatestPendingSchemeSelectionForDate(String schemaName,
                                                                                            Long operatorId,
                                                                                            LocalDate readingDate) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT id, scheme_id, correlation_id
                FROM %s.flow_reading_table
                WHERE created_by = ?
                  AND reading_date = ?
                  AND deleted_at IS NULL
                  AND COALESCE(extracted_reading, 0) = 0
                  AND COALESCE(confirmed_reading, 0) = 0
                  AND meter_change_reason IS NULL
                  AND issue_report_reason IS NULL
                  AND COALESCE(image_url, '') = ''
                  AND correlation_id LIKE ?
                ORDER BY %s DESC, id DESC
                LIMIT 1
                """, schemaName, timeColumn);
        List<TelemetrySchemeSelectionRecord> rows = jdbcTemplate.query(
                sql,
                (rs, n) -> new TelemetrySchemeSelectionRecord(
                        toLong(rs.getObject("id")),
                        toLong(rs.getObject("scheme_id")),
                        rs.getString("correlation_id")
                ),
                operatorId,
                readingDate,
                SCHEME_SELECTION_CORRELATION_PREFIX + "%"
        );
        return rows.stream().findFirst();
    }

    /**
     * NUDGE-SCHEME: the scheme of the operator's latest row on {@code readingDate} last written through
     * WhatsApp, among the schemes they are still actively mapped to.
     *
     * <p>This finds the selected scheme once {@link #findLatestPendingSchemeSelectionForDate} no longer
     * can: a meter photo is written onto the {@code scheme-selection-*} placeholder and replaces its
     * correlation id, so every later step of the same conversation used to fall back to the operator's
     * first mapped scheme. Every row a conversation writes is on the scheme it selected, so the
     * operator's latest one names it.
     *
     * <p>Rows are ordered by reading time, not id: re-selecting a scheme re-points an older placeholder
     * in place, so its id can be older than another scheme's rows from earlier in the day. An officer's
     * or an API's correction moves no reading time, and it overwrites {@code reported_via_id}, so a
     * corrected row drops out of this lookup instead of taking it over. Rows written through the
     * reading API are left out, so a state-IT submission for another scheme never redirects the
     * conversation. Empty on a pre-V61 schema, which has no {@code reported_via_id} to tell them apart.
     */
    public Optional<Long> findSchemeOfLatestWhatsAppRowForDate(String schemaName,
                                                               Long operatorId,
                                                               LocalDate readingDate) {
        validateSchemaName(schemaName);
        if (!hasReportedViaColumn(schemaName)) {
            return Optional.empty();
        }
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT fr.scheme_id
                FROM %1$s.flow_reading_table fr
                WHERE fr.created_by = ?
                  AND fr.reading_date = ?
                  AND fr.%2$s = ?
                  AND fr.deleted_at IS NULL
                  AND EXISTS (
                      SELECT 1
                      FROM %1$s.user_scheme_mapping_table usm
                      JOIN %1$s.scheme_master_table sm ON sm.id = usm.scheme_id
                      WHERE usm.user_id = fr.created_by
                        AND usm.scheme_id = fr.scheme_id
                        AND usm.status = 1
                        AND usm.deleted_at IS NULL
                        AND sm.deleted_at IS NULL
                  )
                ORDER BY fr.%3$s DESC, fr.id DESC
                LIMIT 1
                """, schemaName, REPORTED_VIA_COLUMN, timeColumn);
        List<Long> rows = jdbcTemplate.query(sql, (rs, n) -> toLong(rs.getObject("scheme_id")),
                operatorId, readingDate, ReportingChannel.WHATSAPP.getCode());
        return rows.stream().findFirst();
    }

    public String upsertPendingSchemeSelectionRecord(String schemaName,
                                                     Long schemeId,
                                                     Long operatorId,
                                                     LocalDateTime readingAt,
                                                     ReportingChannel reportedVia) {
        validateSchemaName(schemaName);
        LocalDate readingDate = LocalDate.from(readingAt);
        Optional<TelemetrySchemeSelectionRecord> existing = findLatestPendingSchemeSelectionForDate(
                schemaName,
                operatorId,
                readingDate
        );
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        if (existing.isPresent()) {
            String sql = String.format("""
                    UPDATE %s.flow_reading_table
                    SET scheme_id = ?,
                        %s = ?,
                        reading_date = ?,
                        updated_by = ?,
                        updated_at = clock_timestamp()
                    WHERE id = ?
                    """, schemaName, timeColumn);
            jdbcTemplate.update(sql, schemeId, readingAt, readingDate, operatorId, existing.get().id());
            return existing.get().correlationId();
        }

        String correlationId = SCHEME_SELECTION_CORRELATION_PREFIX + UUID.randomUUID();
        createFlowReading(
                schemaName,
                schemeId,
                operatorId,
                readingAt,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                correlationId,
                null,
                "",
                null,
                null,
                null,
                reportedVia
        );
        return correlationId;
    }

    public Optional<Integer> findUserLanguageId(String schemaName, Long userId) {
        validateSchemaName(schemaName);
        if (!columnExists(schemaName, "user_table", "language_id")) {
            return Optional.empty();
        }
        String sql = String.format("""
                SELECT language_id
                FROM %s.user_table
                WHERE id = ?
                LIMIT 1
                """, schemaName);
        List<Integer> rows = jdbcTemplate.query(sql, (rs, n) -> toInteger(rs.getObject("language_id")), userId);
        return rows.stream().findFirst();
    }

    public void updateUserLanguageId(String schemaName, Long userId, Integer languageId) {
        validateSchemaName(schemaName);
        if (!columnExists(schemaName, "user_table", "language_id")) {
            throw new IllegalStateException("Missing required column " + schemaName + ".user_table.language_id");
        }
        String sql = String.format("""
                UPDATE %s.user_table
                SET language_id = ?, updated_at = NOW()
                WHERE id = ?
                """, schemaName);
        jdbcTemplate.update(sql, languageId, userId);
    }

    public Optional<Integer> findSchemeChannel(String schemaName, Long schemeId) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                SELECT channel_id
                FROM %s.scheme_master_table
                WHERE id = ?
                LIMIT 1
                """, schemaName);
        List<Integer> rows = jdbcTemplate.query(sql, (rs, n) -> toInteger(rs.getObject("channel_id")), schemeId);
        return rows.stream().findFirst();
    }

    public void updateSchemeChannel(String schemaName, Long schemeId, ReadingChannel channel) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                UPDATE %s.scheme_master_table
                SET channel_id = ?, updated_at = NOW()
                WHERE id = ?
                """, schemaName);
        jdbcTemplate.update(sql, channel.getCode(), schemeId);
    }

    public boolean schemeHasLatitudeAndLongitude(String schemaName, Long schemeId) {
        validateSchemaName(schemaName);
        if (schemeId == null) {
            return false;
        }

        String latColumn = resolveSelectColumn(
                schemaName,
                "scheme_master_table",
                "latitude",
                "NULL::double precision AS latitude"
        );
        String lonColumn = resolveSelectColumn(
                schemaName,
                "scheme_master_table",
                "longitude",
                "NULL::double precision AS longitude"
        );
        String sql = String.format("""
                SELECT latitude, longitude
                FROM %s.scheme_master_table
                WHERE id = ?
                LIMIT 1
                """, schemaName);
        sql = sql.replace("latitude", latColumn).replace("longitude", lonColumn);

        List<Boolean> rows = jdbcTemplate.query(sql, (rs, n) -> {
            Object lat = rs.getObject("latitude");
            Object lon = rs.getObject("longitude");
            return lat != null && lon != null;
        }, schemeId);
        return rows.stream().findFirst().orElse(false);
    }

    /**
     * LOCATION-AFFINITY: the scheme's recorded position, for comparison against where a reading was
     * submitted from.
     *
     * <p>Deliberately separate from {@link #schemeHasLatitudeAndLongitude}, which answers a
     * different question for a different caller — {@code ConversationSelectionService} uses that boolean
     * to decide whether the flow asks for a location at all, and folding the two together would
     * couple the prompt decision to the distance check.
     *
     * <p>Empty means "no row"; a present record may still carry {@code null} halves, which callers
     * must treat as "no location". A schema predating the coordinate columns degrades to nulls via
     * {@code resolveSelectColumn} rather than throwing.
     */
    public Optional<TelemetryGeoPoint> findSchemeLocation(String schemaName, Long schemeId) {
        validateSchemaName(schemaName);
        if (schemeId == null) {
            return Optional.empty();
        }
        return findGeoPoint(schemaName, "scheme_master_table", schemeId);
    }

    /**
     * LOCATION-AFFINITY: the position a reading was submitted from, as written by
     * {@link #updateReadingLocation}.
     *
     * <p>Needed because the coordinates and the reading arrive in separate requests on the WhatsApp
     * path — {@code /location} writes them onto a placeholder row that the later image submission
     * reuses — so by the time the reading is persisted they are only available from the row.
     */
    public Optional<TelemetryGeoPoint> findReadingLocation(String schemaName, Long readingId) {
        validateSchemaName(schemaName);
        if (readingId == null) {
            return Optional.empty();
        }
        return findGeoPoint(schemaName, "flow_reading_table", readingId);
    }

    private Optional<TelemetryGeoPoint> findGeoPoint(String schemaName, String tableName, Long id) {
        String latColumn = resolveSelectColumn(
                schemaName, tableName, "latitude", "NULL::double precision AS latitude");
        String lonColumn = resolveSelectColumn(
                schemaName, tableName, "longitude", "NULL::double precision AS longitude");
        String sql = String.format(
                "SELECT %s, %s FROM %s.%s WHERE id = ? LIMIT 1",
                latColumn, lonColumn, schemaName, tableName);

        List<TelemetryGeoPoint> rows = jdbcTemplate.query(sql, (rs, n) -> new TelemetryGeoPoint(
                toDouble(rs.getObject("latitude")),
                toDouble(rs.getObject("longitude"))), id);
        return rows.stream().findFirst();
    }

    private static Double toDouble(Object value) {
        return value instanceof Number number ? number.doubleValue() : null;
    }

    public boolean isOperatorMappedToScheme(String schemaName, Long operatorId, Long schemeId) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                SELECT EXISTS (
                    SELECT 1
                    FROM %s.user_scheme_mapping_table
                    WHERE user_id = ?
                      AND scheme_id = ?
                      AND status = 1
                      AND deleted_at IS NULL
                )
                """, schemaName);
        Boolean exists = jdbcTemplate.queryForObject(sql, Boolean.class, operatorId, schemeId);
        return Boolean.TRUE.equals(exists);
    }

    // ============================================================
    // LENIENT-INGEST: helpers to record submissions whose scheme id
    // or operator phone is missing from the tenant master data.
    // Remove this block (and callers) to revert the feature.
    // ============================================================

    private static final String LENIENT_UNKNOWN_OPERATOR_EMAIL = "unknown-operator@auto.jalsoochak.invalid";
    private static final int LENIENT_UNKNOWN_OPERATOR_USER_TYPE = 0;
    private static final int LENIENT_UNKNOWN_OPERATOR_STATUS = 0;

    /** Public accessor for the tenant schema name (e.g. "tenant_as") from a tenant id. */
    public Optional<String> findSchemaNameByTenantId(Integer tenantId) {
        return findSchemaByTenantId(tenantId);
    }

    /**
     * LENIENT-INGEST: returns the id of an auto-provisioned placeholder scheme for the given
     * submitted state/centre scheme ids, creating one (flagged is_auto_provisioned) if none exists.
     * Placeholders are reused per submitted id pair so repeated submissions do not fan out rows.
     */
    public Long getOrCreatePlaceholderScheme(String schemaName, String stateSchemeId, String centreSchemeId) {
        validateSchemaName(schemaName);
        String state = stateSchemeId == null ? "" : stateSchemeId.trim();
        String centre = centreSchemeId == null ? "" : centreSchemeId.trim();

        String findSql = String.format("""
                SELECT id
                FROM %s.scheme_master_table
                WHERE is_auto_provisioned = TRUE
                  AND state_scheme_id = ?
                  AND centre_scheme_id = ?
                  AND deleted_at IS NULL
                ORDER BY id
                LIMIT 1
                """, schemaName);
        List<Long> existing = jdbcTemplate.query(findSql, (rs, n) -> toLong(rs.getObject("id")), state, centre);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }

        String label = !state.isEmpty() ? ("state:" + state) : ("centre:" + centre);
        String placeholderName = "Auto-provisioned scheme (" + label + ")";
        // LENIENT-INGEST: placeholders are created operating_status = 0 (Non-Operative) so they never
        // inflate operative-scheme counts/dashboards; they stay discoverable via is_auto_provisioned
        // for later reconciliation.
        //
        // work_status = 0 is deliberate and is NOT a SchemeWorkStatus code. The column is NOT NULL, so
        // "we could not resolve this scheme" needs some stored value, and 0 is reserved for exactly
        // that: it sits outside the 1..4 table, SchemeWorkStatus.labelOf resolves it to "Unknown" like
        // any unmapped code, and SchemeWorkStatus.fromInput keeps rejecting it so Unknown can never be
        // uploaded or PATCHed as a real work status. Do not substitute a real code here — 3 (Not
        // Started) would assert a construction state nobody recorded.
        String insertSql = String.format("""
                INSERT INTO %s.scheme_master_table
                    (state_scheme_id, centre_scheme_id, scheme_name, work_status, operating_status,
                     is_auto_provisioned, created_at, updated_at)
                VALUES (?, ?, ?, 0, 0, TRUE, NOW(), NOW())
                RETURNING id
                """, schemaName);
        try {
            Number id = jdbcTemplate.queryForObject(insertSql, Number.class, state, centre, placeholderName);
            return id != null ? id.longValue() : null;
        } catch (org.springframework.dao.DataIntegrityViolationException race) {
            List<Long> afterRace = jdbcTemplate.query(findSql, (rs, n) -> toLong(rs.getObject("id")), state, centre);
            return afterRace.stream().findFirst().orElseThrow(() -> race);
        }
    }

    /**
     * LENIENT-INGEST: returns the id of the single sentinel "Unknown operator" user for the tenant,
     * creating it (flagged is_auto_provisioned, status inactive) if it does not exist yet. Used as
     * created_by/updated_by when a submission arrives from a phone not present in user_table.
     */
    public Long getOrCreateUnknownOperatorUserId(String schemaName, Integer tenantId) {
        validateSchemaName(schemaName);
        String findSql = String.format("""
                SELECT id
                FROM %s.user_table
                WHERE is_auto_provisioned = TRUE
                  AND email = ?
                ORDER BY id
                LIMIT 1
                """, schemaName);
        List<Long> existing = jdbcTemplate.query(findSql, (rs, n) -> toLong(rs.getObject("id")), LENIENT_UNKNOWN_OPERATOR_EMAIL);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }

        String insertSql = String.format("""
                INSERT INTO %s.user_table
                    (tenant_id, title, email, user_type, phone_number, status, is_auto_provisioned, created_at, updated_at)
                VALUES (?, 'Unknown Operator', ?, ?, 'UNKNOWN', ?, TRUE, NOW(), NOW())
                RETURNING id
                """, schemaName);
        try {
            Number id = jdbcTemplate.queryForObject(
                    insertSql,
                    Number.class,
                    tenantId,
                    LENIENT_UNKNOWN_OPERATOR_EMAIL,
                    LENIENT_UNKNOWN_OPERATOR_USER_TYPE,
                    LENIENT_UNKNOWN_OPERATOR_STATUS);
            return id != null ? id.longValue() : null;
        } catch (org.springframework.dao.DataIntegrityViolationException race) {
            List<Long> afterRace = jdbcTemplate.query(findSql, (rs, n) -> toLong(rs.getObject("id")), LENIENT_UNKNOWN_OPERATOR_EMAIL);
            return afterRace.stream().findFirst().orElseThrow(() -> race);
        }
    }

    /**
     * LENIENT-INGEST: HMAC of the digit-normalized submitted phone, stored on the reading row so a
     * missing-operator submission can be reconciled without persisting the raw (PII) phone number.
     */
    public String hashSubmittedPhone(String phoneNumber) {
        String normalized = normalizePhone(phoneNumber);
        if (normalized == null || normalized.isBlank()) {
            return null;
        }
        return piiEncryptionService.hmac(normalized);
    }

    /**
     * LENIENT-INGEST: tags an already-inserted flow_reading row with the ingestion source bitmask and
     * the raw submitted scheme ids / phone hash. No-op when the tracking columns are absent (pre-V31).
     */
    public void applyIngestionTracking(String schemaName,
                                       Long readingId,
                                       int ingestionSource,
                                       String submittedStateSchemeId,
                                       String submittedCentreSchemeId,
                                       String submittedPhoneHash) {
        validateSchemaName(schemaName);
        if (readingId == null || !columnExists(schemaName, "flow_reading_table", "ingestion_source")) {
            return;
        }
        String sql = String.format("""
                UPDATE %s.flow_reading_table
                SET ingestion_source = ?,
                    submitted_state_scheme_id = ?,
                    submitted_centre_scheme_id = ?,
                    submitted_phone_hash = ?
                WHERE id = ?
                """, schemaName);
        jdbcTemplate.update(
                sql,
                ingestionSource,
                blankToNull(submittedStateSchemeId),
                blankToNull(submittedCentreSchemeId),
                blankToNull(submittedPhoneHash),
                readingId);
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static Integer codeOf(ReportingChannel reportedVia) {
        return reportedVia != null ? reportedVia.getCode() : null;
    }

    /**
     * ROLLOVER-RESOLVE: records confirmed-reading provenance on an already-inserted flow_reading row.
     * A post-insert guarded UPDATE (same style as {@link #applyIngestionTracking}) so the battle-tested
     * insert path stays untouched and pre-migration tenants (column absent) are a safe no-op. Only
     * called when the rollover resolver actually overrode the model value; every other row keeps the
     * column's {@code DEFAULT 0}. The optional audit blob is folded into {@code payload_json} best-effort
     * so a malformed blob can never fail an otherwise-successful reading submission.
     */
    public void applyConfirmedReadingSource(String schemaName,
                                            Long readingId,
                                            int confirmedReadingSource,
                                            String rolloverAuditJson) {
        validateSchemaName(schemaName);
        if (readingId == null || !columnExists(schemaName, "flow_reading_table", "confirmed_reading_source")) {
            return;
        }
        jdbcTemplate.update(String.format("""
                UPDATE %s.flow_reading_table
                SET confirmed_reading_source = ?, updated_at = clock_timestamp()
                WHERE id = ?
                """, schemaName), confirmedReadingSource, readingId);

        if (rolloverAuditJson == null || rolloverAuditJson.isBlank()
                || !columnExists(schemaName, "flow_reading_table", "payload_json")) {
            return;
        }
        try {
            jdbcTemplate.update(String.format("""
                    UPDATE %s.flow_reading_table
                    SET payload_json = COALESCE(payload_json, '{}'::jsonb)
                                       || jsonb_build_object('rollover_resolution', CAST(? AS jsonb)),
                        updated_at = clock_timestamp()
                    WHERE id = ?
                    """, schemaName), rolloverAuditJson, readingId);
        } catch (RuntimeException ex) {
            log.warn("Failed to persist rollover audit json for readingId={}: {}", readingId, ex.getMessage());
        }
    }

    /**
     * LENIENT-INGEST: scheme-id resolvers must return only real schemes, never auto-provisioned
     * placeholders — otherwise a placeholder would shadow a later-added real scheme and repeat
     * unknown-scheme submissions would be tagged inconsistently. Guarded by columnExists so it is a
     * safe no-op on schemas that predate V31.
     */
    private String realSchemeOnlyFilter(String schemaName) {
        return columnExists(schemaName, "scheme_master_table", "is_auto_provisioned")
                ? " AND is_auto_provisioned = FALSE"
                : "";
    }

    /**
     * LENIENT-INGEST: persists a flow_reading row (new insert, or update of a same-day placeholder row)
     * together with its ingestion tracking in a single transaction, so a failure can never leave a
     * recorded reading without its ingestion_source/submitted-id metadata. When {@code existingReadingId}
     * is non-null the placeholder row is updated in place; otherwise a new row is inserted.
     */
    @org.springframework.transaction.annotation.Transactional
    public Long persistFlowReadingWithTracking(String schemaName,
                                               Long existingReadingId,
                                               Long schemeId,
                                               Long operatorId,
                                               LocalDateTime readingAt,
                                               BigDecimal extractedReading,
                                               BigDecimal confirmedReading,
                                               String correlationId,
                                               String imageUrl,
                                               String meterChangeReason,
                                               int ingestionSource,
                                               String submittedStateSchemeId,
                                               String submittedCentreSchemeId,
                                               String submittedPhoneHash) {
        return persistFlowReadingWithTracking(schemaName, existingReadingId, schemeId, operatorId, readingAt,
                extractedReading, confirmedReading, correlationId, null, imageUrl, meterChangeReason, ingestionSource,
                submittedStateSchemeId, submittedCentreSchemeId, submittedPhoneHash);
    }

    @org.springframework.transaction.annotation.Transactional
    public Long persistFlowReadingWithTracking(String schemaName,
                                               Long existingReadingId,
                                               Long schemeId,
                                               Long operatorId,
                                               LocalDateTime readingAt,
                                               BigDecimal extractedReading,
                                               BigDecimal confirmedReading,
                                               String correlationId,
                                               String ocrCorrelationId,
                                               String imageUrl,
                                               String meterChangeReason,
                                               int ingestionSource,
                                               String submittedStateSchemeId,
                                               String submittedCentreSchemeId,
                                               String submittedPhoneHash) {
        return persistFlowReadingWithTracking(schemaName, existingReadingId, schemeId, operatorId, readingAt,
                extractedReading, confirmedReading, correlationId, ocrCorrelationId, imageUrl,
                meterChangeReason, ingestionSource, submittedStateSchemeId, submittedCentreSchemeId,
                submittedPhoneHash, null);
    }

    /**
     * READING-PROVENANCE: as above, plus {@code confirmedReadingSource} written inside the same
     * transaction. An API-supplied value (no image, no AI extraction) is only distinguishable from an
     * AI-extracted one by that marker, so the row must not be able to land without it — a post-insert
     * UPDATE that failed on its own would leave the row looking AI-extracted. A {@code null} source
     * leaves the column untouched, and a non-null one is a safe no-op on pre-V35 tenant schemas where
     * the column does not exist (guarded by {@code columnExists}).
     */
    @org.springframework.transaction.annotation.Transactional
    public Long persistFlowReadingWithTracking(String schemaName,
                                               Long existingReadingId,
                                               Long schemeId,
                                               Long operatorId,
                                               LocalDateTime readingAt,
                                               BigDecimal extractedReading,
                                               BigDecimal confirmedReading,
                                               String correlationId,
                                               String ocrCorrelationId,
                                               String imageUrl,
                                               String meterChangeReason,
                                               int ingestionSource,
                                               String submittedStateSchemeId,
                                               String submittedCentreSchemeId,
                                               String submittedPhoneHash,
                                               Integer confirmedReadingSource) {
        return persistFlowReadingWithTracking(schemaName, existingReadingId, schemeId, operatorId, readingAt,
                extractedReading, confirmedReading, correlationId, ocrCorrelationId, imageUrl,
                meterChangeReason, ingestionSource, submittedStateSchemeId, submittedCentreSchemeId,
                submittedPhoneHash, confirmedReadingSource, null);
    }

    /**
     * SUPPLY-PLAUSIBILITY: as above, plus {@code quarantineReason} written inside the same transaction.
     * The marker is the only thing separating a quarantined row from an accepted one — it decides
     * whether the row can become a later baseline — so the row must not be able to land without it. A
     * {@code null} reason leaves the column at its {@code DEFAULT 0}, and a non-null one is a safe
     * no-op on pre-V40 tenant schemas where the column does not exist (guarded by {@code columnExists});
     * callers gate on {@link #supportsQuarantine(String)} before quarantining at all.
     */
    @org.springframework.transaction.annotation.Transactional
    public Long persistFlowReadingWithTracking(String schemaName,
                                               Long existingReadingId,
                                               Long schemeId,
                                               Long operatorId,
                                               LocalDateTime readingAt,
                                               BigDecimal extractedReading,
                                               BigDecimal confirmedReading,
                                               String correlationId,
                                               String ocrCorrelationId,
                                               String imageUrl,
                                               String meterChangeReason,
                                               int ingestionSource,
                                               String submittedStateSchemeId,
                                               String submittedCentreSchemeId,
                                               String submittedPhoneHash,
                                               Integer confirmedReadingSource,
                                               Integer quarantineReason) {
        return persistFlowReadingWithTracking(schemaName, existingReadingId, schemeId, operatorId, readingAt,
                extractedReading, confirmedReading, correlationId, ocrCorrelationId, imageUrl,
                meterChangeReason, ingestionSource, submittedStateSchemeId, submittedCentreSchemeId,
                submittedPhoneHash, confirmedReadingSource, quarantineReason, null, null, null).id();
    }

    /**
     * As above, plus the reading's {@code channel}, {@code submittedUnit} and {@code reportedVia}
     * written by the insert or placeholder update itself. Returns the version that write gave the row:
     * the markers written after it move {@code updated_at} on, but do not change what is published.
     */
    @org.springframework.transaction.annotation.Transactional
    public FlowReadingVersion persistFlowReadingWithTracking(String schemaName,
                                                             Long existingReadingId,
                                                             Long schemeId,
                                                             Long operatorId,
                                                             LocalDateTime readingAt,
                                                             BigDecimal extractedReading,
                                                             BigDecimal confirmedReading,
                                                             String correlationId,
                                                             String ocrCorrelationId,
                                                             String imageUrl,
                                                             String meterChangeReason,
                                                             int ingestionSource,
                                                             String submittedStateSchemeId,
                                                             String submittedCentreSchemeId,
                                                             String submittedPhoneHash,
                                                             Integer confirmedReadingSource,
                                                             Integer quarantineReason,
                                                             ReadingChannel channel,
                                                             String submittedUnit,
                                                             ReportingChannel reportedVia) {
        FlowReadingVersion version;
        if (existingReadingId != null) {
            version = updateFlowReadingFromIngestion(schemaName, existingReadingId, readingAt, extractedReading,
                    confirmedReading, correlationId, ocrCorrelationId, imageUrl, meterChangeReason, operatorId,
                    channel, submittedUnit, reportedVia);
        } else {
            version = createFlowReading(schemaName, schemeId, operatorId, readingAt, extractedReading,
                    confirmedReading, correlationId, ocrCorrelationId, imageUrl, meterChangeReason,
                    channel, submittedUnit, reportedVia);
        }
        Long readingId = version.id();
        // A NORMAL ingestion source carries no submitted-id metadata and matches the column defaults, so
        // the tracking UPDATE is skipped for rows that only need the provenance marker.
        boolean hasIngestionTracking = ingestionSource != NORMAL_INGESTION_SOURCE
                || submittedStateSchemeId != null
                || submittedCentreSchemeId != null
                || submittedPhoneHash != null;
        if (hasIngestionTracking) {
            applyIngestionTracking(schemaName, readingId, ingestionSource, submittedStateSchemeId,
                    submittedCentreSchemeId, submittedPhoneHash);
        }
        if (confirmedReadingSource != null) {
            applyConfirmedReadingSource(schemaName, readingId, confirmedReadingSource, null);
        }
        if (quarantineReason != null) {
            applyQuarantineReason(schemaName, readingId, quarantineReason);
        }
        return version;
    }

    public Optional<Long> findSectionOfficerUserIdForScheme(String schemaName, Long schemeId) {
        List<Long> userIds = findSectionOfficerUserIdsForScheme(schemaName, schemeId);
        return userIds.stream().findFirst();
    }

    public List<Long> findSubDivisionalOfficerUserIdsForScheme(String schemaName, Long schemeId) {
        return findUserIdsForSchemeByUserType(schemaName, schemeId, "SUB_DIVISIONAL_OFFICER");
    }

    public List<Long> findSectionOfficerUserIdsForScheme(String schemaName, Long schemeId) {
        return findUserIdsForSchemeByUserType(schemaName, schemeId, "SECTION_OFFICER");
    }

    private static final String PUMP_OPERATOR_USER_TYPE = "PUMP_OPERATOR";

    /**
     * PHONE-OPTIONAL: the operator a submission without a phone number is credited to — the pump
     * operator with the oldest active mapping to the scheme, so repeated submissions for the same
     * scheme always land on the same user. Empty when the scheme has no active pump operator mapped
     * to it; the caller then falls back to the tenant sentinel.
     */
    public Optional<TelemetryOperator> findFirstPumpOperatorForScheme(String schemaName, Long schemeId) {
        validateSchemaName(schemaName);
        if (schemeId == null) {
            return Optional.empty();
        }
        String languageColumn = columnExists(schemaName, "user_table", "language_id")
                ? "u.language_id"
                : "NULL::integer";
        String sql = String.format("""
                SELECT u.id, u.tenant_id, u.title, u.email, u.phone_number, %s AS language_id
                FROM %s.user_scheme_mapping_table usm
                JOIN %s.user_table u
                  ON u.id = usm.user_id
                JOIN common_schema.user_type_master_table ut
                  ON ut.id = u.user_type
                WHERE usm.scheme_id = ?
                  AND usm.status = 1
                  AND usm.deleted_at IS NULL
                  AND u.status = 1
                  AND u.deleted_at IS NULL
                  AND UPPER(COALESCE(ut.c_name, '')) = ?
                ORDER BY usm.id
                LIMIT 1
                """, languageColumn, schemaName, schemaName);
        List<TelemetryOperator> rows = jdbcTemplate.query(
                sql, (rs, n) -> mapOperator(rs), schemeId, PUMP_OPERATOR_USER_TYPE);
        return rows.stream().findFirst();
    }

    private List<Long> findUserIdsForSchemeByUserType(String schemaName, Long schemeId, String userType) {
        validateSchemaName(schemaName);
        if (schemeId == null) {
            return List.of();
        }
        String sql = String.format("""
                SELECT usm.user_id
                FROM %s.user_scheme_mapping_table usm
                JOIN %s.user_table u
                  ON u.id = usm.user_id
                JOIN common_schema.user_type_master_table ut
                  ON ut.id = u.user_type
                WHERE usm.scheme_id = ?
                  AND usm.status = 1
                  AND usm.deleted_at IS NULL
                  AND u.status = 1
                  AND u.deleted_at IS NULL
                  AND UPPER(COALESCE(ut.c_name, '')) = ?
                ORDER BY usm.id DESC
                """, schemaName, schemaName);
        return jdbcTemplate.query(sql, (rs, n) -> toLong(rs.getObject("user_id")), schemeId, userType);
    }

    /**
     * Inserts a reading with its {@code channel}, {@code submittedUnit} and {@code reportedVia} in the
     * same statement, and returns the row's id and the {@code updated_at} that statement wrote.
     * {@code null} for {@code channel} or {@code submittedUnit} leaves the column NULL, which is how
     * rows that hold no reading are stored. {@code submittedUnit} is dropped on a pre-V56 schema, and
     * {@code reportedVia} on a pre-V61 schema, that has no column for it.
     */
    public FlowReadingVersion createFlowReading(String schemaName,
                                                Long schemeId,
                                                Long operatorId,
                                                LocalDateTime readingAt,
                                                BigDecimal extractedReading,
                                                BigDecimal confirmedReading,
                                                String correlationId,
                                                String ocrCorrelationId,
                                                String imageUrl,
                                                String meterChangeReason,
                                                ReadingChannel channel,
                                                String submittedUnit,
                                                ReportingChannel reportedVia) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        boolean hasPayloadJson = columnExists(schemaName, "flow_reading_table", "payload_json");
        String ocrCorrelationColumn = resolveOcrCorrelationColumn(schemaName);
        boolean hasOcrCorrelationId = ocrCorrelationColumn != null;
        boolean hasSubmittedUnit = columnExists(schemaName, "flow_reading_table", SUBMITTED_UNIT_COLUMN);
        boolean hasReportedVia = hasReportedViaColumn(schemaName);

        StringBuilder columns = new StringBuilder(
                "scheme_id, " + timeColumn + ", reading_date, extracted_reading, confirmed_reading");
        StringBuilder values = new StringBuilder("?, ?, ?, ?, ?");
        List<Object> params = new ArrayList<>(List.of(
                schemeId, readingAt, LocalDate.from(readingAt), extractedReading, confirmedReading));
        if (hasPayloadJson) {
            columns.append(", payload_json");
            values.append(", jsonb_build_object('confirmed_reading', ?, 'extracted_reading', ?)");
            params.add(confirmedReading);
            params.add(extractedReading);
        }
        columns.append(", correlation_id");
        values.append(", ?");
        params.add(correlationId);
        if (hasOcrCorrelationId) {
            columns.append(", ").append(ocrCorrelationColumn);
            values.append(", ?");
            params.add(ocrCorrelationId);
        }
        columns.append(", quantity, channel_id");
        values.append(", 0, ?");
        params.add(channel != null ? channel.getCode() : null);
        if (hasSubmittedUnit) {
            columns.append(", ").append(SUBMITTED_UNIT_COLUMN);
            values.append(", ?");
            params.add(submittedUnit);
        }
        if (hasReportedVia) {
            columns.append(", ").append(REPORTED_VIA_COLUMN);
            values.append(", ?");
            params.add(codeOf(reportedVia));
        }
        columns.append(", meter_change_reason, issue_report_reason, image_url, created_by, created_at, updated_by, updated_at");
        values.append(", ?, NULL, ?, ?, NOW(), ?, clock_timestamp()");
        params.add(meterChangeReason);
        params.add(imageUrl != null ? imageUrl : "");
        params.add(operatorId);
        params.add(operatorId);

        String sql = String.format("""
                INSERT INTO %s.flow_reading_table (%s)
                VALUES (%s)
                RETURNING id, updated_at
                """, schemaName, columns, values);
        return jdbcTemplate.queryForObject(
                sql,
                (rs, n) -> new FlowReadingVersion(
                        toLong(rs.getObject("id")),
                        rs.getObject("updated_at", LocalDateTime.class)),
                params.toArray());
    }

    /** Persists the resolved reading channel on the flow reading row. */
    public void updateFlowReadingChannel(String schemaName, Long readingId, ReadingChannel channel) {
        validateSchemaName(schemaName);
        if (readingId == null) {
            return;
        }
        String sql = String.format("""
                UPDATE %s.flow_reading_table
                SET channel_id = ?, updated_at = clock_timestamp()
                WHERE id = ?
                """, schemaName);
        jdbcTemplate.update(sql, channel.getCode(), readingId);
    }

    public Long createMeterChangeReasonRecord(String schemaName,
                                              Long schemeId,
                                              Long operatorId,
                                              LocalDateTime readingAt,
                                              String correlationId,
                                              String reason,
                                              ReportingChannel reportedVia) {
        return insertReasonRecord(schemaName, schemeId, operatorId, readingAt, correlationId, reason, null,
                reportedVia);
    }

    /**
     * Inserts a row that holds no reading, only a meter-change or an issue-report reason, with how it was
     * reported. {@code reportedVia} is dropped on a pre-V61 schema that has no column for it.
     */
    private Long insertReasonRecord(String schemaName,
                                    Long schemeId,
                                    Long operatorId,
                                    LocalDateTime readingAt,
                                    String correlationId,
                                    String meterChangeReason,
                                    String issueReportReason,
                                    ReportingChannel reportedVia) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        boolean hasPayloadJson = columnExists(schemaName, "flow_reading_table", "payload_json");
        boolean hasReportedVia = hasReportedViaColumn(schemaName);
        String sql = String.format("""
                INSERT INTO %s.flow_reading_table
                    (scheme_id, %s, reading_date, extracted_reading, confirmed_reading%s,
                     correlation_id, quantity, channel_id, meter_change_reason, issue_report_reason, image_url%s, created_by, created_at, updated_by, updated_at)
                VALUES (?, ?, ?, 0, 0%s, ?, 0, NULL, ?, ?, ''%s, ?, NOW(), ?, clock_timestamp())
                RETURNING id
                """,
                schemaName,
                timeColumn,
                hasPayloadJson ? ", payload_json" : "",
                hasReportedVia ? ", " + REPORTED_VIA_COLUMN : "",
                hasPayloadJson ? ", jsonb_build_object('confirmed_reading', 0, 'extracted_reading', 0)" : "",
                hasReportedVia ? ", ?" : "");

        List<Object> params = new ArrayList<>();
        params.add(schemeId);
        params.add(readingAt);
        params.add(LocalDate.from(readingAt));
        params.add(correlationId);
        params.add(meterChangeReason);
        params.add(issueReportReason);
        if (hasReportedVia) {
            params.add(codeOf(reportedVia));
        }
        params.add(operatorId);
        params.add(operatorId);
        Number id = jdbcTemplate.queryForObject(sql, Number.class, params.toArray());
        return id != null ? id.longValue() : null;
    }

    /**
     * Records an issue report on the operator's latest row for the scheme today, else on a new row. The
     * reason is added to an existing row without replacing its reading, so the row keeps how its reading
     * was reported; {@code reportedVia} is written only on a new row.
     */
    public Long createIssueReportRecord(String schemaName,
                                        Long schemeId,
                                        Long operatorId,
                                        LocalDateTime readingAt,
                                        String correlationId,
                                        String issueReason,
                                        ReportingChannel reportedVia) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        LocalDate readingDate = LocalDate.from(readingAt);
        Optional<Long> existingId = findLatestFlowReadingRecordForDate(schemaName, schemeId, operatorId, readingDate);
        if (existingId.isPresent()) {
            boolean hasPayloadJson = columnExists(schemaName, "flow_reading_table", "payload_json");
            String updateSql = hasPayloadJson
                    ? String.format("""
                            UPDATE %s.flow_reading_table
                            SET %s = ?,
                                reading_date = ?,
                                correlation_id = ?,
                                issue_report_reason = ?,
                                payload_json = jsonb_build_object(
                                    'confirmed_reading', COALESCE(confirmed_reading, 0),
                                    'extracted_reading', COALESCE(extracted_reading, 0)
                                ),
                                updated_by = ?,
                                updated_at = clock_timestamp()
                            WHERE id = ?
                            """, schemaName, timeColumn)
                    : String.format("""
                            UPDATE %s.flow_reading_table
                            SET %s = ?,
                                reading_date = ?,
                                correlation_id = ?,
                                issue_report_reason = ?,
                                updated_by = ?,
                                updated_at = clock_timestamp()
                            WHERE id = ?
                            """, schemaName, timeColumn);
            jdbcTemplate.update(updateSql, readingAt, readingDate, correlationId, issueReason, operatorId, existingId.get());
            return existingId.get();
        }

        return insertReasonRecord(schemaName, schemeId, operatorId, readingAt, correlationId, null, issueReason,
                reportedVia);
    }

    /**
     * The operator's latest same-day row for the scheme, for {@link #createIssueReportRecord} to annotate.
     *
     * <p>NUDGE-SCHEME: the {@code scheme-selection-*} placeholder is skipped. Annotating it replaced its
     * correlation id, so {@link #findLatestPendingSchemeSelectionForDate} lost the operator's choice and
     * every later step of the same conversation fell back to their first mapped scheme.</p>
     */
    private Optional<Long> findLatestFlowReadingRecordForDate(String schemaName,
                                                              Long schemeId,
                                                              Long operatorId,
                                                              LocalDate readingDate) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                SELECT id
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND created_by = ?
                  AND reading_date = ?
                  AND deleted_at IS NULL
                  AND correlation_id NOT LIKE ?
                ORDER BY id DESC
                LIMIT 1
                """, schemaName);
        List<Long> rows = jdbcTemplate.query(sql, (rs, n) -> toLong(rs.getObject("id")),
                schemeId, operatorId, readingDate, SCHEME_SELECTION_CORRELATION_PREFIX + "%");
        return rows.stream().findFirst();
    }

    /** {@link #findLatestPendingMeterChangeRecord} restricted to one {@code reading_date}, for the upsert. */
    private Optional<TelemetryPendingMeterChangeRecord> findLatestPendingMeterChangeRecordForDate(String schemaName,
                                                                                                Long schemeId,
                                                                                                Long operatorId,
                                                                                                LocalDate readingDate) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                SELECT id, correlation_id, created_by, extracted_reading, reading_date
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND created_by = ?
                  AND reading_date = ?
                  AND extracted_reading = 0
                  AND confirmed_reading = 0
                  AND meter_change_reason IS NOT NULL
                  AND deleted_at IS NULL
                ORDER BY id DESC
                LIMIT 1
                """, schemaName);
        List<TelemetryPendingMeterChangeRecord> rows = jdbcTemplate.query(sql, (rs, n) ->
                new TelemetryPendingMeterChangeRecord(
                        toLong(rs.getObject("id")),
                        rs.getString("correlation_id"),
                        toLong(rs.getObject("created_by")),
                        rs.getBigDecimal("extracted_reading"),
                        rs.getObject("reading_date", LocalDate.class)
                ), schemeId, operatorId, readingDate);
        return rows.stream().findFirst();
    }

    public Optional<TelemetryPendingMeterChangeRecord> findLatestPendingMeterChangeRecord(String schemaName, Long schemeId, Long operatorId) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                SELECT id, correlation_id, created_by, extracted_reading, reading_date
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND created_by = ?
                  AND extracted_reading = 0
                  AND confirmed_reading = 0
                  AND meter_change_reason IS NOT NULL
                  AND deleted_at IS NULL
                ORDER BY id DESC
                LIMIT 1
                """, schemaName);
        List<TelemetryPendingMeterChangeRecord> rows = jdbcTemplate.query(sql, (rs, n) ->
                new TelemetryPendingMeterChangeRecord(
                        toLong(rs.getObject("id")),
                        rs.getString("correlation_id"),
                        toLong(rs.getObject("created_by")),
                        rs.getBigDecimal("extracted_reading"),
                        rs.getObject("reading_date", LocalDate.class)
                ), schemeId, operatorId);
        return rows.stream().findFirst();
    }

    /**
     * The operator's issue-report row for the scheme on {@code readingDate}, if any.
     *
     * <p>Restricted to the one day: without it a reason given today overwrote the operator's last
     * issue report on any earlier day and moved it to today, so that day lost its reason.</p>
     */
    public Optional<TelemetryPendingIssueReportRecord> findLatestPendingIssueReportRecord(String schemaName,
                                                                                        Long schemeId,
                                                                                        Long operatorId,
                                                                                        LocalDate readingDate) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                SELECT id, correlation_id, created_by
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND created_by = ?
                  AND reading_date = ?
                  AND extracted_reading = 0
                  AND confirmed_reading = 0
                  AND issue_report_reason IS NOT NULL
                  AND deleted_at IS NULL
                ORDER BY id DESC
                LIMIT 1
                """, schemaName);
        List<TelemetryPendingIssueReportRecord> rows = jdbcTemplate.query(sql, (rs, n) ->
                new TelemetryPendingIssueReportRecord(
                        toLong(rs.getObject("id")),
                        rs.getString("correlation_id"),
                        toLong(rs.getObject("created_by"))
                ), schemeId, operatorId, readingDate);
        return rows.stream().findFirst();
    }

    public Optional<TelemetryPendingMeterChangeRecord> findPendingMeterChangeRecordByCorrelation(String schemaName,
                                                                                                  Long schemeId,
                                                                                                  Long operatorId,
                                                                                                  String correlationId) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                SELECT id, correlation_id, created_by, extracted_reading, reading_date
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND created_by = ?
                  AND correlation_id = ?
                  AND extracted_reading = 0
                  AND confirmed_reading = 0
                  AND meter_change_reason IS NOT NULL
                  AND deleted_at IS NULL
                LIMIT 1
                """, schemaName);
        List<TelemetryPendingMeterChangeRecord> rows = jdbcTemplate.query(sql, (rs, n) ->
                new TelemetryPendingMeterChangeRecord(
                        toLong(rs.getObject("id")),
                        rs.getString("correlation_id"),
                        toLong(rs.getObject("created_by")),
                        rs.getBigDecimal("extracted_reading"),
                        rs.getObject("reading_date", LocalDate.class)
                ), schemeId, operatorId, correlationId);
        return rows.stream().findFirst();
    }

    public String upsertPendingMeterChangeRecord(String schemaName,
                                                 Long schemeId,
                                                 Long operatorId,
                                                 LocalDateTime readingAt,
                                                 String reason,
                                                 ReportingChannel reportedVia) {
        LocalDate readingDate = LocalDate.from(readingAt);
        Optional<TelemetryPendingMeterChangeRecord> pending =
                findLatestPendingMeterChangeRecordForDate(schemaName, schemeId, operatorId, readingDate);
        if (pending.isPresent()) {
            String timeColumn = resolveFlowReadingTimeColumn(schemaName);
            String sql = String.format("""
                    UPDATE %s.flow_reading_table
                    SET %s = ?,
                        reading_date = ?,
                        meter_change_reason = ?,
                        updated_by = ?,
                        updated_at = clock_timestamp()
                    WHERE id = ?
                    """, schemaName, timeColumn);
            jdbcTemplate.update(sql, readingAt, readingDate, reason, operatorId, pending.get().id());
            cleanupOtherPendingMeterChangeRecords(schemaName, schemeId, operatorId, readingDate, pending.get().id(), operatorId);
            return pending.get().correlationId();
        }

        String correlationId = "meter-change-" + UUID.randomUUID();
        Long createdId = createMeterChangeReasonRecord(schemaName, schemeId, operatorId, readingAt, correlationId, reason,
                reportedVia);
        cleanupOtherPendingMeterChangeRecords(schemaName, schemeId, operatorId, readingDate, createdId, operatorId);
        return correlationId;
    }

    public String upsertPendingIssueReportRecord(String schemaName,
                                                 Long schemeId,
                                                 Long operatorId,
                                                 LocalDateTime readingAt,
                                                 String reason,
                                                 ReportingChannel reportedVia) {
        Optional<TelemetryPendingIssueReportRecord> pending =
                findLatestPendingIssueReportRecord(schemaName, schemeId, operatorId, LocalDate.from(readingAt));
        if (pending.isPresent()) {
            String timeColumn = resolveFlowReadingTimeColumn(schemaName);
            String sql = String.format("""
                    UPDATE %s.flow_reading_table
                    SET %s = ?,
                        reading_date = ?,
                        issue_report_reason = ?,
                        updated_by = ?,
                        updated_at = clock_timestamp()
                    WHERE id = ?
                    """, schemaName, timeColumn);
            jdbcTemplate.update(sql, readingAt, LocalDate.from(readingAt), reason, operatorId, pending.get().id());
            return pending.get().correlationId();
        }

        String correlationId = "issue-report-" + UUID.randomUUID();
        createIssueReportRecord(schemaName, schemeId, operatorId, readingAt, correlationId, reason, reportedVia);
        return correlationId;
    }

    /**
     * Soft-deletes the operator's other pending meter-change rows for the scheme on {@code readingDate}.
     * Restricted to that day: unrestricted, each new meter-change reason deleted every earlier day's.
     */
    private void cleanupOtherPendingMeterChangeRecords(String schemaName,
                                                       Long schemeId,
                                                       Long operatorId,
                                                       LocalDate readingDate,
                                                       Long keepId,
                                                       Long updatedBy) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                UPDATE %s.flow_reading_table
                SET deleted_at = NOW(),
                    updated_by = ?,
                    updated_at = clock_timestamp()
                WHERE scheme_id = ?
                  AND created_by = ?
                  AND reading_date = ?
                  AND extracted_reading = 0
                  AND confirmed_reading = 0
                  AND meter_change_reason IS NOT NULL
                  AND deleted_at IS NULL
                  AND id <> ?
                """, schemaName);
        // deleted_by is left NULL: it references tenant_admin_user_master_table, and this cleanup is
        // done on behalf of a pump operator (a user_table id), who is recorded in updated_by instead.
        jdbcTemplate.update(sql, updatedBy, schemeId, operatorId, readingDate, keepId);
    }

    /** Writes both reading columns — see the warning on {@link #updateReadingValues}. Currently unused. */
    public void updatePendingMeterChangeReading(String schemaName,
                                                Long readingId,
                                                BigDecimal readingValue,
                                                Long updatedBy) {
        validateSchemaName(schemaName);
        boolean hasPayloadJson = columnExists(schemaName, "flow_reading_table", "payload_json");
        String sql = hasPayloadJson
                ? String.format("""
                        UPDATE %s.flow_reading_table
                        SET extracted_reading = ?,
                            confirmed_reading = ?,
                            payload_json = jsonb_build_object('confirmed_reading', ?, 'extracted_reading', ?),
                            updated_by = ?,
                            updated_at = clock_timestamp()
                        WHERE id = ?
                        """, schemaName)
                : String.format("""
                        UPDATE %s.flow_reading_table
                        SET extracted_reading = ?,
                            confirmed_reading = ?,
                            updated_by = ?,
                            updated_at = clock_timestamp()
                        WHERE id = ?
                        """, schemaName);
        if (hasPayloadJson) {
            jdbcTemplate.update(sql, readingValue, readingValue, readingValue, readingValue, updatedBy, readingId);
        } else {
            jdbcTemplate.update(sql, readingValue, readingValue, updatedBy, readingId);
        }
    }

    public void updateMeterChangeReason(String schemaName,
                                        Long readingId,
                                        String meterChangeReason,
                                        Long updatedBy) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                UPDATE %s.flow_reading_table
                SET meter_change_reason = ?,
                    updated_by = ?,
                    updated_at = clock_timestamp()
                WHERE id = ?
                """, schemaName);
        jdbcTemplate.update(sql, meterChangeReason, updatedBy, readingId);
    }

    /** The value of {@link #findLatestConfirmedReadingSnapshot}. */
    public Optional<BigDecimal> findLastConfirmedReading(String schemaName,
                                                         Long schemeId,
                                                         ReadingChannel channel,
                                                         MeterRegister register,
                                                         Long excludeReadingId) {
        return findLatestConfirmedReadingSnapshot(schemaName, schemeId, channel, register, excludeReadingId)
                .map(TelemetryConfirmedReadingSnapshot::confirmedReading);
    }

    /**
     * The scheme's latest confirmed reading on {@code channel} and {@code register}, a NULL channel being
     * a legacy BFM row. Only a reading of the same channel and register is comparable: a kWh index is
     * never a flow meter's previous reading, and a kVAh index is never a kWh one's. A reading on the other
     * register in between is skipped, not treated as the end of the history: the comparisons made with
     * this one (duplicate photo, rollover, the last reading shown back) hold across it.
     */
    public Optional<TelemetryConfirmedReadingSnapshot> findLatestConfirmedReadingSnapshot(String schemaName,
                                                                                          Long schemeId,
                                                                                          ReadingChannel channel,
                                                                                          MeterRegister register,
                                                                                          Long excludeReadingId) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        StringBuilder sql = new StringBuilder(String.format("""
                SELECT confirmed_reading, created_at, %s AS reading_time
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND COALESCE(channel_id, 1) = ?
                  AND confirmed_reading > 0
                  AND deleted_at IS NULL%s
                """, timeColumn, schemaName, quarantineFilter(schemaName)));
        List<Object> params = new ArrayList<>();
        params.add(schemeId);
        params.add(channel.getCode());
        appendRegisterFilter(sql, params, schemaName, register);
        if (excludeReadingId != null) {
            sql.append(" AND id <> ?");
            params.add(excludeReadingId);
        }
        sql.append(" ORDER BY ").append(timeColumn).append(" DESC, created_at DESC LIMIT 1");
        List<TelemetryConfirmedReadingSnapshot> rows = jdbcTemplate.query(
                sql.toString(),
                (rs, n) -> new TelemetryConfirmedReadingSnapshot(
                        rs.getBigDecimal("confirmed_reading"),
                        rs.getTimestamp("created_at") != null ? rs.getTimestamp("created_at").toLocalDateTime() : null,
                        rs.getObject("reading_time", LocalDateTime.class)
                ),
                params.toArray()
        );
        return rows.stream().findFirst();
    }

    /**
     * Returns one confirmed reading per calendar day — the last submitted value for that day — over the
     * trailing {@code days} window, most recent day first. Backs the rollover-resolution consumption
     * band ({@link org.arghyam.jalsoochak.telemetry.service.RolloverResolutionService}).
     *
     * <p>{@code SELECT DISTINCT ON (reading_date)} plus the {@code reading_date DESC, <timeColumn> DESC,
     * id DESC} tiebreak collapses multiple readings on the same day to the latest one directly in SQL.
     * Fetch a few extra days (~16) so 14 consecutive-day deltas survive diffing.
     *
     * <p>Readings on {@code channel} and {@code register} only, a NULL channel being a legacy BFM row, so
     * the band is never built from another kind of meter's values, or from the meter's other register.
     */
    public List<DailyConfirmedReading> findRecentDailyConfirmedReadings(String schemaName,
                                                                        Long schemeId,
                                                                        ReadingChannel channel,
                                                                        MeterRegister register,
                                                                        Long excludeReadingId,
                                                                        int days) {
        validateSchemaName(schemaName);
        if (schemeId == null || days <= 0) {
            return List.of();
        }
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        StringBuilder sql = new StringBuilder(String.format("""
                SELECT DISTINCT ON (reading_date) reading_date, confirmed_reading
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND COALESCE(channel_id, 1) = ?
                  AND confirmed_reading > 0
                  AND deleted_at IS NULL%s
                  AND reading_date >= ((now() AT TIME ZONE 'Asia/Kolkata')::date - CAST(? AS INTEGER))
                """, schemaName, quarantineFilter(schemaName)));
        List<Object> params = new ArrayList<>();
        params.add(schemeId);
        params.add(channel.getCode());
        params.add(days);
        appendRegisterFilter(sql, params, schemaName, register);
        if (excludeReadingId != null) {
            sql.append(" AND id <> ?");
            params.add(excludeReadingId);
        }
        sql.append(" ORDER BY reading_date DESC, ").append(timeColumn).append(" DESC, id DESC");
        sql.append(" LIMIT ?");
        params.add(days);
        return jdbcTemplate.query(
                sql.toString(),
                (rs, n) -> new DailyConfirmedReading(
                        rs.getObject("reading_date", LocalDate.class),
                        rs.getBigDecimal("confirmed_reading")
                ),
                params.toArray()
        );
    }

    /**
     * Whether this tenant schema has been migrated with {@code confirmed_reading_source} (V35). The
     * rollover resolver writes this provenance column, so callers must not override {@code confirmed_reading}
     * on a pre-migration tenant where the source could not be recorded — behaviour would be indistinguishable
     * from an unmodified row. Cached via the same metadata cache as every other {@code columnExists} guard.
     */
    public boolean supportsConfirmedReadingSource(String schemaName) {
        validateSchemaName(schemaName);
        return columnExists(schemaName, "flow_reading_table", "confirmed_reading_source");
    }

    /**
     * SUPPLY-PLAUSIBILITY: whether this tenant schema has been migrated with {@code quarantine_reason}
     * (V40). A pre-migration tenant must skip the plausibility check entirely rather than quarantine
     * without being able to record it — an unmarked "quarantined" row is indistinguishable from an
     * accepted one, which is worse than not checking. Cached via the same metadata cache as every
     * other {@code columnExists} guard.
     */
    public boolean supportsQuarantine(String schemaName) {
        validateSchemaName(schemaName);
        return columnExists(schemaName, "flow_reading_table", "quarantine_reason");
    }

    /**
     * SUPPLY-PLAUSIBILITY: the baseline-exclusion predicate, or an empty string on a pre-V40 schema so
     * those tenants keep the previous SQL verbatim. A quarantined row is stored but is not a reading,
     * so it must not become the baseline the next day's delta is measured against.
     */
    private String quarantineFilter(String schemaName) {
        return quarantineFilter(schemaName, null);
    }

    /**
     * The same predicate qualified by a table alias, for the joined lookups where an unqualified
     * {@code quarantine_reason} would be ambiguous.
     */
    private String quarantineFilter(String schemaName, String alias) {
        if (!columnExists(schemaName, "flow_reading_table", "quarantine_reason")) {
            return "";
        }
        String qualifier = alias == null ? "" : alias + ".";
        return "\n                  AND " + qualifier + "quarantine_reason = 0";
    }

    /**
     * SUPPLY-PLAUSIBILITY: the {@code quarantine_reason} select expression, degrading to a typed NULL
     * on a pre-V40 schema so the projection shape is the same either way. A {@code null} there is
     * correct rather than lossy: the plausibility check is skipped entirely on those tenants, so no
     * row can carry a marker.
     */
    private String quarantineReasonColumn(String schemaName) {
        return columnExists(schemaName, "flow_reading_table", "quarantine_reason")
                ? "quarantine_reason"
                : "NULL::smallint";
    }

    /** LENIENT-INGEST: the bitmask column, or a null on a pre-V31 schema that has none. */
    private String ingestionSourceColumn(String schemaName) {
        return columnExists(schemaName, "flow_reading_table", "ingestion_source")
                ? "ingestion_source"
                : "NULL::smallint";
    }

    /**
     * Limits a lookup to the readings on {@code register}, which {@code submitted_unit} tells apart
     * ({@link MeterRegister#of}). A pre-V56 schema records no unit, so every reading there is on the
     * standard register.
     */
    private void appendRegisterFilter(StringBuilder sql, List<Object> params, String schemaName,
                                      MeterRegister register) {
        if (!columnExists(schemaName, "flow_reading_table", SUBMITTED_UNIT_COLUMN)) {
            if (register != MeterRegister.STANDARD) {
                sql.append(" AND FALSE");
            }
            return;
        }
        sql.append(switch (register) {
            case STANDARD -> " AND " + SUBMITTED_UNIT_COLUMN + " IS DISTINCT FROM ?";
            case APPARENT_ENERGY -> " AND " + SUBMITTED_UNIT_COLUMN + " = ?";
        });
        params.add(ReadingUnit.KILOVOLT_AMPERE_HOUR.code());
    }

    /**
     * The {@code submitted_unit} select expression, degrading to a typed NULL on a pre-V56 schema, which
     * recorded no unit: every reading there is in its channel's standard unit.
     */
    private String submittedUnitColumn(String schemaName) {
        return columnExists(schemaName, "flow_reading_table", SUBMITTED_UNIT_COLUMN)
                ? SUBMITTED_UNIT_COLUMN
                : "NULL::varchar";
    }

    /**
     * The column holding the OCR provider's own correlation id, or {@code null} on a pre-V32 schema that
     * has none.
     */
    private String resolveOcrCorrelationColumn(String schemaName) {
        return columnExists(schemaName, "flow_reading_table", OCR_CORRELATION_COLUMN)
                ? OCR_CORRELATION_COLUMN
                : null;
    }

    /**
     * SUPPLY-PLAUSIBILITY: sets or clears the quarantine marker on an already-persisted row. A guarded
     * post-write UPDATE in the same style as {@link #applyConfirmedReadingSource}, so pre-V40 tenants
     * are a safe no-op. Clearing (reason {@code 0}) is the release path taken by a correction that
     * passes the check.
     */
    public void applyQuarantineReason(String schemaName, Long readingId, int quarantineReason) {
        validateSchemaName(schemaName);
        if (readingId == null || !columnExists(schemaName, "flow_reading_table", "quarantine_reason")) {
            return;
        }
        jdbcTemplate.update(String.format("""
                UPDATE %s.flow_reading_table
                SET quarantine_reason = ?, updated_at = clock_timestamp()
                WHERE id = ?
                """, schemaName), quarantineReason, readingId);
    }

    /**
     * SUPPLY-PLAUSIBILITY: the connection counts the scheme's served population is derived from.
     * Empty when the scheme id is unknown or missing.
     */
    public Optional<TelemetrySchemeSupplyCounts> findSchemeSupplyCounts(String schemaName, Long schemeId) {
        validateSchemaName(schemaName);
        if (schemeId == null) {
            return Optional.empty();
        }
        String sql = String.format("""
                SELECT fhtc_count, planned_fhtc, house_hold_count
                FROM %s.scheme_master_table
                WHERE id = ?
                """, schemaName);
        List<TelemetrySchemeSupplyCounts> rows = jdbcTemplate.query(
                sql,
                (rs, n) -> new TelemetrySchemeSupplyCounts(
                        rs.getInt("fhtc_count"),
                        rs.getInt("planned_fhtc"),
                        rs.getInt("house_hold_count")
                ),
                schemeId
        );
        return rows.stream().findFirst();
    }

    /**
     * Returns the latest confirmed reading on {@code channel} and {@code register} strictly before
     * {@code cutoffDateExclusive}, a NULL channel being a legacy BFM row. This is useful when validations
     * should ignore any readings submitted "today". Analytics measures a day's volume from the same
     * channel's earlier reading, so on the standard register this is the baseline it uses too; analytics
     * has no baseline at all when that reading is on the other register, where this skips back to the
     * register's own.
     */
    public Optional<TelemetryConfirmedReadingSnapshot> findLatestConfirmedReadingSnapshotBeforeDate(String schemaName,
                                                                                                    Long schemeId,
                                                                                                    ReadingChannel channel,
                                                                                                    MeterRegister register,
                                                                                                    LocalDate cutoffDateExclusive,
                                                                                                    Long excludeReadingId) {
        validateSchemaName(schemaName);
        if (cutoffDateExclusive == null) {
            throw new IllegalArgumentException("cutoffDateExclusive is required");
        }
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        LocalDateTime cutoffTimeExclusive = cutoffDateExclusive.atStartOfDay();
        StringBuilder sql = new StringBuilder(String.format("""
                SELECT confirmed_reading, created_at, %s AS reading_time
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND COALESCE(channel_id, 1) = ?
                  AND confirmed_reading > 0
                  AND %s < ?
                  AND deleted_at IS NULL%s
                """, timeColumn, schemaName, timeColumn, quarantineFilter(schemaName)));
        List<Object> params = new ArrayList<>();
        params.add(schemeId);
        params.add(channel.getCode());
        params.add(cutoffTimeExclusive);
        appendRegisterFilter(sql, params, schemaName, register);
        if (excludeReadingId != null) {
            sql.append(" AND id <> ?");
            params.add(excludeReadingId);
        }
        sql.append(" ORDER BY ").append(timeColumn).append(" DESC, created_at DESC LIMIT 1");
        List<TelemetryConfirmedReadingSnapshot> rows = jdbcTemplate.query(
                sql.toString(),
                (rs, n) -> new TelemetryConfirmedReadingSnapshot(
                        rs.getBigDecimal("confirmed_reading"),
                        rs.getTimestamp("created_at") != null ? rs.getTimestamp("created_at").toLocalDateTime() : null,
                        rs.getObject("reading_time", LocalDateTime.class)
                ),
                params.toArray()
        );
        return rows.stream().findFirst();
    }

    /**
     * Whether the scheme's meter on {@code channel} was replaced after {@code afterExclusive}, up to the
     * end of {@code throughDate}: a reading taken before then is the old meter's total. Any register
     * counts, since a new meter starts every register again. A NULL channel is a legacy BFM row.
     *
     * @param afterExclusive on the tenant's flow-reading time column; null sets no lower bound
     */
    public boolean existsMeterReplacementAfter(String schemaName,
                                               Long schemeId,
                                               ReadingChannel channel,
                                               LocalDateTime afterExclusive,
                                               LocalDate throughDate) {
        validateSchemaName(schemaName);
        if (throughDate == null) {
            throw new IllegalArgumentException("throughDate is required");
        }
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        StringBuilder sql = new StringBuilder(String.format("""
                SELECT EXISTS (
                    SELECT 1
                    FROM %s.flow_reading_table
                    WHERE scheme_id = ?
                      AND COALESCE(channel_id, 1) = ?
                      AND meter_change_reason = ?
                      AND %s < ?
                      AND deleted_at IS NULL
                """, schemaName, timeColumn));
        List<Object> params = new ArrayList<>();
        params.add(schemeId);
        params.add(channel.getCode());
        params.add(METER_REPLACED_REASON);
        params.add(throughDate.plusDays(1).atStartOfDay());
        if (afterExclusive != null) {
            sql.append(" AND ").append(timeColumn).append(" > ?");
            params.add(afterExclusive);
        }
        sql.append(')');
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(sql.toString(), Boolean.class, params.toArray()));
    }

    /**
     * Returns the latest confirmed reading for the given {@code readingDate}, based on the tenant's flow-reading
     * timestamp column (prefer {@code observation_time}, fallback to {@code reading_at}).
     * If there are no readings for that date, returns empty.
     */
    public Optional<TelemetryConfirmedReadingSnapshot> findLatestConfirmedReadingSnapshotForDate(String schemaName,
                                                                                                 Long schemeId,
                                                                                                 LocalDate readingDate,
                                                                                                 Long excludeReadingId) {
        validateSchemaName(schemaName);
        if (readingDate == null) {
            throw new IllegalArgumentException("readingDate is required");
        }
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        LocalDateTime startInclusive = readingDate.atStartOfDay();
        LocalDateTime endExclusive = readingDate.plusDays(1).atStartOfDay();
        StringBuilder sql = new StringBuilder(String.format("""
                SELECT confirmed_reading, created_at, %s AS reading_time
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND confirmed_reading > 0
                  AND %s >= ?
                  AND %s < ?
                  AND deleted_at IS NULL
                """, timeColumn, schemaName, timeColumn, timeColumn));
        List<Object> params = new ArrayList<>();
        params.add(schemeId);
        params.add(startInclusive);
        params.add(endExclusive);
        if (excludeReadingId != null) {
            sql.append(" AND id <> ?");
            params.add(excludeReadingId);
        }
        sql.append(" ORDER BY ").append(timeColumn).append(" DESC, created_at DESC LIMIT 1");
        List<TelemetryConfirmedReadingSnapshot> rows = jdbcTemplate.query(
                sql.toString(),
                (rs, n) -> new TelemetryConfirmedReadingSnapshot(
                        rs.getBigDecimal("confirmed_reading"),
                        rs.getTimestamp("created_at") != null ? rs.getTimestamp("created_at").toLocalDateTime() : null,
                        rs.getObject("reading_time", LocalDateTime.class)
                ),
                params.toArray()
        );
        return rows.stream().findFirst();
    }

    public int countAnomaliesByTypeForToday(String schemaName, Long userId, Long schemeId, int anomalyType) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                SELECT COUNT(1)
                FROM %s.anomaly_table
                WHERE user_id = ?
                  AND scheme_id = ?
                  AND type = ?
                  AND DATE(created_at) = CURRENT_DATE
                  AND deleted_at IS NULL
                """, schemaName);
        Integer count = jdbcTemplate.queryForObject(sql, Integer.class, userId, schemeId, anomalyType);
        return count != null ? count : 0;
    }

    public int touchLatestAnomalyByTypeForToday(String schemaName, Long userId, Long schemeId, int anomalyType) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                UPDATE %1$s.anomaly_table
                SET created_at = NOW()
                WHERE id = (
                    SELECT id
                    FROM %1$s.anomaly_table
                    WHERE user_id = ?
                      AND scheme_id = ?
                      AND type = ?
                      AND DATE(created_at) = CURRENT_DATE
                      AND deleted_at IS NULL
                    ORDER BY created_at DESC, id DESC
                    LIMIT 1
                )
                """, schemaName);
        return jdbcTemplate.update(sql, userId, schemeId, anomalyType);
    }

    public List<LocalDate> findAnomalyDatesByType(String schemaName, Long userId, Long schemeId, int anomalyType, int limitDays) {
        validateSchemaName(schemaName);
        String sql = String.format("""
                SELECT DATE(created_at) AS reading_date
                FROM %s.anomaly_table
                WHERE user_id = ?
                  AND scheme_id = ?
                  AND type = ?
                  AND deleted_at IS NULL
                GROUP BY DATE(created_at)
                ORDER BY reading_date DESC
                LIMIT ?
                """, schemaName);
        return jdbcTemplate.query(
                sql,
                (rs, n) -> rs.getDate("reading_date").toLocalDate(),
                userId,
                schemeId,
                anomalyType,
                Math.max(limitDays, 1)
        );
    }

    /**
     * Inserts one anomaly into a tenant schema, writing every structured column the record fills and
     * the schema actually has.
     *
     * <p>The column list is built rather than fixed because tenant schemas sit at different migration
     * levels: V8 renamed {@code detail} to {@code reason} and added the seven structured columns, and
     * a schema that predates it must still take the insert. An optional column is written only when
     * it exists <em>and</em> the record supplies a value — omitting it lets the table's own
     * {@code DEFAULT 0} stand for {@code retries} and {@code consecutive_days_overridden}, which a
     * literal NULL would not.
     *
     * <p>The four {@code NOT NULL} columns are always written; {@link TenantAnomalyRecord} has
     * already rejected a null in any of them.
     */
    public void createTenantAnomalyRecord(String schemaName, TenantAnomalyRecord anomaly) {
        validateSchemaName(schemaName);

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("user_id", anomaly.userId());
        row.put("scheme_id", anomaly.schemeId());
        row.put("type", anomaly.type());
        row.put("status", anomaly.status());
        // The reason column is named for how far the schema has migrated. Pre-V8 schemas that carry
        // both get both, so a reader on either name sees the same text.
        putIfWritable(schemaName, row, "reason", anomaly.reason());
        putIfWritable(schemaName, row, "detail", anomaly.reason());
        putIfWritable(schemaName, row, "ai_reading", anomaly.aiReading());
        putIfWritable(schemaName, row, "ai_confidence_percentage", anomaly.aiConfidencePercentage());
        putIfWritable(schemaName, row, "overridden_reading", anomaly.overriddenReading());
        putIfWritable(schemaName, row, "retries", anomaly.retries());
        putIfWritable(schemaName, row, "previous_reading", anomaly.previousReading());
        putIfWritable(schemaName, row, "previous_reading_date", anomaly.previousReadingDate());
        putIfWritable(schemaName, row, "consecutive_days_overridden", anomaly.consecutiveDaysOverridden());
        // ANOMALY-SUBMISSION-LINK: the submission this anomaly was raised over. Goes through the same
        // gate as every other optional column, so a schema below V43 still takes the insert — losing
        // the link beats losing the anomaly.
        putIfWritable(schemaName, row, "flow_reading_id", anomaly.flowReadingId());

        String sql = String.format("""
                INSERT INTO %s.anomaly_table (%s, created_at)
                VALUES (%s, NOW())
                """, schemaName, String.join(", ", row.keySet()), placeholders(row.size()));
        jdbcTemplate.update(sql, row.values().toArray());
    }

    /** Adds an optional anomaly column when the schema has it and the caller supplied a value. */
    private void putIfWritable(String schemaName, Map<String, Object> row, String column, Object value) {
        if (value != null && columnExists(schemaName, "anomaly_table", column)) {
            row.put(column, value);
        }
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    public Optional<TelemetryReadingRecord> findReadingByCorrelationId(String schemaName, String correlationId) {
        validateSchemaName(schemaName);
        String ocrCorrelationColumn = resolveOcrCorrelationColumn(schemaName);
        boolean hasOcrCorrelationId = ocrCorrelationColumn != null;
        String predicate = hasOcrCorrelationId
                ? "(correlation_id = ? OR " + ocrCorrelationColumn + " = ?)"
                : "correlation_id = ?";
        String sql = String.format("""
                SELECT id, correlation_id, created_by
                FROM %s.flow_reading_table
                WHERE %s
                  AND deleted_at IS NULL
                ORDER BY id DESC
                LIMIT 1
                """, schemaName, predicate);
        Object[] args = hasOcrCorrelationId
                ? new Object[]{correlationId, correlationId}
                : new Object[]{correlationId};
        List<TelemetryReadingRecord> rows = jdbcTemplate.query(sql, (rs, n) ->
                new TelemetryReadingRecord(
                        toLong(rs.getObject("id")),
                        rs.getString("correlation_id"),
                        toLong(rs.getObject("created_by"))
                ), args);
        return rows.stream().findFirst();
    }

    public Optional<TelemetryLatestFlowReadingRecord> findFlowReadingDetailsByCorrelationId(String schemaName,
                                                                                            String correlationId) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String ocrCorrelationColumn = resolveOcrCorrelationColumn(schemaName);
        boolean hasOcrCorrelationId = ocrCorrelationColumn != null;
        String predicate = hasOcrCorrelationId
                ? "(correlation_id = ? OR " + ocrCorrelationColumn + " = ?)"
                : "correlation_id = ?";
        String sql = String.format("""
                SELECT id, scheme_id, created_by, correlation_id, extracted_reading, confirmed_reading, image_url, reading_date, channel_id, %s AS submitted_unit, %s AS reading_time, %s AS quarantine_reason, %s AS ingestion_source, updated_at
                FROM %s.flow_reading_table
                WHERE %s
                  AND deleted_at IS NULL
                ORDER BY reading_date DESC, %s DESC NULLS LAST, id DESC
                LIMIT 1
                """, submittedUnitColumn(schemaName), timeColumn, quarantineReasonColumn(schemaName),
                ingestionSourceColumn(schemaName), schemaName,
                predicate, timeColumn);
        Object[] args = hasOcrCorrelationId
                ? new Object[]{correlationId, correlationId}
                : new Object[]{correlationId};
        List<TelemetryLatestFlowReadingRecord> rows = jdbcTemplate.query(
                sql, (rs, n) -> mapLatestFlowReadingRecord(rs), args);
        return rows.stream().findFirst();
    }

    /**
     * The row a caller has just written, read back by its primary key. Used to republish a stored
     * reading, where {@code correlation_id} will not do: it is not unique (the WhatsApp flows reuse
     * it across rows, V48).
     */
    public Optional<TelemetryLatestFlowReadingRecord> findFlowReadingById(String schemaName, Long readingId) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT id, scheme_id, created_by, correlation_id, extracted_reading, confirmed_reading, image_url, reading_date, channel_id, %s AS submitted_unit, %s AS reading_time, %s AS quarantine_reason, %s AS ingestion_source, updated_at
                FROM %s.flow_reading_table
                WHERE id = ?
                  AND deleted_at IS NULL
                """, submittedUnitColumn(schemaName), timeColumn, quarantineReasonColumn(schemaName),
                ingestionSourceColumn(schemaName), schemaName);
        List<TelemetryLatestFlowReadingRecord> rows = jdbcTemplate.query(
                sql, (rs, n) -> mapLatestFlowReadingRecord(rs), readingId);
        return rows.stream().findFirst();
    }

    /**
     * The ids of the readings stored on {@code channels} between two dates, both inclusive, oldest
     * first. Only rows that hold a reading carry a channel: placeholder, location, meter-change and
     * issue-report rows are inserted with none, so none of them is returned.
     *
     * @param schemeId narrows the result to one scheme; {@code null} returns every scheme's rows
     */
    public List<Long> findFlowReadingIdsForRepublish(String schemaName,
                                                     LocalDate fromDate,
                                                     LocalDate toDate,
                                                     Long schemeId,
                                                     Collection<ReadingChannel> channels) {
        validateSchemaName(schemaName);
        if (channels.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder(String.format("""
                SELECT id
                FROM %s.flow_reading_table
                WHERE reading_date BETWEEN ? AND ?
                  AND channel_id IN (%s)
                  AND deleted_at IS NULL
                """, schemaName, String.join(", ", Collections.nCopies(channels.size(), "?"))));
        List<Object> params = new ArrayList<>(List.of(fromDate, toDate));
        channels.forEach(channel -> params.add(channel.getCode()));
        if (schemeId != null) {
            sql.append(" AND scheme_id = ?");
            params.add(schemeId);
        }
        sql.append(String.format(" ORDER BY reading_date, %s, id", resolveFlowReadingTimeColumn(schemaName)));
        return jdbcTemplate.query(sql.toString(), (rs, n) -> toLong(rs.getObject("id")), params.toArray());
    }

    /**
     * SUPPLY-PLAUSIBILITY: the quarantined BFM readings dated between two dates, both inclusive, oldest
     * first — the order a release assesses them in, since a released reading becomes the baseline of
     * its scheme's next one. Only BFM readings are ever quarantined. Empty on a pre-V40 schema, which
     * cannot mark a row.
     *
     * @param schemeId narrows the result to one scheme; {@code null} returns every scheme's rows
     */
    public List<TelemetryLatestFlowReadingRecord> findQuarantinedReadings(String schemaName,
                                                                         LocalDate fromDate,
                                                                         LocalDate toDate,
                                                                         Long schemeId) {
        validateSchemaName(schemaName);
        if (!columnExists(schemaName, "flow_reading_table", "quarantine_reason")) {
            return List.of();
        }
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        StringBuilder sql = new StringBuilder(String.format("""
                SELECT id, scheme_id, created_by, correlation_id, extracted_reading, confirmed_reading, image_url, reading_date, channel_id, %s AS submitted_unit, %s AS reading_time, quarantine_reason, %s AS ingestion_source, updated_at
                FROM %s.flow_reading_table
                WHERE reading_date BETWEEN ? AND ?
                  AND quarantine_reason <> 0
                  AND COALESCE(channel_id, 1) = ?
                  AND deleted_at IS NULL
                """, submittedUnitColumn(schemaName), timeColumn, ingestionSourceColumn(schemaName), schemaName));
        List<Object> params = new ArrayList<>(List.of(fromDate, toDate, ReadingChannel.BFM.getCode()));
        if (schemeId != null) {
            sql.append(" AND scheme_id = ?");
            params.add(schemeId);
        }
        sql.append(String.format(" ORDER BY reading_date, %s, id", timeColumn));
        return jdbcTemplate.query(sql.toString(), (rs, n) -> mapLatestFlowReadingRecord(rs), params.toArray());
    }

    public Optional<TelemetryFlowReadingDetails> findLatestFlowReadingForDate(String schemaName,
                                                                              Long schemeId,
                                                                              Long operatorId,
                                                                              LocalDate readingDate) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT id, correlation_id, created_by, extracted_reading, confirmed_reading, %s AS submitted_unit
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND created_by = ?
                  AND reading_date = ?
                  AND deleted_at IS NULL
                ORDER BY %s DESC, id DESC
                LIMIT 1
                """, submittedUnitColumn(schemaName), schemaName, timeColumn);
        List<TelemetryFlowReadingDetails> rows = jdbcTemplate.query(sql, (rs, n) ->
                new TelemetryFlowReadingDetails(
                        toLong(rs.getObject("id")),
                        rs.getString("correlation_id"),
                        toLong(rs.getObject("created_by")),
                        rs.getBigDecimal("extracted_reading"),
                        rs.getBigDecimal("confirmed_reading"),
                        rs.getString("submitted_unit")
                ), schemeId, operatorId, readingDate);
        return rows.stream().findFirst();
    }

    /**
     * Locks a scheme's PDU runs on {@code readingDate} until the transaction ends, so the day's total
     * can be checked and written without another transaction changing it in between. Two days whose
     * keys collide only make one of them wait.
     */
    @org.springframework.transaction.annotation.Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void lockPduDay(String schemaName, Long schemeId, LocalDate readingDate) {
        validateSchemaName(schemaName);
        String key = "pdu_day:" + schemaName + ":" + schemeId + ":" + readingDate;
        jdbcTemplate.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                ps -> ps.setString(1, key),
                rs -> null);
    }

    /**
     * The minutes of a scheme's PDU runs on {@code readingDate}, in total, 0 when there are none.
     *
     * @param excludeReadingId a row left out of the total, such as the one a correction replaces;
     *                         null for none
     */
    public BigDecimal sumPduMinutesForDay(String schemaName,
                                          Long schemeId,
                                          LocalDate readingDate,
                                          Long excludeReadingId) {
        validateSchemaName(schemaName);
        StringBuilder sql = new StringBuilder(String.format("""
                SELECT COALESCE(SUM(confirmed_reading), 0)
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND reading_date = ?
                  AND channel_id = ?
                  AND deleted_at IS NULL
                """, schemaName));
        List<Object> params = new ArrayList<>(List.of(schemeId, readingDate, ReadingChannel.PDU.getCode()));
        if (excludeReadingId != null) {
            sql.append(" AND id <> ?");
            params.add(excludeReadingId);
        }
        return jdbcTemplate.queryForObject(sql.toString(), BigDecimal.class, params.toArray());
    }

    /**
     * "Completed" means a value was recorded, which is {@code confirmed_reading > 0} and nothing
     * else — that alone excludes every placeholder, location, meter-change and issue-report row,
     * all of which carry 0. Do not re-add {@code extracted_reading > 0}: it filters nothing extra
     * and hides the rows whose value was never extracted from a photo (hand-typed manual entries
     * and API submissions carrying confirmed_reading both store the 0 sentinel there).
     */
    public Optional<TelemetryReadingRecord> findLatestCompletedReadingForToday(String schemaName,
                                                                                Long schemeId,
                                                                                Long operatorId) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT id, correlation_id, created_by
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND created_by = ?
                  AND reading_date = (now() AT TIME ZONE 'Asia/Kolkata')::date
                  AND confirmed_reading > 0
                  AND deleted_at IS NULL
                ORDER BY %s DESC, id DESC
                LIMIT 1
                """, schemaName, timeColumn);
        List<TelemetryReadingRecord> rows = jdbcTemplate.query(sql, (rs, n) ->
                new TelemetryReadingRecord(
                        toLong(rs.getObject("id")),
                        rs.getString("correlation_id"),
                        toLong(rs.getObject("created_by"))
                ), schemeId, operatorId);
        return rows.stream().findFirst();
    }

    /** "Completed" = {@code confirmed_reading > 0}; see {@link #findLatestCompletedReadingForToday}. */
    public Optional<TelemetryReadingRecord> findLatestCompletedReadingForPreviousDay(String schemaName,
                                                                                      Long schemeId,
                                                                                      Long operatorId) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT id, correlation_id, created_by
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND created_by = ?
                  AND reading_date = ((now() AT TIME ZONE 'Asia/Kolkata') - INTERVAL '1 day')::date
                  AND confirmed_reading > 0
                  AND deleted_at IS NULL
                ORDER BY %s DESC, id DESC
                LIMIT 1
                """, schemaName, timeColumn);
        List<TelemetryReadingRecord> rows = jdbcTemplate.query(sql, (rs, n) ->
                new TelemetryReadingRecord(
                        toLong(rs.getObject("id")),
                        rs.getString("correlation_id"),
                        toLong(rs.getObject("created_by"))
                ), schemeId, operatorId);
        return rows.stream().findFirst();
    }

    public Optional<TelemetryLatestFlowReadingRecord> findLatestFlowReadingByOperator(String schemaName,
                                                                                       Long operatorId) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT id, scheme_id, created_by, correlation_id, extracted_reading, confirmed_reading, image_url, reading_date, channel_id, %s AS submitted_unit, %s AS reading_time, %s AS quarantine_reason, %s AS ingestion_source, updated_at
                FROM %s.flow_reading_table
                WHERE created_by = ?
                  AND deleted_at IS NULL
                ORDER BY reading_date DESC, %s DESC NULLS LAST, id DESC
                LIMIT 1
                """, submittedUnitColumn(schemaName), timeColumn, quarantineReasonColumn(schemaName),
                ingestionSourceColumn(schemaName), schemaName,
                timeColumn);
        List<TelemetryLatestFlowReadingRecord> rows = jdbcTemplate.query(
                sql, (rs, n) -> mapLatestFlowReadingRecord(rs), operatorId);
        return rows.stream().findFirst();
    }

    /** Maps the projection the {@link TelemetryLatestFlowReadingRecord} lookups share. */
    private TelemetryLatestFlowReadingRecord mapLatestFlowReadingRecord(ResultSet rs) throws SQLException {
        return new TelemetryLatestFlowReadingRecord(
                toLong(rs.getObject("id")),
                toLong(rs.getObject("scheme_id")),
                toLong(rs.getObject("created_by")),
                rs.getString("correlation_id"),
                rs.getBigDecimal("extracted_reading"),
                rs.getBigDecimal("confirmed_reading"),
                rs.getString("image_url"),
                rs.getObject("reading_date", LocalDate.class),
                rs.getObject("reading_time", LocalDateTime.class),
                toInteger(rs.getObject("channel_id")),
                rs.getString("submitted_unit"),
                toInteger(rs.getObject("quarantine_reason")),
                toInteger(rs.getObject("ingestion_source")),
                rs.getObject("updated_at", LocalDateTime.class)
        );
    }

    /**
     * The operator's latest reading on the scheme dated before {@code beforeDate}, on any channel: the
     * row the WhatsApp "update previous reading" correction overwrites. "Completed" =
     * {@code confirmed_reading > 0}; see {@link #findLatestCompletedReadingForToday}.
     */
    public Optional<TelemetryLatestFlowReadingRecord> findLatestCompletedFlowReadingBeforeDate(String schemaName,
                                                                                                Long schemeId,
                                                                                                Long operatorId,
                                                                                                LocalDate beforeDate) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT id, scheme_id, created_by, correlation_id, extracted_reading, confirmed_reading, image_url, reading_date, channel_id, %s AS submitted_unit, %s AS reading_time, %s AS quarantine_reason, %s AS ingestion_source, updated_at
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND created_by = ?
                  AND reading_date < ?
                  AND confirmed_reading > 0
                  AND deleted_at IS NULL
                ORDER BY reading_date DESC, %s DESC, id DESC
                LIMIT 1
                """, submittedUnitColumn(schemaName), timeColumn, quarantineReasonColumn(schemaName),
                ingestionSourceColumn(schemaName), schemaName,
                timeColumn);
        List<TelemetryLatestFlowReadingRecord> rows = jdbcTemplate.query(
                sql, (rs, n) -> mapLatestFlowReadingRecord(rs), schemeId, operatorId, beforeDate);
        return rows.stream().findFirst();
    }

    /**
     * "Completed" = {@code confirmed_reading > 0}; see {@link #findLatestCompletedReadingForToday}.
     *
     * <p>BFM rows only, a NULL channel being a legacy BFM row: this picks the row the SO/SDO correction
     * (PATCH {@code yesterday-final-reading}) overwrites, and those screens show BFM readings only.
     */
    public Optional<TelemetryCompletedFlowReading> findLatestCompletedFlowReadingOnDate(String schemaName,
                                                                                        Long schemeId,
                                                                                        LocalDate readingDate) {
        validateSchemaName(schemaName);
        if (schemeId == null || schemeId < 1 || readingDate == null) {
            return Optional.empty();
        }
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT id, correlation_id, created_by, reading_date, confirmed_reading
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND reading_date = ?
                  AND confirmed_reading > 0
                  AND deleted_at IS NULL
                  AND COALESCE(channel_id, 1) = 1
                ORDER BY %s DESC, created_at DESC, id DESC
                LIMIT 1
                """, schemaName, timeColumn);
        List<TelemetryCompletedFlowReading> rows = jdbcTemplate.query(
                sql,
                (rs, n) -> new TelemetryCompletedFlowReading(
                        toLong(rs.getObject("id")),
                        rs.getString("correlation_id"),
                        toLong(rs.getObject("created_by")),
                        rs.getObject("reading_date", LocalDate.class),
                        rs.getBigDecimal("confirmed_reading")
                ),
                schemeId,
                readingDate
        );
        return rows.stream().findFirst();
    }

    /**
     * "Completed" = {@code confirmed_reading > 0}; see {@link #findLatestCompletedReadingForToday}.
     *
     * <p>BFM rows only, as {@link #findLatestCompletedFlowReadingOnDate}: the SO/SDO correction must
     * not overwrite an ELM or PDU reading.
     */
    public Optional<TelemetryCompletedFlowReading> findLatestCompletedFlowReadingForScheme(String schemaName,
                                                                                           Long schemeId) {
        validateSchemaName(schemaName);
        if (schemeId == null || schemeId < 1) {
            return Optional.empty();
        }
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT id, correlation_id, created_by, reading_date, confirmed_reading
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND confirmed_reading > 0
                  AND deleted_at IS NULL
                  AND COALESCE(channel_id, 1) = 1
                ORDER BY %s DESC, created_at DESC, id DESC
                LIMIT 1
                """, schemaName, timeColumn);
        List<TelemetryCompletedFlowReading> rows = jdbcTemplate.query(
                sql,
                (rs, n) -> new TelemetryCompletedFlowReading(
                        toLong(rs.getObject("id")),
                        rs.getString("correlation_id"),
                        toLong(rs.getObject("created_by")),
                        rs.getObject("reading_date", LocalDate.class),
                        rs.getBigDecimal("confirmed_reading")
                ),
                schemeId
        );
        return rows.stream().findFirst();
    }

    public boolean isUserMappedToScheme(String schemaName, Long userId, Long schemeId) {
        validateSchemaName(schemaName);
        if (userId == null || userId < 1 || schemeId == null || schemeId < 1) {
            return false;
        }
        String sql = String.format("""
                SELECT 1
                FROM %s.user_scheme_mapping_table
                WHERE user_id = ?
                  AND scheme_id = ?
                  AND status = 1
                  AND deleted_at IS NULL
                LIMIT 1
                """, schemaName);
        List<Integer> rows = jdbcTemplate.query(sql, (rs, n) -> 1, userId, schemeId);
        return !rows.isEmpty();
    }

    /** "Completed" = {@code confirmed_reading > 0}; see {@link #findLatestCompletedReadingForToday}. */
    public Optional<TelemetryCompletedFlowReading> findLatestCompletedFlowReadingOnDateForUser(String schemaName,
                                                                                               Long schemeId,
                                                                                               Long userId,
                                                                                               LocalDate readingDate) {
        validateSchemaName(schemaName);
        if (schemeId == null || schemeId < 1 || userId == null || userId < 1 || readingDate == null) {
            return Optional.empty();
        }
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT id, correlation_id, created_by, reading_date, confirmed_reading
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND created_by = ?
                  AND reading_date = ?
                  AND confirmed_reading > 0
                  AND deleted_at IS NULL
                ORDER BY %s DESC, created_at DESC, id DESC
                LIMIT 1
                """, schemaName, timeColumn);
        List<TelemetryCompletedFlowReading> rows = jdbcTemplate.query(
                sql,
                (rs, n) -> new TelemetryCompletedFlowReading(
                        toLong(rs.getObject("id")),
                        rs.getString("correlation_id"),
                        toLong(rs.getObject("created_by")),
                        rs.getObject("reading_date", LocalDate.class),
                        rs.getBigDecimal("confirmed_reading")
                ),
                schemeId,
                userId,
                readingDate
        );
        return rows.stream().findFirst();
    }

    /** "Completed" = {@code confirmed_reading > 0}; see {@link #findLatestCompletedReadingForToday}. */
    public Optional<TelemetryCompletedFlowReading> findLatestCompletedFlowReadingBeforeDateForScheme(String schemaName,
                                                                                                      Long schemeId,
                                                                                                      LocalDate beforeDate) {
        validateSchemaName(schemaName);
        if (schemeId == null || schemeId < 1 || beforeDate == null) {
            return Optional.empty();
        }
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT id, correlation_id, created_by, reading_date, confirmed_reading
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND reading_date < ?
                  AND confirmed_reading > 0
                  AND deleted_at IS NULL
                ORDER BY reading_date DESC, %s DESC, id DESC
                LIMIT 1
                """, schemaName, timeColumn);
        List<TelemetryCompletedFlowReading> rows = jdbcTemplate.query(
                sql,
                (rs, n) -> new TelemetryCompletedFlowReading(
                        toLong(rs.getObject("id")),
                        rs.getString("correlation_id"),
                        toLong(rs.getObject("created_by")),
                        rs.getObject("reading_date", LocalDate.class),
                        rs.getBigDecimal("confirmed_reading")
                ),
                schemeId,
                beforeDate
        );
        return rows.stream().findFirst();
    }

    /**
     * Overwrites <em>both</em> extracted_reading and confirmed_reading with the same value. No manual
     * correction may use this: a hand-typed or officer-supplied number is not an extraction, and writing
     * it into extracted_reading destroys the only record of what OCR read off the meter photo and
     * files the row as a "compliant" (extracted == confirmed) submission on the dashboards. Corrections
     * go through {@link #updateConfirmedReading(String, Long, BigDecimal, Long, Integer)} with a
     * {@code SOURCE_MANUAL} provenance marker. Kept only for a caller that genuinely re-states both.
     */
    public void updateReadingValues(String schemaName, Long readingId, BigDecimal readingValue, Long updatedBy) {
        validateSchemaName(schemaName);
        boolean hasPayloadJson = columnExists(schemaName, "flow_reading_table", "payload_json");
        String sql = hasPayloadJson
                ? String.format("""
                        UPDATE %s.flow_reading_table
                        SET extracted_reading = ?,
                            confirmed_reading = ?,
                            payload_json = jsonb_build_object('confirmed_reading', ?, 'extracted_reading', ?),
                            updated_by = ?,
                            updated_at = clock_timestamp()
                        WHERE id = ?
                        """, schemaName)
                : String.format("""
                        UPDATE %s.flow_reading_table
                        SET extracted_reading = ?,
                            confirmed_reading = ?,
                            updated_by = ?,
                            updated_at = clock_timestamp()
                        WHERE id = ?
                        """, schemaName);
        if (hasPayloadJson) {
            jdbcTemplate.update(sql, readingValue, readingValue, readingValue, readingValue, updatedBy, readingId);
        } else {
            jdbcTemplate.update(sql, readingValue, readingValue, updatedBy, readingId);
        }
    }

    public void updateConfirmedReading(String schemaName, Long readingId, BigDecimal confirmedReading, Long updatedBy) {
        updateConfirmedReading(schemaName, readingId, confirmedReading, updatedBy, null);
    }

    /**
     * ROLLOVER-RESOLVE: updates confirmed_reading and, when {@code confirmedReadingSource} is non-null,
     * folds {@code confirmed_reading_source = ?} into the <em>same</em> UPDATE — so a manual confirmation
     * is a single round-trip instead of an UPDATE followed by a separate {@link #applyConfirmedReadingSource}
     * write (this path is on the chatbot confirm hot path, hit by ~every reading). A {@code null} source
     * leaves the provenance column untouched (callers that do not record provenance), and a non-null source
     * is a safe no-op on pre-migration tenants where the column is absent (guarded by columnExists).
     */
    public void updateConfirmedReading(String schemaName, Long readingId, BigDecimal confirmedReading,
                                       Long updatedBy, Integer confirmedReadingSource) {
        updateConfirmedReading(schemaName, readingId, confirmedReading, updatedBy, confirmedReadingSource, null,
                null);
    }

    /**
     * As {@link #updateConfirmedReading(String, Long, BigDecimal, Long, Integer)}, and also sets
     * {@code submitted_unit}, the unit the corrected value arrived in, and {@code reported_via_id}, the
     * channel the correction came through, in the same UPDATE. {@code confirmedReading} is already in
     * the unit it is stored in. A {@code null} unit or channel leaves the column as it is, and each is
     * dropped on a schema that has no column for it (pre-V56 and pre-V61).
     */
    public void updateConfirmedReading(String schemaName, Long readingId, BigDecimal confirmedReading,
                                       Long updatedBy, Integer confirmedReadingSource, String submittedUnit,
                                       ReportingChannel reportedVia) {
        validateSchemaName(schemaName);
        boolean hasPayloadJson = columnExists(schemaName, "flow_reading_table", "payload_json");
        boolean writeSource = confirmedReadingSource != null
                && columnExists(schemaName, "flow_reading_table", "confirmed_reading_source");
        boolean writeUnit = submittedUnit != null
                && columnExists(schemaName, "flow_reading_table", SUBMITTED_UNIT_COLUMN);
        boolean writeReportedVia = reportedVia != null
                && hasReportedViaColumn(schemaName);
        String markerAssignments = (writeSource ? ", confirmed_reading_source = ?" : "")
                + (writeUnit ? ", " + SUBMITTED_UNIT_COLUMN + " = ?" : "")
                + (writeReportedVia ? ", " + REPORTED_VIA_COLUMN + " = ?" : "");
        String sql = hasPayloadJson
                ? String.format("""
                        UPDATE %s.flow_reading_table
                        SET confirmed_reading = ?,
                            payload_json = jsonb_build_object('confirmed_reading', ?, 'extracted_reading', COALESCE(extracted_reading, 0))%s,
                            updated_by = ?,
                            updated_at = clock_timestamp()
                        WHERE id = ?
                        """, schemaName, markerAssignments)
                : String.format("""
                        UPDATE %s.flow_reading_table
                        SET confirmed_reading = ?%s, updated_by = ?, updated_at = clock_timestamp()
                        WHERE id = ?
                        """, schemaName, markerAssignments);
        List<Object> params = new ArrayList<>();
        params.add(confirmedReading);
        if (hasPayloadJson) {
            params.add(confirmedReading);
        }
        if (writeSource) {
            params.add(confirmedReadingSource);
        }
        if (writeUnit) {
            params.add(submittedUnit);
        }
        if (writeReportedVia) {
            params.add(reportedVia.getCode());
        }
        params.add(updatedBy);
        params.add(readingId);
        jdbcTemplate.update(sql, params.toArray());
    }

    public void updateReadingLocation(String schemaName,
                                      Long readingId,
                                      BigDecimal latitude,
                                      BigDecimal longitude,
                                      Long updatedBy) {
        validateSchemaName(schemaName);
        if (!columnExists(schemaName, "flow_reading_table", "latitude")) {
            throw new IllegalStateException("Missing required column " + schemaName + ".flow_reading_table.latitude");
        }
        if (!columnExists(schemaName, "flow_reading_table", "longitude")) {
            throw new IllegalStateException("Missing required column " + schemaName + ".flow_reading_table.longitude");
        }

        String sql = String.format("""
                UPDATE %s.flow_reading_table
                SET latitude = ?,
                    longitude = ?,
                    updated_by = ?,
                    updated_at = clock_timestamp()
                WHERE id = ?
                """, schemaName);
        jdbcTemplate.update(sql, latitude, longitude, updatedBy, readingId);
    }

    public Optional<Long> findLatestPlaceholderFlowReadingIdForDate(String schemaName,
                                                                    Long schemeId,
                                                                    Long operatorId,
                                                                    LocalDate readingDate) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        String sql = String.format("""
                SELECT id
                FROM %s.flow_reading_table
                WHERE scheme_id = ?
                  AND created_by = ?
                  AND reading_date = ?
                  AND deleted_at IS NULL
                  AND COALESCE(extracted_reading, 0) = 0
                  AND COALESCE(confirmed_reading, 0) = 0
                  AND meter_change_reason IS NULL
                  AND issue_report_reason IS NULL
                  AND COALESCE(image_url, '') = ''
                ORDER BY %s DESC, id DESC
                LIMIT 1
                """, schemaName, timeColumn);
        List<Long> rows = jdbcTemplate.query(sql, (rs, n) -> toLong(rs.getObject("id")), schemeId, operatorId, readingDate);
        return rows.stream().findFirst();
    }

    public void updateFlowReadingFromIngestion(String schemaName,
                                               Long readingId,
                                               LocalDateTime readingAt,
                                               BigDecimal extractedReading,
                                               BigDecimal confirmedReading,
                                               String correlationId,
                                               String imageUrl,
                                               String meterChangeReason,
                                               Long updatedBy) {
        updateFlowReadingFromIngestion(schemaName, readingId, readingAt, extractedReading, confirmedReading,
                correlationId, null, imageUrl, meterChangeReason, updatedBy);
    }

    public void updateFlowReadingFromIngestion(String schemaName,
                                               Long readingId,
                                               LocalDateTime readingAt,
                                               BigDecimal extractedReading,
                                               BigDecimal confirmedReading,
                                               String correlationId,
                                               String ocrCorrelationId,
                                               String imageUrl,
                                               String meterChangeReason,
                                               Long updatedBy) {
        updateFlowReadingFromIngestion(schemaName, readingId, readingAt, extractedReading, confirmedReading,
                correlationId, ocrCorrelationId, imageUrl, meterChangeReason, updatedBy, null, null, null);
    }

    /**
     * Writes a reading onto an existing placeholder row, with its {@code channel}, {@code submittedUnit}
     * and {@code reportedVia}, and returns the {@code updated_at} this statement wrote. {@code null} for
     * any of them leaves the column as it is. {@code submittedUnit} is dropped on a pre-V56 schema, and
     * {@code reportedVia} on a pre-V61 schema, that has no column for it.
     */
    public FlowReadingVersion updateFlowReadingFromIngestion(String schemaName,
                                                             Long readingId,
                                                             LocalDateTime readingAt,
                                                             BigDecimal extractedReading,
                                                             BigDecimal confirmedReading,
                                                             String correlationId,
                                                             String ocrCorrelationId,
                                                             String imageUrl,
                                                             String meterChangeReason,
                                                             Long updatedBy,
                                                             ReadingChannel channel,
                                                             String submittedUnit,
                                                             ReportingChannel reportedVia) {
        validateSchemaName(schemaName);
        String timeColumn = resolveFlowReadingTimeColumn(schemaName);
        boolean hasPayloadJson = columnExists(schemaName, "flow_reading_table", "payload_json");
        String ocrCorrelationColumn = resolveOcrCorrelationColumn(schemaName);
        boolean hasOcrCorrelationId = ocrCorrelationColumn != null;
        boolean hasSubmittedUnit = columnExists(schemaName, "flow_reading_table", SUBMITTED_UNIT_COLUMN);
        boolean hasReportedVia = hasReportedViaColumn(schemaName);

        List<Object> params = new ArrayList<>(List.of(
                readingAt, LocalDate.from(readingAt), extractedReading, confirmedReading));
        StringBuilder assignments = new StringBuilder(String.format("""
                %s = ?,
                reading_date = ?,
                extracted_reading = ?,
                confirmed_reading = ?,
                """, timeColumn));
        if (hasPayloadJson) {
            assignments.append("payload_json = jsonb_build_object('confirmed_reading', ?, 'extracted_reading', ?),\n");
            params.add(confirmedReading);
            params.add(extractedReading);
        }
        assignments.append(String.format("""
                correlation_id = CASE
                    WHEN correlation_id IS NULL
                      OR correlation_id = ''
                      OR correlation_id LIKE '%s%%'
                    THEN COALESCE(?, correlation_id)
                    ELSE correlation_id
                END,
                """, SCHEME_SELECTION_CORRELATION_PREFIX));
        params.add(correlationId);
        if (hasOcrCorrelationId) {
            assignments.append(String.format("%1$s = COALESCE(?, %1$s),\n", ocrCorrelationColumn));
            params.add(ocrCorrelationId);
        }
        assignments.append("channel_id = COALESCE(?, channel_id),\n");
        params.add(channel != null ? channel.getCode() : null);
        if (hasSubmittedUnit) {
            assignments.append(String.format("%1$s = COALESCE(?, %1$s),\n", SUBMITTED_UNIT_COLUMN));
            params.add(submittedUnit);
        }
        if (hasReportedVia) {
            assignments.append(String.format("%1$s = COALESCE(?, %1$s),\n", REPORTED_VIA_COLUMN));
            params.add(codeOf(reportedVia));
        }
        assignments.append("""
                image_url = ?,
                meter_change_reason = ?,
                updated_by = ?,
                updated_at = clock_timestamp()
                """);
        params.add(imageUrl != null ? imageUrl : "");
        params.add(meterChangeReason);
        params.add(updatedBy);
        params.add(readingId);

        String sql = String.format("""
                UPDATE %s.flow_reading_table
                SET %s
                WHERE id = ?
                RETURNING updated_at
                """, schemaName, assignments);
        List<LocalDateTime> rows = jdbcTemplate.query(
                sql, (rs, n) -> rs.getObject("updated_at", LocalDateTime.class), params.toArray());
        return new FlowReadingVersion(readingId, rows.stream().findFirst().orElse(null));
    }

    private Optional<TelemetryOperator> findOperatorByPhone(String schemaName, String rawPhoneNumber, String normalizedPhone) {
        validateSchemaName(schemaName);
        if (columnExists(schemaName, "user_table", "phone_number_hash")) {
            Optional<TelemetryOperator> hashMatch = findOperatorByPhoneHash(schemaName, rawPhoneNumber);
            if (hashMatch.isPresent()) {
                return hashMatch;
            }
            if (normalizedPhone != null && !normalizedPhone.isBlank() && !normalizedPhone.equals(rawPhoneNumber)) {
                hashMatch = findOperatorByPhoneHash(schemaName, normalizedPhone);
                if (hashMatch.isPresent()) {
                    return hashMatch;
                }
            }
        }
        String languageColumn = resolveSelectColumn(schemaName, "user_table", "language_id", "NULL::integer AS language_id");
        String sql = String.format("""
                SELECT id, tenant_id, title, email, phone_number, language_id
                FROM %s.user_table
                WHERE phone_number = ?
                   OR regexp_replace(COALESCE(phone_number, ''), '\\\\D', '', 'g') = ?
                LIMIT 1
                """, schemaName);
        sql = sql.replace("language_id", languageColumn);
        List<TelemetryOperator> rows = jdbcTemplate.query(sql, (rs, n) -> mapOperator(rs), rawPhoneNumber, normalizedPhone);
        Optional<TelemetryOperator> directMatch = rows.stream().findFirst();
        if (directMatch.isPresent()) {
            return directMatch;
        }

        String scanSql = String.format("""
                SELECT id, tenant_id, title, email, phone_number, language_id
                FROM %s.user_table
                """, schemaName);
        scanSql = scanSql.replace("language_id", languageColumn);
        List<TelemetryOperator> allRows = jdbcTemplate.query(scanSql, (rs, n) -> mapOperator(rs));
        String normalizedLast10 = normalizeToLast10(normalizedPhone);
        for (TelemetryOperator operator : allRows) {
            String candidate = normalizePhone(operator.phoneNumber());
            if (candidate == null) {
                continue;
            }
            if (candidate.equals(normalizedPhone)) {
                return Optional.of(operator);
            }
            if (normalizedLast10 != null && normalizedLast10.equals(candidate)) {
                return Optional.of(operator);
            }
            String candidateLast10 = normalizeToLast10(candidate);
            if (candidateLast10 != null && candidateLast10.equals(normalizedPhone)) {
                return Optional.of(operator);
            }
            if (normalizedLast10 != null && candidateLast10 != null && candidateLast10.equals(normalizedLast10)) {
                return Optional.of(operator);
            }
        }
        return Optional.empty();
    }

    private Optional<TelemetryOperator> findOperatorByPhoneHash(String schemaName, String phoneNumber) {
        if (phoneNumber == null || phoneNumber.isBlank()) {
            return Optional.empty();
        }
        String languageColumn = resolveSelectColumn(schemaName, "user_table", "language_id", "NULL::integer AS language_id");
        String sql = String.format("""
                SELECT id, tenant_id, title, email, phone_number, language_id
                FROM %s.user_table
                WHERE phone_number_hash = ?
                LIMIT 1
                """, schemaName);
        sql = sql.replace("language_id", languageColumn);
        for (String candidate : buildPhoneCandidates(phoneNumber)) {
            String lookupHash = piiEncryptionService.hmac(candidate);
            List<TelemetryOperator> rows = jdbcTemplate.query(sql, (rs, n) -> mapOperator(rs), lookupHash);
            Optional<TelemetryOperator> match = rows.stream().findFirst();
            if (match.isPresent()) {
                return match;
            }
        }
        return Optional.empty();
    }

    private Optional<TelemetryOperator> findOperatorByPhoneHashValue(String schemaName, String phoneHash) {
        validateSchemaName(schemaName);
        if (phoneHash == null || phoneHash.isBlank()) {
            return Optional.empty();
        }
        if (!columnExists(schemaName, "user_table", "phone_number_hash")) {
            return Optional.empty();
        }
        String languageColumn = resolveSelectColumn(schemaName, "user_table", "language_id", "NULL::integer AS language_id");
        String sql = String.format("""
                SELECT id, tenant_id, title, email, phone_number, language_id
                FROM %s.user_table
                WHERE phone_number_hash = ?
                LIMIT 1
                """, schemaName);
        sql = sql.replace("language_id", languageColumn);
        List<TelemetryOperator> rows = jdbcTemplate.query(sql, (rs, n) -> mapOperator(rs), phoneHash);
        return rows.stream().findFirst();
    }

    private TelemetryOperator mapOperator(ResultSet rs) {
        try {
            return new TelemetryOperator(
                    toLong(rs.getObject("id")),
                    toInteger(rs.getObject("tenant_id")),
                    decryptIfNeeded(rs.getString("title")),
                    decryptIfNeeded(rs.getString("email")),
                    decryptPhoneIfNeeded(rs.getString("phone_number")),
                    toInteger(rs.getObject("language_id"))
            );
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to map operator record", ex);
        }
    }

    private String decryptPhoneIfNeeded(String value) {
        return piiEncryptionService.safeDecrypt(value);
    }

    private String decryptIfNeeded(String value) {
        return piiEncryptionService.safeDecrypt(value);
    }

    private String normalizePhone(String value) {
        if (value == null) {
            return null;
        }
        return value.replaceAll("\\D", "");
    }

    private String normalizeToLast10(String digits) {
        if (digits == null || digits.isBlank()) {
            return null;
        }
        String normalized = digits.replaceAll("\\D", "");
        if (normalized.length() <= 10) {
            return normalized;
        }
        return normalized.substring(normalized.length() - 10);
    }

    private List<String> buildPhoneCandidates(String rawPhone) {
        if (rawPhone == null) {
            return List.of();
        }
        String trimmed = rawPhone.trim();
        if (trimmed.isEmpty()) {
            return List.of();
        }
        List<String> candidates = new ArrayList<>();
        candidates.add(trimmed);
        if (trimmed.startsWith("+") && trimmed.length() > 1) {
            candidates.add(trimmed.substring(1));
        } else if (!trimmed.startsWith("+")) {
            candidates.add("+" + trimmed);
        }

        String normalized = normalizePhone(trimmed);
        if (normalized != null && !normalized.isBlank()) {
            candidates.add(normalized);
            String last10 = normalizeToLast10(normalized);
            if (last10 != null && !last10.equals(normalized)) {
                candidates.add(last10);
            }
            if (normalized.length() == 10) {
                candidates.add("91" + normalized);
                candidates.add("+91" + normalized);
            }
            if (normalized.length() == 12 && normalized.startsWith("91")) {
                candidates.add(normalized.substring(2));
                candidates.add("+91" + normalized.substring(2));
            }
        }

        List<String> deduped = new ArrayList<>();
        for (String candidate : candidates) {
            if (candidate == null || candidate.isBlank()) {
                continue;
            }
            if (!deduped.contains(candidate)) {
                deduped.add(candidate);
            }
        }
        return deduped;
    }

    private void validateSchemaName(String schemaName) {
        SchemaNames.validate(schemaName);
    }

    public void invalidateMetadataCaches() {
        synchronized (metadataCacheLock) {
            tenantSchemasCache = List.of();
            tenantSchemasCacheExpiresAtMs = 0L;
            columnExistsCache.clear();
        }
    }

    /**
     * Whether this tenant schema has {@code reported_via_id} (V61). Only its presence is cached: V61 is
     * applied by tenant-service while this service runs, and a cached absence would drop the channel
     * from every write until it expired, with nothing to backfill it.
     */
    private boolean hasReportedViaColumn(String schemaName) {
        return columnExists(schemaName, "flow_reading_table", REPORTED_VIA_COLUMN, false);
    }

    private boolean columnExists(String schemaName, String tableName, String columnName) {
        return columnExists(schemaName, tableName, columnName, true);
    }

    private boolean columnExists(String schemaName, String tableName, String columnName, boolean cacheAbsence) {
        if (!metadataCacheEnabled || columnExistsCacheTtlMs <= 0L) {
            return queryColumnExists(schemaName, tableName, columnName);
        }
        String cacheKey = schemaName + "." + tableName + "." + columnName;
        long now = System.currentTimeMillis();
        TimedCacheValue<Boolean> cached = columnExistsCache.get(cacheKey);
        if (cached != null && !cached.isExpired(now)) {
            return cached.value();
        }
        boolean exists = queryColumnExists(schemaName, tableName, columnName);
        if (exists || cacheAbsence) {
            columnExistsCache.put(cacheKey, new TimedCacheValue<>(exists, now + columnExistsCacheTtlMs));
        }
        return exists;
    }

    private boolean queryColumnExists(String schemaName, String tableName, String columnName) {
        String sql = """
                SELECT EXISTS (
                    SELECT 1
                    FROM information_schema.columns
                    WHERE table_schema = ?
                      AND table_name = ?
                      AND column_name = ?
                )
                """;
        Boolean exists = jdbcTemplate.queryForObject(sql, Boolean.class, schemaName, tableName, columnName);
        return Boolean.TRUE.equals(exists);
    }

    /**
     * USER-PREFERENCE-TENANT-SCHEMA: every live tenant whose schema exists, for queries that span
     * every tenant and would fail as a whole on a missing schema. A REGISTERED tenant has none until
     * it is onboarded. Read live rather than from the metadata caches, so a tenant provisioned since
     * their last refresh is included.
     */
    public List<TelemetryTenantSchema> findProvisionedTenantSchemas() {
        String sql = """
                SELECT t.id, n.nspname
                FROM common_schema.tenant_master_table t
                JOIN pg_namespace n
                  ON n.nspname = 'tenant_' || lower(trim(t.state_code))
                WHERE t.deleted_at IS NULL
                ORDER BY n.nspname
                """;
        return jdbcTemplate.query(sql,
                (rs, n) -> new TelemetryTenantSchema(rs.getInt("id"), rs.getString("nspname")));
    }

    private List<String> getTenantSchemasCached() {
        if (!metadataCacheEnabled || tenantSchemaListCacheTtlMs <= 0L) {
            return queryTenantSchemas();
        }
        long now = System.currentTimeMillis();
        if (now < tenantSchemasCacheExpiresAtMs) {
            return tenantSchemasCache;
        }
        synchronized (metadataCacheLock) {
            long refreshedNow = System.currentTimeMillis();
            if (refreshedNow < tenantSchemasCacheExpiresAtMs) {
                return tenantSchemasCache;
            }
            List<String> refreshed = queryTenantSchemas();
            tenantSchemasCache = refreshed;
            tenantSchemasCacheExpiresAtMs = refreshedNow + tenantSchemaListCacheTtlMs;
            return refreshed;
        }
    }

    private List<String> queryTenantSchemas() {
        String schemaSql = """
                SELECT nspname
                FROM pg_namespace
                WHERE nspname LIKE 'tenant_%'
                ORDER BY nspname
                """;
        return jdbcTemplate.query(schemaSql, (rs, n) -> rs.getString("nspname"));
    }

    private String resolveSelectColumn(String schemaName, String tableName, String columnName, String fallbackExpression) {
        return columnExists(schemaName, tableName, columnName) ? columnName : fallbackExpression;
    }

    /**
     * flow_reading_table time column differs across tenant schema versions:
     * - legacy: reading_at
     * - newer:  observation_time (NOT NULL)
     *
     * Prefer observation_time when available to satisfy NOT NULL constraints and keep ordering consistent.
     */
    private String resolveFlowReadingTimeColumn(String schemaName) {
        return columnExists(schemaName, "flow_reading_table", "observation_time") ? "observation_time" : "reading_at";
    }

    private Optional<String> findSchemaByTenantId(Integer tenantId) {
        String sql = """
                SELECT state_code
                FROM common_schema.tenant_master_table
                WHERE id = ?
                LIMIT 1
                """;
        List<String> rows = jdbcTemplate.query(sql, (rs, n) -> rs.getString("state_code"), tenantId);
        return rows.stream()
                .filter(code -> code != null && !code.isBlank())
                .map(code -> "tenant_" + code.trim().toLowerCase())
                .findFirst();
    }

    public Integer findTenantIdBySchemaName(String schemaName) {
        validateSchemaName(schemaName);
        if (schemaName == null || schemaName.isBlank() || !schemaName.startsWith("tenant_")) {
            return null;
        }
        String stateCode = schemaName.substring("tenant_".length()).trim();
        if (stateCode.isBlank()) {
            return null;
        }
        String sql = """
                SELECT id
                FROM common_schema.tenant_master_table
                WHERE lower(state_code) = lower(?)
                  AND deleted_at IS NULL
                LIMIT 1
                """;
        List<Integer> rows = jdbcTemplate.query(sql, (rs, n) -> toInteger(rs.getObject("id")), stateCode);
        return rows.stream().findFirst().orElse(null);
    }

    public Long findUserIdByEmail(String schemaName, String email) {
        validateSchemaName(schemaName);
        if (email == null || email.isBlank()) {
            return null;
        }
        String sql = String.format("""
                SELECT id
                FROM %s.user_table
                WHERE lower(email) = lower(?)
                LIMIT 1
                """, schemaName);
        List<Long> rows = jdbcTemplate.query(sql, (rs, n) -> toLong(rs.getObject("id")), email.trim());
        return rows.stream().findFirst().orElse(null);
    }

    /**
     * The live, active user whose {@code uuid} is {@code uuid}. user-service overwrites {@code uuid}
     * with the Keycloak user id at provisioning, so this resolves the holder of a staff token from its
     * subject. An officer deactivated since the token was issued resolves to nothing.
     */
    public Optional<Long> findUserIdByUuid(String schemaName, String uuid) {
        validateSchemaName(schemaName);
        if (uuid == null || uuid.isBlank()) {
            return Optional.empty();
        }
        String sql = String.format("""
                SELECT id
                FROM %s.user_table
                WHERE uuid = ?
                  AND status = 1
                  AND deleted_at IS NULL
                LIMIT 1
                """, schemaName);
        List<Long> rows = jdbcTemplate.query(sql, (rs, n) -> toLong(rs.getObject("id")), uuid.trim());
        return rows.stream().findFirst();
    }

    private Long toLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        throw new IllegalArgumentException("Expected numeric DB value, got: " + value.getClass().getName());
    }

    private Integer toInteger(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        throw new IllegalArgumentException("Expected numeric DB value, got: " + value.getClass().getName());
    }

    private record TimedCacheValue<T>(T value, long expiresAtMs) {
        private boolean isExpired(long nowMs) {
            return nowMs >= expiresAtMs;
        }
    }
}
