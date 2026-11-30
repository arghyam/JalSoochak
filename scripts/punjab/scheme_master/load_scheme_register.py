"""Load the schemes the register check finds eligible, with their pumps and the LGD villages and panchayats they need.

    tenant DB     tenant_<state_code>.lgd_location_master_table          new panchayats and villages
                  tenant_<state_code>.scheme_master_table                the schemes
                  tenant_<state_code>.scheme_lgd_mapping_table           each scheme's villages
                  tenant_<state_code>.scheme_department_mapping_table    each scheme's sub-division
                  tenant_<state_code>.asset_pump_registry_table          each scheme's pump set
    analytics DB  analytics_schema.dim_lgd_location_table                the new panchayats and villages (no geom)
                  analytics_schema.dim_scheme_table                      the schemes' rows

What loads is decided by ``check_scheme_register.py``, run here on the inputs its report was made from: every
scheme ELIGIBLE, ELIGIBLE_AFTER_LGD_ADDITION or ELIGIBLE_PARTIAL_VILLAGES (the last with its resolved villages
only), except the state scheme ids in ``HELD_BACK``. A new village or panchayat (LGD_Additions, ADDABLE) is
inserted ACTIVE under the panchayat or block the report shows; one that is already there under that parent is
used as it is. A name typed in one case ('ishanpur', 'SAHIBPURA') is titled as the LGD master is ('Ishanpur').

A scheme is skipped, untouched, when a live scheme already has its state scheme id (trimmed, case ignored): a
re-run inserts nothing twice, and a scheme loaded another way keeps its villages, operators and readings. Register
rows sharing a state scheme id are loaded together, as separate schemes.

Each new scheme gets:
    scheme_master_table    ids and name; fhtc_count = achieved FHTC, planned_fhtc = planned; house_hold_count 0;
                           work and operating status codes; coordinates when both are a valid latitude and
                           longitude, inside Punjab or not; channel_id, k_factor and state_scheme_code NULL, as
                           after a UI upload (the operator picks the channel in the chatbot; a NULL k_factor means 1)
    mappings               one per distinct village and one to its sub-division, with the level labels the UI
                           upload writes ('6', 'sub_division'; nothing reads them)
    one pump row           ACTIVE, holding the pump set's totals: discharge (L/min), units per hour (kWh) and BHP
                           (motor_power, unit 'bHP' as the register gives it) summed over a cell's '&' values, the
                           head (m) averaged. Analytics averages a scheme's pumps, so one row of totals keeps the
                           ELM F1/F2 and PDU volumes right for a multi-pump scheme
created_by/updated_by is ``--actor-user-id``, else the tenant's only live STATE_ADMIN (user_table). A pump row's
created_by stays NULL: its key points at common_schema.tenant_admin_user_master_table. When schemes are inserted,
the SCHEME and SCHEME_MAPPING data versions are bumped, so cached scheme report downloads are rebuilt.

Analytics gets the rows scheme-service's SCHEME_MAPPINGS_REPLACED event would give it, written with that consumer's
SQL (analytics-service DimSchemeWriteRepository) from the tenant rows, for every register scheme live with its
state and centre scheme ids: one row per village and sub-division pair. A later analytics resync writes the same
rows. Its Redis caches are not cleared.

Dry run by default: both transactions are rolled back after the report. ``--commit`` commits the tenant DB, then the
analytics DB; a re-run is safe if the second commit fails (it skips the schemes and rewrites their analytics rows).

Connections come from the environment only (libpq URI or key=value DSN; both may name the same DB):
    TENANT_DB_URL      database holding common_schema and tenant_<state_code>
    ANALYTICS_DB_URL   database holding analytics_schema

Usage (needs openpyxl and psycopg2), from this directory:
    python load_scheme_register.py --register ../output/punjab_scheme_register_combined_ludhiana.xlsx \
        --lgd-workbook ../output/punjab_lgd_master_ludhiana.xlsx \
        --dept-workbook ../output/punjab_dept_master_ludhiana.xlsx [--actor-user-id N] [--commit]
"""

from __future__ import annotations

import argparse
import os
import re
import sys
import uuid
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from statistics import fmean
from typing import Optional

import psycopg2
from psycopg2 import sql
from psycopg2.extras import execute_values

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "lgd_master"))
sys.path.insert(0, str(HERE))
import check_scheme_register as check  # noqa: E402  (puts dept_master on the path)
from build_dept_master_sheet import load_aliases, title_key  # noqa: E402
from build_lgd_master_sheet import parse_lgd_code  # noqa: E402
from load_lgd_master import LoadError, _level_title, _lgd_code_unique_indexes, _resolve_tenant  # noqa: E402

ACTIVE = 1
REGION_TYPE_LGD, REGION_TYPE_DEPARTMENT = 1, 2
STATE, BLOCK, PANCHAYAT, VILLAGE = 1, 3, 4, 5
LGD_LEVELS = (1, 2, 3, 4, 5)
LGD_LEVEL_NAMES = check.Ingested.LEVEL_NAMES
SUB_DIVISION = check.SUB_DIVISION_LEVEL
ANALYTICS_LEVELS = 6
PAGE_SIZE = 500
APPLICATION_NAME = "scheme-register-loader"
INT_MAX = 2**31 - 1

LOADED_STATUSES = (check.ELIGIBLE, check.ELIGIBLE_PENDING_LGD, check.ELIGIBLE_PARTIAL)
MATCHED = (check.BY_CODE, check.BY_NAME)

# State scheme id (casefolded) → why its rows are not loaded.
HELD_BACK = {
    "tw4724": "r133 and r134 are one scheme (same centre id, pump and village) with different FHTC; held until the "
              "field team says which is right",
}

