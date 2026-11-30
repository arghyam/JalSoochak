-- Minimal schema for Testcontainers-backed repository tests.
-- Mirrors only the columns the queries under test touch (see create_tenant_schema() in
-- backend/database/V27__fix_create_tenant_schema_missing_pii_columns.sql for the real DDL).

CREATE SCHEMA IF NOT EXISTS common_schema;

CREATE TABLE common_schema.user_type_master_table (
    id      SERIAL       PRIMARY KEY,
    c_name  VARCHAR(255) NOT NULL UNIQUE
);

INSERT INTO common_schema.user_type_master_table (id, c_name)
VALUES (1, 'PUMP_OPERATOR'),
       (2, 'SECTION_OFFICER');

-- Tenant schema on the current migration level (user_table has language_id).
CREATE SCHEMA IF NOT EXISTS tenant_as;

CREATE TABLE tenant_as.user_table (
    id           SERIAL    PRIMARY KEY,
    uuid         VARCHAR(36) NOT NULL UNIQUE DEFAULT gen_random_uuid()::TEXT,
    tenant_id    INTEGER   NOT NULL,
    title        TEXT      NOT NULL,
    email        VARCHAR(255),
    user_type    INTEGER   NOT NULL,
    phone_number TEXT      NOT NULL,
    status       INTEGER   NOT NULL,
    language_id  INTEGER,
    deleted_at   TIMESTAMP
);

CREATE TABLE tenant_as.user_scheme_mapping_table (
    id         SERIAL    PRIMARY KEY,
    user_id    INTEGER   NOT NULL,
    scheme_id  INTEGER   NOT NULL,
    status     INTEGER   NOT NULL,
    deleted_at TIMESTAMP
);

-- Tenant schema still on a pre-language_id migration level, to exercise the NULL::integer fallback.
CREATE SCHEMA IF NOT EXISTS tenant_zz;

CREATE TABLE tenant_zz.user_table (
    id           SERIAL    PRIMARY KEY,
    tenant_id    INTEGER   NOT NULL,
    title        TEXT      NOT NULL,
    email        VARCHAR(255),
    user_type    INTEGER   NOT NULL,
    phone_number TEXT      NOT NULL,
    status       INTEGER   NOT NULL,
    deleted_at   TIMESTAMP
);

CREATE TABLE tenant_zz.user_scheme_mapping_table (
    id         SERIAL    PRIMARY KEY,
    user_id    INTEGER   NOT NULL,
    scheme_id  INTEGER   NOT NULL,
    status     INTEGER   NOT NULL,
    deleted_at TIMESTAMP
);

-- ── SUPPLY-PLAUSIBILITY (V40) ───────────────────────────────────────────────
-- Schemes and flow readings, for the quarantine baseline-exclusion tests.
-- tenant_as is on the current migration level (flow_reading_table has
-- quarantine_reason); tenant_zz predates V40 and must keep the legacy SQL.

-- LOCATION-AFFINITY: latitude/longitude are present on tenant_as (V6/V7/V30 level) and absent on
-- tenant_zz below, so the repository's column probes are exercised both ways — the boundary check
-- must degrade to "no location" on an unmigrated schema rather than fail the reading.
CREATE TABLE tenant_as.scheme_master_table (
    id               SERIAL   PRIMARY KEY,
    fhtc_count       INTEGER  NOT NULL DEFAULT 0,
    planned_fhtc     INTEGER  NOT NULL DEFAULT 0,
    house_hold_count INTEGER  NOT NULL DEFAULT 0,
    latitude         DOUBLE PRECISION,
    longitude        DOUBLE PRECISION,
    -- V54, an input to the ELM and PDU formulas.
    k_factor         FLOAT
);

CREATE TABLE tenant_as.flow_reading_table (
    id                SERIAL       PRIMARY KEY,
    scheme_id         INTEGER      NOT NULL,
    reading_at        TIMESTAMP    NOT NULL,
    reading_date      DATE         NOT NULL,
    extracted_reading NUMERIC      NOT NULL,
    confirmed_reading NUMERIC      NOT NULL,
    correlation_id    VARCHAR(255) NOT NULL,
    -- Written by every insert, so createFlowReading can run against this table.
    quantity          NUMERIC,
    channel_id        INTEGER,
    image_url         TEXT DEFAULT '',
    created_by        INTEGER      NOT NULL,
    created_at        TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_by        INTEGER,
    updated_at        TIMESTAMP    NOT NULL DEFAULT NOW(),
    quarantine_reason SMALLINT     NOT NULL DEFAULT 0,
    latitude          DOUBLE PRECISION,
    longitude         DOUBLE PRECISION,
    -- V9/V11. Part of the placeholder-row predicate, so the same-day reuse that the location
    -- boundary check depends on cannot be exercised for real without them.
    meter_change_reason  TEXT,
    issue_report_reason  TEXT,
    -- V56. Absent on tenant_zz, so the insert's column probe is exercised both ways.
    submitted_unit    VARCHAR(16),
    -- V61. Absent on tenant_zz, as submitted_unit is.
    reported_via_id   INTEGER,
    -- V31. Absent on tenant_zz, as submitted_unit is.
    ingestion_source  SMALLINT     NOT NULL DEFAULT 0,
    deleted_at        TIMESTAMP
);