# scheme-service SchemeWorkStatus / SchemeOperatingStatus: label → stored code.
WORK_STATUS_CODES = {"Ongoing": 1, "Completed": 2, "Not Started": 3, "Handed Over": 4}
OPERATING_STATUS_CODES = {"Non-Operative": 0, "Operative": 1, "Partially Operative": 2}
LGD_MAPPING_LEVEL = "6"
DEPARTMENT_MAPPING_LEVEL = "sub_division"
MOTOR_POWER_UNIT = "bHP"
REPORT_RESOURCE_TYPES = ["SCHEME", "SCHEME_MAPPING"]

TENANT_TABLES = ("location_config_master_table", "lgd_location_master_table", "department_location_master_table",
                 "user_table", "scheme_master_table", "scheme_lgd_mapping_table", "scheme_department_mapping_table",
                 "asset_pump_registry_table", "data_versions_table")
PUMP_COLUMNS = ("scheme_id", "status", "pump_discharge_capacity", "pump_head", "motor_power", "motor_power_unit",
                "units_consumed_per_hour")

LgdKey = tuple[int, str]  # (level, lgd_code)


def java_string_hash(s: str) -> int:
    h = 0
    for ch in s:
        h = (31 * h + ord(ch)) & 0xFFFFFFFF
    return h - (1 << 32) if h > INT_MAX else h


def java_objects_hash(*values: int) -> int:
    h = 1
    for v in values:
        h = (31 * h + v) & 0xFFFFFFFF
    return h - (1 << 32) if h > INT_MAX else h


# analytics-service DimSchemeWriteRepository: the constraint its upsert names, and its advisory-lock namespace.
DIM_SCHEME_CONSTRAINT = "uq_dim_scheme_tenant_scheme_parent_lgd_dept"
DIM_SCHEME_LOCK_NAMESPACE = java_string_hash("analytics_schema.dim_scheme_table")


# ── plan ────────────────────────────────────────────────────────────────────

@dataclass
class NewPlace:
    level: int
    code: str
    title: str
    parent: LgdKey
    refs: list[str] = field(default_factory=list)

    @property
    def key(self) -> LgdKey:
        return self.level, self.code


@dataclass(frozen=True)
class Pump:
    discharge_lpm: float
    units_per_hour: float
    head_m: Optional[float]
    motor_power: Optional[float]


@dataclass
class SchemeRow:
    ref: str
    state_id: str
    centre_id: str
    name: str
    planned: int
    achieved: int
    work_status: int
    operating_status: int
    lat: Optional[float]
    lon: Optional[float]
    coordinates_left_out: Optional[str]
    sub_division_title: str
    villages: list[str]                  # village LGD codes, distinct, in register order
    villages_left_out: list[str]         # a partial scheme's villages that didn't resolve
    pump: Pump
    pump_count: int
    uuid: str = field(default_factory=lambda: str(uuid.uuid4()))

    @property
    def state_key(self) -> str:
        return self.state_id.strip().casefold()


@dataclass
class Plan:
    state_lgd_code: str
    schemes: list[SchemeRow]
    held: list[tuple[str, str, str]]     # (ref, state id, reason)
    additions: dict[LgdKey, NewPlace]
    statuses: Counter


def lgd_title(name: str) -> str:
    """A register name as the LGD master writes titles: one typed in a single case gets capitalised words, its
    bracketed parts kept ('KOTLI (DS)' → 'Kotli (DS)')."""
    if name != name.upper() and name != name.lower():
        return name
    return "".join(part if part.startswith("(") else part.title() for part in re.split(r"(\([^)]*\))", name))


def build_plan(schemes: list[check.Scheme], ingested: check.Ingested) -> Plan:
    states = list(ingested.by_level[STATE].values())
    if len(states) != 1:
        raise LoadError(f"The LGD workbook needs exactly one READY state, has {len(states)}")
    plan = Plan(states[0].code, [], [], {}, Counter())
    problems: list[str] = []

    def add(place: NewPlace) -> None:
        known = plan.additions.setdefault(place.key, place)
        if known is not place and (known.title, known.parent) != (place.title, place.parent):
            problems.append(f"new {LGD_LEVEL_NAMES[place.level]} {place.code}: {known.title!r} under {known.parent} "
                            f"({', '.join(known.refs)}) but {place.title!r} under {place.parent} ({place.refs[0]})")
        elif known is not place:
            known.refs += place.refs

    for s in schemes:
        if s.status not in LOADED_STATUSES:
            continue
        reason = HELD_BACK.get((s.state_id or "").casefold())
        if reason:
            plan.held.append((s.ref, s.state_id, reason))
            continue
        plan.statuses[s.status] += 1

        villages, left_out = [], []
        for p in s.villages:
            if p.resolution in MATCHED:
                code = p.village.code
            elif p.resolution == check.ADDABLE:
                code = p.code
                if p.new_panchayat:
                    add(NewPlace(PANCHAYAT, p.parent_code, lgd_title(p.parent_title), (BLOCK, p.block.code), [s.ref]))
                add(NewPlace(VILLAGE, p.code, lgd_title(p.name), (PANCHAYAT, p.parent_code), [s.ref]))
            else:
                left_out.append(p.code or p.name or "?")
                continue
            if code not in villages:
                villages.append(code)

        lat, lon, left_out_coordinates = s.lat, s.lon, None
        if lat is None or lon is None:
            lat = lon = None
            left_out_coordinates = s.coordinate_note or "no usable coordinates"

        if not villages or s.sub_division_title is None or len(s.discharge) == 0 or len(s.units) == 0:
            problems.append(f"{s.ref}: {s.status} but has no village, sub-division, discharge or units")
            continue
        if int(s.centre_id) > INT_MAX:
            problems.append(f"{s.ref}: centre scheme id {s.centre_id} doesn't fit analytics' integer column")
        if max(len(s.state_id), len(s.centre_id), len(s.name)) > 255:
            problems.append(f"{s.ref}: an id or the name is longer than 255 characters")
        plan.schemes.append(SchemeRow(
            s.ref, s.state_id, s.centre_id, s.name, s.planned, s.achieved, WORK_STATUS_CODES[s.work_status],
            OPERATING_STATUS_CODES[s.operating_status], lat, lon, left_out_coordinates, s.sub_division_title,
            villages, left_out,
            Pump(sum(s.discharge), sum(s.units), fmean(s.head) if s.head else None, sum(s.bhp) if s.bhp else None),
            s.pump_count))
    if problems:
        raise LoadError("The register's eligible rows are not loadable:\n  " + "\n  ".join(problems[:20]))
    return plan


def read_plan(args: argparse.Namespace) -> Plan:
    ingested = check.Ingested(check.load_lgd_workbook(args.lgd_workbook),
                              check.load_sub_division_titles(args.dept_workbook))
    schemes = check.read_register(args.register)
    check.run(schemes, load_aliases(args.aliases), ingested)
    return build_plan(schemes, ingested)


# ── tenant DB ───────────────────────────────────────────────────────────────

@dataclass
class LgdRow:
    id: int
    level: int
    code: str
    title: str
    parent_id: Optional[int]


@dataclass
class TenantLoad:
    tenant_id: int
    state_code: str
    schema: str
    actor: int
    actor_type: str
    level_titles: dict[int, str] = field(default_factory=dict)
    lgd_rows: dict[int, LgdRow] = field(default_factory=dict)              # live rows by id, inserts included
    added_lgd: dict[LgdKey, tuple[int, bool]] = field(default_factory=dict)  # → (id, inserted now)
    title_differs: list[str] = field(default_factory=list)
    inserted: list[tuple[SchemeRow, int]] = field(default_factory=list)
    present: list[tuple[SchemeRow, list[tuple[int, str, str]]]] = field(default_factory=list)
    counts: Counter = field(default_factory=Counter)
    analytics_scheme_ids: list[int] = field(default_factory=list)
    details: list[tuple] = field(default_factory=list)
    villages: dict[int, list[tuple]] = field(default_factory=dict)
    sub_divisions: dict[int, list[tuple]] = field(default_factory=dict)
    lgd_levels: dict[int, list[Optional[int]]] = field(default_factory=dict)


def _t(schema: str, table: str) -> sql.Composed:
    return sql.SQL("{}.{}").format(sql.Identifier(schema), sql.Identifier(table))


def _check_tables(cur, schema: str) -> None:
    missing = []
    for table in TENANT_TABLES:
        cur.execute("SELECT to_regclass(%s)", (f'"{schema}".{table}',))
        if cur.fetchone()[0] is None:
            missing.append(table)
    if missing:
        raise LoadError(f"{schema} has no {', '.join(missing)}")
    cur.execute("SELECT column_name FROM information_schema.columns WHERE table_schema = %s AND table_name = %s",
                (schema, "asset_pump_registry_table"))
    absent = set(PUMP_COLUMNS) - {name for (name,) in cur.fetchall()}
    if absent:
        raise LoadError(f"{schema}.asset_pump_registry_table has no {', '.join(sorted(absent))} (V53 not applied?)")


def _resolve_actor(cur, schema: str, actor_id: Optional[int]) -> tuple[int, str]:
    cur.execute(sql.SQL("""
        SELECT u.id, COALESCE(t.c_name, '?')
        FROM {} u LEFT JOIN common_schema.user_type_master_table t ON t.id = u.user_type
        WHERE u.deleted_at IS NULL AND (u.id = %s OR (%s IS NULL AND lower(t.c_name) = 'state_admin'))
        ORDER BY u.id
    """).format(_t(schema, "user_table")), (actor_id, actor_id))
    found = cur.fetchall()
    if actor_id is not None and not found:
        raise LoadError(f"{schema}.user_table has no live user {actor_id}")
    if actor_id is None and len(found) != 1:
        raise LoadError(f"{schema}.user_table has {len(found)} live STATE_ADMIN users "
                        f"({', '.join(str(i) for i, _ in found)}); choose one with --actor-user-id")
    return found[0]


def _config_ids(cur, schema: str, region_type: int, levels) -> dict[int, tuple[int, object]]:
    cur.execute(sql.SQL("SELECT id, level, level_name FROM {} WHERE region_type = %s AND deleted_at IS NULL")
                .format(_t(schema, "location_config_master_table")), (region_type,))
    configs: dict[int, list] = defaultdict(list)
    for config_id, level, level_name in cur.fetchall():
        configs[level].append((config_id, level_name))
    bad = [level for level in levels if len(configs.get(level, [])) != 1]
    if bad:
        raise LoadError(f"{schema}.location_config_master_table needs exactly one region_type {region_type} row "
                        f"for levels {bad}")
    return {level: configs[level][0] for level in levels}