CREATE TABLE tenant_zz.scheme_master_table (
    id               SERIAL   PRIMARY KEY,
    fhtc_count       INTEGER  NOT NULL DEFAULT 0,
    planned_fhtc     INTEGER  NOT NULL DEFAULT 0,
    house_hold_count INTEGER  NOT NULL DEFAULT 0
);

CREATE TABLE tenant_zz.flow_reading_table (
    id                SERIAL       PRIMARY KEY,
    scheme_id         INTEGER      NOT NULL,
    reading_at        TIMESTAMP    NOT NULL,
    reading_date      DATE         NOT NULL,
    extracted_reading NUMERIC      NOT NULL,
    confirmed_reading NUMERIC      NOT NULL,
    correlation_id    VARCHAR(255) NOT NULL,
    -- The columns every insert writes, which a pre-V40 schema already had (V9/V11 for the reasons).
    quantity          NUMERIC,
    channel_id        INTEGER,
    meter_change_reason  TEXT,
    issue_report_reason  TEXT,
    image_url         TEXT DEFAULT '',
    created_by        INTEGER      NOT NULL,
    created_at        TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_by        INTEGER,
    updated_at        TIMESTAMP    NOT NULL DEFAULT NOW(),
    deleted_at        TIMESTAMP
);

-- ── Anomalies ───────────────────────────────────────────────────────────────
-- tenant_as is on the current level: the V8/V30 shape, with the structured columns
-- (see create_tenant_schema() in V30__add_reports_and_data_versions_per_tenant.sql).

CREATE TABLE tenant_as.anomaly_table (
    id                          SERIAL       PRIMARY KEY,
    uuid                        VARCHAR(36)  NOT NULL UNIQUE DEFAULT gen_random_uuid()::TEXT,
    user_id                     INTEGER      NOT NULL,
    scheme_id                   INTEGER      NOT NULL,
    type                        INTEGER      NOT NULL,
    reason                      TEXT,
    ai_reading                  NUMERIC,
    ai_confidence_percentage    NUMERIC,
    overridden_reading          NUMERIC,
    retries                     INTEGER      DEFAULT 0,
    previous_reading            NUMERIC,
    previous_reading_date       TIMESTAMP,
    consecutive_days_overridden INTEGER      DEFAULT 0,
    remarks                     TEXT,
    resolved_by                 INTEGER,
    resolved_at                 TIMESTAMP,
    created_at                  TIMESTAMP    NOT NULL DEFAULT NOW(),
    status                      INTEGER      NOT NULL,
    deleted_at                  TIMESTAMP,
    deleted_by                  INTEGER,
    -- ANOMALY-SUBMISSION-LINK (V43): the submission this anomaly was raised over, NULL for the
    -- types that have no submission behind them. ON DELETE SET NULL so a hard-deleted reading
    -- costs the link, never the anomaly.
    flow_reading_id             INTEGER      REFERENCES tenant_as.flow_reading_table(id) ON DELETE SET NULL
);

-- tenant_zz predates V8: the reason column is still called detail and none of the
-- structured columns exist yet. The insert must degrade to what is there.
CREATE TABLE tenant_zz.anomaly_table (
    id         SERIAL    PRIMARY KEY,
    user_id    INTEGER   NOT NULL,
    scheme_id  INTEGER   NOT NULL,
    type       INTEGER   NOT NULL,
    detail     TEXT,
    status     INTEGER   NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT NOW()
);

-- ── ELM and PDU calculation inputs (V53) ─────────────────────────────────────
-- The pumps a scheme's ELM and PDU readings are converted to litres with.

CREATE TABLE tenant_as.asset_pump_registry_table (
    id                       SERIAL      PRIMARY KEY,
    scheme_id                INTEGER     NOT NULL,
    status                   INTEGER     NOT NULL,
    pump_discharge_capacity  FLOAT,
    pump_efficiency          FLOAT,
    pump_head                FLOAT,
    motor_power              FLOAT,
    motor_power_unit         VARCHAR(20),
    motor_efficiency         FLOAT,
    units_consumed_per_hour  FLOAT,
    power_factor             FLOAT,
    deleted_at               TIMESTAMP
);