def _location_levels(cur, schema: str, table: str, config_column: str, ids: list[int]) -> dict[int, list]:
    """Each location's level 1–6 ancestor ids, as scheme-service's findMappedLocationsByScheme reads them."""
    if not ids:
        return {}
    levels = sql.SQL(", ").join(
        sql.SQL("MAX(a.ancestor_id) FILTER (WHERE lc.level = {0}) AS {1}").format(sql.Literal(k),
                                                                                    sql.Identifier(f"level_{k}_id"))
        for k in range(1, ANALYTICS_LEVELS + 1))
    cur.execute(sql.SQL("""
        WITH RECURSIVE ancestry AS (
            SELECT loc.id AS location_id, loc.id AS ancestor_id, loc.parent_id, loc.{config} AS config_id, 1 AS depth
            FROM {table} loc
            WHERE loc.id = ANY(%s)
            UNION ALL
            SELECT a.location_id, parent.id, parent.parent_id, parent.{config}, a.depth + 1
            FROM ancestry a
            JOIN {table} parent ON parent.id = a.parent_id
            WHERE a.depth < 6
        )
        SELECT a.location_id, {levels}
        FROM ancestry a
        JOIN {configs} lc ON lc.id = a.config_id
        GROUP BY a.location_id
    """).format(config=sql.Identifier(config_column), table=_t(schema, table), levels=levels,
                configs=_t(schema, "location_config_master_table")), (ids,))
    return {row[0]: list(row[1:]) for row in cur.fetchall()}


def _mapped(cur, schema: str, mapping_table: str, location_column: str, location_table: str, config_column: str,
            scheme_ids: list[int]) -> dict[int, list[tuple]]:
    """scheme id → [(location id, level 1–6 ids)], as the SCHEME_MAPPINGS_REPLACED event carries them."""
    cur.execute(sql.SQL("SELECT DISTINCT scheme_id, {} FROM {} WHERE deleted_at IS NULL AND scheme_id = ANY(%s) "
                        "ORDER BY 1, 2").format(sql.Identifier(location_column), _t(schema, mapping_table)),
                (scheme_ids,))
    pairs = cur.fetchall()
    levels = _location_levels(cur, schema, location_table, config_column, sorted({loc for _, loc in pairs}))
    out: dict[int, list[tuple]] = defaultdict(list)
    for scheme_id, location_id in pairs:
        out[scheme_id].append((location_id, *levels.get(location_id, [None] * ANALYTICS_LEVELS)))
    return out


def _add_lgd(cur, conn, load: TenantLoad, plan: Plan, live: dict[LgdKey, list[LgdRow]], config_ids) -> None:
    table = _t(load.schema, "lgd_location_master_table")
    ids = {key: rows[0].id for key, rows in live.items() if len(rows) == 1}
    problems = []
    if _lgd_code_unique_indexes(cur, load.schema):
        levels_of_code: dict[str, set[int]] = defaultdict(set)
        for level, code in set(live) | set(plan.additions):
            levels_of_code[code].add(level)
        shared = sorted(code for (_, code) in plan.additions if len(levels_of_code[code]) > 1)
        if shared:
            problems.append(f"lgd_code is unique across levels, but these new codes are taken at another level: "
                            f"{', '.join(shared)}")
    for level in (PANCHAYAT, VILLAGE):
        inserts = []
        for place in (p for p in plan.additions.values() if p.level == level):
            label = f"new {LGD_LEVEL_NAMES[level]} {place.code} {place.title!r} ({', '.join(place.refs)})"
            parent_id = ids.get(place.parent)
            if parent_id is None:
                problems.append(f"{label}: parent {LGD_LEVEL_NAMES[place.parent[0]]} {place.parent[1]} is not one "
                                f"live row ({len(live.get(place.parent, []))} found)")
                continue
            existing = live.get(place.key, [])
            if len(existing) > 1:
                problems.append(f"{label}: {len(existing)} live rows have this code")
            elif existing and existing[0].parent_id != parent_id:
                problems.append(f"{label}: already live (id {existing[0].id}) under another parent "
                                f"(id {existing[0].parent_id}, not {parent_id})")
            elif existing:
                load.added_lgd[place.key] = (existing[0].id, False)
                if title_key(existing[0].title) != title_key(place.title):
                    load.title_differs.append(f"{label}: live title {existing[0].title!r} kept")
            else:
                inserts.append((place.title, place.code, config_ids[level][0], parent_id, ACTIVE))
        if problems:
            break
        if inserts:
            returned = execute_values(
                cur, sql.SQL("INSERT INTO {} (title, lgd_code, lgd_location_config_id, parent_id, status) "
                             "VALUES %s RETURNING id, lgd_code, title, parent_id").format(table).as_string(conn),
                inserts, page_size=PAGE_SIZE, fetch=True)
            for id_, code, title, parent_id in returned:
                row = LgdRow(id_, level, code, title, parent_id)
                live[(level, code)] = [row]
                ids[(level, code)] = id_
                load.lgd_rows[id_] = row
                load.added_lgd[(level, code)] = (id_, True)
    if problems:
        raise LoadError("LGD additions are not loadable:\n  " + "\n  ".join(problems[:20]))


def load_tenant(conn, plan: Plan, actor_id: Optional[int]) -> TenantLoad:
    cur = conn.cursor()
    tenant_id, state_code = _resolve_tenant(cur, plan.state_lgd_code)
    schema = f"tenant_{state_code.lower()}"
    _check_tables(cur, schema)
    cur.execute(sql.SQL("LOCK TABLE {}, {} IN SHARE ROW EXCLUSIVE MODE").format(
        _t(schema, "lgd_location_master_table"), _t(schema, "scheme_master_table")))
    load = TenantLoad(tenant_id, state_code, schema, *_resolve_actor(cur, schema, actor_id))

    lgd_configs = _config_ids(cur, schema, REGION_TYPE_LGD, LGD_LEVELS)
    load.level_titles = {level: _level_title(name, level) for level, (_, name) in lgd_configs.items()}
    level_of_config = {config_id: level for level, (config_id, _) in lgd_configs.items()}
    cur.execute(sql.SQL("SELECT id, lgd_code, title, parent_id, lgd_location_config_id FROM {} "
                        "WHERE deleted_at IS NULL").format(_t(schema, "lgd_location_master_table")))
    live: dict[LgdKey, list[LgdRow]] = defaultdict(list)
    for id_, raw_code, title, parent_id, config_id in cur.fetchall():
        level = level_of_config.get(config_id)
        if level is not None:
            row = LgdRow(id_, level, parse_lgd_code(raw_code).code or (raw_code or "").strip(), title, parent_id)
            live[(level, row.code)].append(row)
            load.lgd_rows[id_] = row

    _add_lgd(cur, conn, load, plan, live, lgd_configs)

    problems = []
    village_ids: dict[str, int] = {}
    for code in sorted({c for s in plan.schemes for c in s.villages}, key=int):
        rows = live.get((VILLAGE, code), [])
        if len(rows) == 1:
            village_ids[code] = rows[0].id
        else:
            users = [s.ref for s in plan.schemes if code in s.villages]
            problems.append(f"village {code} ({', '.join(users[:3])}): {len(rows)} live rows, not 1")

    (sub_config, _), = _config_ids(cur, schema, REGION_TYPE_DEPARTMENT, (SUB_DIVISION,)).values()
    cur.execute(sql.SQL("SELECT id, title FROM {} WHERE deleted_at IS NULL AND department_location_config_id = %s")
                .format(_t(schema, "department_location_master_table")), (sub_config,))
    sub_divisions: dict[str, list[int]] = defaultdict(list)
    for id_, title in cur.fetchall():
        sub_divisions[title_key(title)].append(id_)
    for title in sorted({s.sub_division_title for s in plan.schemes}):
        if len(sub_divisions.get(title_key(title), [])) != 1:
            problems.append(f"sub-division {title!r}: {len(sub_divisions.get(title_key(title), []))} live rows, not 1")
    if problems:
        raise LoadError("Scheme locations are not in the tenant schema:\n  " + "\n  ".join(problems[:20]))

    cur.execute(sql.SQL("SELECT id, state_scheme_id, centre_scheme_id, scheme_name FROM {} WHERE deleted_at IS NULL")
                .format(_t(schema, "scheme_master_table")))
    live_schemes: dict[str, list[tuple[int, str, str]]] = defaultdict(list)
    for id_, state_id, centre_id, name in cur.fetchall():
        live_schemes[(state_id or "").strip().casefold()].append((id_, (centre_id or "").strip(), name))
    new = [s for s in plan.schemes if s.state_key not in live_schemes]
    load.present = [(s, live_schemes[s.state_key]) for s in plan.schemes if s.state_key in live_schemes]

    if new:
        returned = execute_values(cur, sql.SQL("""
            INSERT INTO {} (uuid, state_scheme_id, centre_scheme_id, scheme_name, fhtc_count, planned_fhtc,
                            house_hold_count, latitude, longitude, work_status, operating_status,
                            created_at, created_by, updated_at, updated_by)
            VALUES %s RETURNING id, uuid
        """).format(_t(schema, "scheme_master_table")).as_string(conn), [
            (s.uuid, s.state_id, s.centre_id, s.name, s.achieved, s.planned, 0, s.lat, s.lon, s.work_status,
             s.operating_status, load.actor, load.actor) for s in new],
            template="(%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, NOW(), %s, NOW(), %s)",
            page_size=PAGE_SIZE, fetch=True)
        id_of = {u: id_ for id_, u in returned}
        load.inserted = [(s, id_of[s.uuid]) for s in new]

        lgd_mappings = [(sid, village_ids[c], LGD_MAPPING_LEVEL, load.actor, load.actor)
                        for s, sid in load.inserted for c in s.villages]
        dept_mappings = [(sid, sub_divisions[title_key(s.sub_division_title)][0], DEPARTMENT_MAPPING_LEVEL,
                          load.actor, load.actor) for s, sid in load.inserted]
        pumps = [(sid, ACTIVE, s.pump.discharge_lpm, s.pump.head_m, s.pump.motor_power,
                  MOTOR_POWER_UNIT if s.pump.motor_power is not None else None, s.pump.units_per_hour)
                 for s, sid in load.inserted]
        for table, columns, rows in (
                ("scheme_lgd_mapping_table", "scheme_id, parent_lgd_id, parent_lgd_level, created_by, updated_by",
                 lgd_mappings),
                ("scheme_department_mapping_table",
                 "scheme_id, parent_department_id, parent_department_level, created_by, updated_by", dept_mappings),
                ("asset_pump_registry_table", ", ".join(PUMP_COLUMNS), pumps)):
            execute_values(cur, sql.SQL("INSERT INTO {} ({}) VALUES %s").format(
                _t(schema, table), sql.SQL(columns)).as_string(conn), rows, page_size=PAGE_SIZE)
            load.counts[table] = len(rows)
        cur.execute(sql.SQL("UPDATE {} SET version = version + 1, updated_at = NOW() WHERE resource_type = ANY(%s)")
                    .format(_t(schema, "data_versions_table")), (REPORT_RESOURCE_TYPES,))
        load.counts["data versions bumped"] = cur.rowcount

    # Analytics rows for every register scheme live with its state and centre ids: the ones inserted now, and on a
    # re-run the ones a previous run inserted.
    load.analytics_scheme_ids = sorted({sid for _, sid in load.inserted} | {
        id_ for s, matches in load.present for id_, centre, _ in matches if centre == s.centre_id.strip()})
    _read_analytics_payload(cur, load)
    return load


def _read_analytics_payload(cur, load: TenantLoad) -> None:
    ids = load.analytics_scheme_ids
    cur.execute(sql.SQL("""
        SELECT id, scheme_name, state_scheme_id, centre_scheme_id, longitude, latitude, operating_status, work_status,
               fhtc_count, planned_fhtc, house_hold_count
        FROM {} WHERE deleted_at IS NULL AND id = ANY(%s) ORDER BY id
    """).format(_t(load.schema, "scheme_master_table")), (ids,))
    load.details = cur.fetchall()
    load.villages = _mapped(cur, load.schema, "scheme_lgd_mapping_table", "parent_lgd_id",
                            "lgd_location_master_table", "lgd_location_config_id", ids)
    load.sub_divisions = _mapped(cur, load.schema, "scheme_department_mapping_table", "parent_department_id",
                                 "department_location_master_table", "department_location_config_id", ids)
    load.lgd_levels = _location_levels(cur, load.schema, "lgd_location_master_table", "lgd_location_config_id",
                                       [id_ for id_, _ in load.added_lgd.values()])


# ── analytics DB ────────────────────────────────────────────────────────────

def _centre_scheme_int(raw: Optional[str]) -> int:
    """scheme-service's safeParseInt: the integer, or 0."""
    try:
        value = int((raw or "").strip())
    except ValueError:
        return 0
    return value if -INT_MAX - 1 <= value <= INT_MAX else 0


UPSERT_PAIR_SQL = """
    INSERT INTO analytics_schema.dim_scheme_table
        (tenant_id, scheme_id, state_scheme_id, centre_scheme_id,
         parent_lgd_location_id, level_1_lgd_id, level_2_lgd_id, level_3_lgd_id,
         level_4_lgd_id, level_5_lgd_id, level_6_lgd_id,
         parent_department_location_id, level_1_dept_id, level_2_dept_id, level_3_dept_id,
         level_4_dept_id, level_5_dept_id, level_6_dept_id,
         created_at)
    VALUES %s
    ON CONFLICT ON CONSTRAINT uq_dim_scheme_tenant_scheme_parent_lgd_dept DO UPDATE
    SET level_1_lgd_id = EXCLUDED.level_1_lgd_id,
        level_2_lgd_id = EXCLUDED.level_2_lgd_id,
        level_3_lgd_id = EXCLUDED.level_3_lgd_id,
        level_4_lgd_id = EXCLUDED.level_4_lgd_id,
        level_5_lgd_id = EXCLUDED.level_5_lgd_id,
        level_6_lgd_id = EXCLUDED.level_6_lgd_id,
        level_1_dept_id = EXCLUDED.level_1_dept_id,
        level_2_dept_id = EXCLUDED.level_2_dept_id,
        level_3_dept_id = EXCLUDED.level_3_dept_id,
        level_4_dept_id = EXCLUDED.level_4_dept_id,
        level_5_dept_id = EXCLUDED.level_5_dept_id,
        level_6_dept_id = EXCLUDED.level_6_dept_id
"""

UPDATE_DETAILS_SQL = """
    UPDATE analytics_schema.dim_scheme_table AS d
    SET scheme_name = v.scheme_name,
        state_scheme_id = v.state_scheme_id,
        centre_scheme_id = v.centre_scheme_id,
        longitude = v.longitude,
        latitude = v.latitude,
        operating_status = v.operating_status,
        work_status = v.work_status,
        fhtc_count = COALESCE(v.fhtc_count, d.fhtc_count),
        planned_fhtc = COALESCE(v.planned_fhtc, d.planned_fhtc),
        house_hold_count = COALESCE(v.house_hold_count, d.house_hold_count),
        updated_at = NOW()
    FROM (VALUES %s) AS v (tenant_id, scheme_id, scheme_name, state_scheme_id, centre_scheme_id, longitude, latitude,
                           operating_status, work_status, fhtc_count, planned_fhtc, house_hold_count)
    WHERE d.tenant_id = v.tenant_id AND d.scheme_id = v.scheme_id
"""
UPDATE_DETAILS_TEMPLATE = ("(%s::int, %s::int, %s::text, %s::text, %s::int, %s::float8, %s::float8, %s::int, %s::int, "
                           "%s::int, %s::int, %s::int)")


@dataclass
class AnalyticsLoad:
    lgd_rows: int = 0
    schemes: int = 0
    rows: int = 0
    rows_deleted: int = 0


def _check_analytics(cur, tenant: TenantLoad) -> None:
    cur.execute("SELECT state_code FROM analytics_schema.dim_tenant_table WHERE tenant_id = %s", (tenant.tenant_id,))
    found = cur.fetchone()
    if found is None or found[0].strip().lower() != tenant.state_code.strip().lower():
        raise LoadError(f"analytics_schema.dim_tenant_table has no tenant {tenant.tenant_id} "
                        f"with state_code {tenant.state_code} (found {found[0] if found else 'none'})")
    cur.execute("SELECT data_type FROM information_schema.columns WHERE table_schema = 'analytics_schema' "
                "AND table_name = 'dim_scheme_table' AND column_name = 'state_scheme_id'")
    found = cur.fetchone()
    if found is None or found[0] not in ("character varying", "text"):
        raise LoadError(f"analytics_schema.dim_scheme_table.state_scheme_id is {found[0] if found else 'missing'}, "
                        "not text: alphanumeric state scheme ids need analytics migration V64")
    cur.execute("SELECT 1 FROM pg_constraint WHERE conname = %s "
                "AND conrelid = 'analytics_schema.dim_scheme_table'::regclass", (DIM_SCHEME_CONSTRAINT,))
    if cur.fetchone() is None:
        raise LoadError(f"analytics_schema.dim_scheme_table has no constraint {DIM_SCHEME_CONSTRAINT}")


def load_analytics(conn, tenant: TenantLoad) -> AnalyticsLoad:
    cur = conn.cursor()
    _check_analytics(cur, tenant)
    load = AnalyticsLoad()

    if tenant.added_lgd:
        values = []
        for id_, _ in tenant.added_lgd.values():
            row = tenant.lgd_rows[id_]
            values.append((id_, tenant.tenant_id, row.code, tenant.level_titles[row.level], row.title, row.level,
                           *tenant.lgd_levels[id_]))
        level_columns = sql.SQL(", ").join(sql.Identifier(f"level_{k}_lgd_id") for k in range(1, ANALYTICS_LEVELS + 1))
        level_updates = sql.SQL(", ").join(sql.SQL("{0} = EXCLUDED.{0}").format(sql.Identifier(f"level_{k}_lgd_id"))
                                           for k in range(1, ANALYTICS_LEVELS + 1))
        execute_values(cur, sql.SQL("""
            INSERT INTO analytics_schema.dim_lgd_location_table
                (lgd_id, tenant_id, lgd_code, lgd_c_name, title, lgd_level, {level_columns}, created_at, updated_at)
            VALUES %s
            ON CONFLICT (lgd_id, tenant_id) DO UPDATE SET
                lgd_code = EXCLUDED.lgd_code, lgd_c_name = EXCLUDED.lgd_c_name, title = EXCLUDED.title,
                lgd_level = EXCLUDED.lgd_level, {level_updates}, updated_at = NOW()
        """).format(level_columns=level_columns, level_updates=level_updates).as_string(conn), values,
            template="(" + ", ".join(["%s"] * (6 + ANALYTICS_LEVELS)) + ", NOW(), NOW())", page_size=PAGE_SIZE)
        load.lgd_rows = len(values)

    ids = tenant.analytics_scheme_ids
    if not ids:
        return load
    # DimSchemeWriteRepository.replaceMappings, then writeDetails, for each scheme under its advisory lock.
    cur.execute("SELECT pg_advisory_xact_lock(%s, k) FROM (SELECT DISTINCT unnest(%s::int[]) AS k ORDER BY k) keys",
                (DIM_SCHEME_LOCK_NAMESPACE, [java_objects_hash(tenant.tenant_id, sid) for sid in ids]))
    cur.execute("SELECT MIN(lgd_id) FROM analytics_schema.dim_lgd_location_table WHERE tenant_id = %s AND lgd_level = 1",
                (tenant.tenant_id,))
    state_id = cur.fetchone()[0]
    state = (state_id if state_id is not None else 0, state_id, None, None, None, None, None)
    no_sub_division = (None,) * (1 + ANALYTICS_LEVELS)

    details = {row[0]: row for row in tenant.details}
    wanted: dict[int, set[tuple]] = {}
    upserts = []
    for sid in ids:
        _, name, state_scheme_id, centre_raw, *_ = details[sid]
        centre = _centre_scheme_int(centre_raw)
        wanted[sid] = set()
        for village in tenant.villages.get(sid) or [state]:
            for sub in tenant.sub_divisions.get(sid) or [no_sub_division]:
                wanted[sid].add((village[0], sub[0]))
                upserts.append((tenant.tenant_id, sid, state_scheme_id, centre, *village, *sub))
    cur.execute("SELECT id, scheme_id, parent_lgd_location_id, parent_department_location_id "
                "FROM analytics_schema.dim_scheme_table WHERE tenant_id = %s AND scheme_id = ANY(%s)",
                (tenant.tenant_id, ids))
    gone = [id_ for id_, sid, lgd, dept in cur.fetchall() if (lgd, dept) not in wanted[sid]]
    if gone:
        cur.execute("DELETE FROM analytics_schema.dim_scheme_table WHERE id = ANY(%s)", (gone,))
    execute_values(cur, UPSERT_PAIR_SQL, upserts,
                   template="(" + ", ".join(["%s"] * 18) + ", NOW())", page_size=PAGE_SIZE)
    execute_values(cur, UPDATE_DETAILS_SQL, [
        (tenant.tenant_id, sid, name, state_scheme_id, _centre_scheme_int(centre), lon, lat, operating, work,
         fhtc, planned, households)
        for sid, name, state_scheme_id, centre, lon, lat, operating, work, fhtc, planned, households
        in tenant.details], template=UPDATE_DETAILS_TEMPLATE, page_size=PAGE_SIZE)

    cur.execute("SELECT scheme_id, COUNT(*) FROM analytics_schema.dim_scheme_table "
                "WHERE tenant_id = %s AND scheme_id = ANY(%s) GROUP BY scheme_id", (tenant.tenant_id, ids))
    stored = dict(cur.fetchall())
    wrong = [f"scheme {sid}: {stored.get(sid, 0)} rows, expected {len(wanted[sid])}"
             for sid in ids if stored.get(sid, 0) != len(wanted[sid])]
    if wrong:
        raise LoadError("dim_scheme_table rows don't match the tenant mappings:\n  " + "\n  ".join(wrong[:20]))
    load.schemes, load.rows, load.rows_deleted = len(ids), sum(stored.values()), len(gone)
    return load


# ── entry point ─────────────────────────────────────────────────────────────

def _target(conn) -> str:
    return f"{conn.info.dbname} on {conn.info.host}:{conn.info.port} as {conn.info.user}"


def _print_report(plan: Plan, tenant: TenantLoad, analytics: AnalyticsLoad) -> None:
    print(f"\nTenant {tenant.tenant_id} ({tenant.state_code}), schema {tenant.schema}; "
          f"actor user {tenant.actor} ({tenant.actor_type})")
    print(f"\nRegister schemes to load: {len(plan.schemes)} ("
          + ", ".join(f"{st} {plan.statuses[st]}" for st in LOADED_STATUSES) + ")")
    for ref, state_id, reason in plan.held:
        print(f"  held back: {ref} {state_id}: {reason}")
    for s in plan.schemes:
        if s.villages_left_out:
            print(f"  partial: {s.ref} {s.state_id} loads villages {', '.join(s.villages)}; "
                  f"leaves out {', '.join(s.villages_left_out)}")

    print("\nLGD additions:")
    for level in (PANCHAYAT, VILLAGE):
        rows = [(key, v) for key, v in tenant.added_lgd.items() if key[0] == level]
        print(f"  {LGD_LEVEL_NAMES[level]:<10} inserted {sum(1 for _, (_, new) in rows if new):>3}, "
              f"already live {sum(1 for _, (_, new) in rows if not new):>3}")
        for (_, code), (id_, new) in sorted(rows, key=lambda kv: int(kv[0][1])):
            row = tenant.lgd_rows[id_]
            parent = tenant.lgd_rows.get(row.parent_id)
            print(f"    {code} {row.title!r} → id {id_} under {parent.code if parent else '?'} "
                  f"{parent.title if parent else ''!r}{'' if new else ' (already live)'}")
    for line in tenant.title_differs:
        print(f"  {line}")

    print(f"\nSchemes inserted {len(tenant.inserted)}, already live (skipped, untouched) {len(tenant.present)}")
    if tenant.inserted:
        print(f"  village mappings {tenant.counts['scheme_lgd_mapping_table']}, sub-division mappings "
              f"{tenant.counts['scheme_department_mapping_table']}, pump rows "
              f"{tenant.counts['asset_pump_registry_table']} (BHP summed on "
              f"{sum(1 for s, _ in tenant.inserted if s.pump_count > 1)} multi-pump schemes; "
              f"{sum(1 for s, _ in tenant.inserted if s.pump.motor_power is None)} without BHP, "
              f"{sum(1 for s, _ in tenant.inserted if s.pump.head_m is None)} without head)")
        print(f"  report data versions bumped: {tenant.counts['data versions bumped']} of "
              f"{len(REPORT_RESOURCE_TYPES)} (a type with no row has no cached report)")
        left_out = [s for s, _ in tenant.inserted if s.coordinates_left_out]
        if left_out:
            print(f"  coordinates left empty ({len(left_out)}): "
                  + "; ".join(f"{s.ref} {s.state_id} {s.coordinates_left_out}" for s in left_out))
    for s, matches in tenant.present[:30]:
        print(f"  live: {s.ref} {s.state_id} {s.centre_id} {s.name!r} → "
              + ", ".join(f"id {i} centre {c} {n!r}" for i, c, n in matches))
    if len(tenant.present) > 30:
        print(f"  … and {len(tenant.present) - 30} more")

    print(f"\nAnalytics: dim_lgd_location_table upserted {analytics.lgd_rows}; dim_scheme_table "
          f"{analytics.rows} rows for {analytics.schemes} schemes ({analytics.rows_deleted} stale rows deleted)")


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--register", type=Path, required=True)
    parser.add_argument("--lgd-workbook", type=Path, required=True)
    parser.add_argument("--dept-workbook", type=Path, required=True)
    parser.add_argument("--aliases", type=Path, default=check.DEFAULT_ALIASES)
    parser.add_argument("--actor-user-id", type=int, help="user_table id recorded as creator (default: the "
                                                          "tenant's only live STATE_ADMIN)")
    parser.add_argument("--commit", action="store_true", help="commit; without it everything is rolled back")
    args = parser.parse_args(argv)
    urls = {name: os.environ.get(name) for name in ("TENANT_DB_URL", "ANALYTICS_DB_URL")}
    if not all(urls.values()):
        parser.error("set TENANT_DB_URL and ANALYTICS_DB_URL")

    try:
        plan = read_plan(args)
    except LoadError as e:
        print(f"ABORTED: {e}", file=sys.stderr)
        return 1

    tenant_conn = psycopg2.connect(urls["TENANT_DB_URL"], application_name=APPLICATION_NAME)
    analytics_conn = psycopg2.connect(urls["ANALYTICS_DB_URL"], application_name=APPLICATION_NAME)
    connections = (tenant_conn, analytics_conn)
    try:
        for conn in connections:
            with conn.cursor() as cur:
                cur.execute("SET LOCAL lock_timeout = '10s'")
        print(f"tenant DB:    {_target(tenant_conn)}\nanalytics DB: {_target(analytics_conn)}", flush=True)
        tenant = load_tenant(tenant_conn, plan, args.actor_user_id)
        analytics = load_analytics(analytics_conn, tenant)
        _print_report(plan, tenant, analytics)
    except LoadError as e:
        for conn in connections:
            conn.rollback()
        print(f"\nABORTED, nothing committed: {e}", file=sys.stderr)
        return 1
    except BaseException:
        for conn in connections:
            conn.rollback()
        raise

    try:
        if not args.commit:
            for conn in connections:
                conn.rollback()
            print("\nDRY RUN: rolled back. Re-run with --commit to keep it.")
            return 0
        tenant_conn.commit()
        try:
            analytics_conn.commit()
        except psycopg2.Error:
            print("\nTenant DB committed, analytics DB commit FAILED; re-run to finish (the load is idempotent).",
                  file=sys.stderr)
            raise
        print("\nCOMMITTED: tenant DB, then analytics DB.")
        return 0
    finally:
        for conn in connections:
            conn.close()


if __name__ == "__main__":
    sys.exit(main())
