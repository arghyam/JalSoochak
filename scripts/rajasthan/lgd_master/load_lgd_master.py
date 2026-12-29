"""Load the LGD master workbook (``build_lgd_master_sheet.py``) and its boundaries into the databases.

    tenant DB     tenant_<state_code>.lgd_location_master_table   (the tenant is found by the state's LGD code)
    analytics DB  analytics_schema.dim_lgd_location_table          (lgd_id = the tenant row's id, plus geom)

Only READY rows are loaded, top-down. A row is matched on (level, lgd_code) among the tenant's live rows:
a match gets the workbook's title, parent and ACTIVE status; anything else is inserted. Nothing is deleted,
and rows the workbook doesn't mention are left as they are and counted in the report. ``is_onboarded`` is
never written.

Boundaries come from one GeoJSON file per level (``BOUNDARY_FILES``), matched on the level's code
property; codes are read as the workbook read them, ``VILLAGE_ASSIGNMENTS`` included. A row gets every shape
that has its code, and the load aborts unless there are as many as the row's ``source_shapes``; a row with
no shape at all is reported, and keeps the boundary it already has. The state's file may be absent: a re-run
with it adds the state's boundary. The geometry stored is
``ST_Multi(ST_CollectionExtract(ST_Force2D(ST_MakeValid(ST_SetSRID(ST_GeomFromGeoJSON(..), 4326))), 3))``:
WGS84, 2D, valid, polygons only, always MULTIPOLYGON. The load aborts if any stored geometry is invalid,
empty, or not a 2D SRID-4326 MULTIPOLYGON.

Dry run by default: both transactions are rolled back after the report. ``--commit`` commits the tenant
DB, then the analytics DB; a re-run is safe if the second commit fails.

Connections come from the environment only (libpq URI or key=value DSN; both may name the same DB):
    TENANT_DB_URL      database holding common_schema and tenant_<state_code>
    ANALYTICS_DB_URL   database holding analytics_schema

Usage (needs openpyxl and psycopg2), from this directory:
    python load_lgd_master.py --workbook ../output/rajasthan_lgd_master_didwana_kuchaman.xlsx \
        --boundary-dir ../data/lgd/compressed [--commit]
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Optional

import psycopg2
from psycopg2 import sql
from psycopg2.extras import execute_batch, execute_values

sys.path.insert(0, str(Path(__file__).resolve().parent))
from build_lgd_master_sheet import (  # noqa: E402
    ANCESTRY_COLUMNS, LEVEL_NAMES, READY, parse_lgd_code, village_code)

ACTIVE = 1
REGION_TYPE_LGD = 1
ANALYTICS_LEVELS = 6  # dim_lgd_location_table carries level_1_lgd_id … level_6_lgd_id
PAGE_SIZE = 500
APPLICATION_NAME = "lgd-master-loader"

# Level → (file in --boundary-dir, property holding the level's LGD code).
BOUNDARY_FILES = {
    1: ("Raj_st_bnd.json", "state_lgd"),
    2: ("Raj_districts.json", "dist_lgd"),
    3: ("Raj_blocks.json", "block_lgd"),
    4: ("Raj_gp_new2.json", "gp_code"),
    5: ("Raj_vill_new2.json", "vil_lgd"),
}

STATE, VILLAGE = 1, 5

Key = tuple[int, str]  # (level, lgd_code)


class LoadError(Exception):
    """A precondition failed; nothing is committed."""


# ── input ───────────────────────────────────────────────────────────────────

@dataclass(frozen=True)
class Row:
    level: int
    code: str
    title: str
    parent_code: Optional[str]
    ancestry: tuple[Optional[str], ...]  # LGD codes of levels 1..5, the row's own included
    source_shapes: int

    @property
    def key(self) -> Key:
        return self.level, self.code


def read_workbook(path: Path) -> tuple[dict[int, list[Row]], Counter]:
    """READY rows per level, checked for a complete, consistent ancestry; plus the count held back."""
    from openpyxl import load_workbook

    wb = load_workbook(path, read_only=True)
    rows: dict[int, list[Row]] = {}
    held: Counter = Counter()
    for level, name in LEVEL_NAMES.items():
        values = wb[f"{level}_{name}"].iter_rows(values_only=True)
        col = {header: i for i, header in enumerate(next(values))}
        cell = lambda v, c: None if v[col[c]] is None else str(v[col[c]]).strip() or None  # noqa: E731
        rows[level] = []
        for v in values:
            if v[col["ingest_status"]] != READY:
                held[level] += 1
                continue
            rows[level].append(Row(level, cell(v, "lgd_code"), cell(v, "title"), cell(v, "parent_lgd_code"),
                                   tuple(cell(v, c) for c in ANCESTRY_COLUMNS.values()),
                                   int(v[col["source_shapes"]])))
    wb.close()

    problems: list[str] = []
    keys = {r.key for level_rows in rows.values() for r in level_rows}
    for level, level_rows in rows.items():
        for code, n in Counter(r.code for r in level_rows).items():
            if n > 1:
                problems.append(f"{LEVEL_NAMES[level]} {code} appears {n} times")
        for r in level_rows:
            label = f"{LEVEL_NAMES[level]} {r.code or '(no code)'}"
            if not r.code or not r.title:
                problems.append(f"{label}: code or title missing")
            if r.ancestry[level - 1] != r.code or any(not c for c in r.ancestry[:level]):
                problems.append(f"{label}: ancestry columns incomplete or inconsistent")
            if level > 1 and (r.parent_code != r.ancestry[level - 2] or (level - 1, r.parent_code) not in keys):
                problems.append(f"{label}: parent {r.parent_code} is not a READY {LEVEL_NAMES[level - 1].lower()}")
    if problems:
        raise LoadError("Workbook rows are not loadable:\n  " + "\n  ".join(problems[:20]))
    return rows, held


def read_boundaries(directory: Path, rows: dict[int, list[Row]]) -> tuple[dict[Key, str], list[Key]]:
    """GeoJSON geometry text per workbook row, and the rows with no boundary feature."""
    absent = {level: name for level, (name, _) in BOUNDARY_FILES.items() if not (directory / name).is_file()}
    if absent.keys() - {STATE}:
        raise LoadError(f"Not in {directory}: {', '.join(absent.values())}")
    boundaries: dict[Key, str] = {}
    mismatches: list[str] = []
    for level, (file_name, code_property) in BOUNDARY_FILES.items():
        if level in absent:
            continue
        wanted = {r.code: r.source_shapes for r in rows[level]}
        with (directory / file_name).open(encoding="utf-8") as fh:
            features = json.load(fh)["features"]
        found: dict[str, list[dict]] = defaultdict(list)
        for feature in features:
            props = feature.get("properties") or {}
            code = (village_code(props) if level == VILLAGE else parse_lgd_code(props.get(code_property))).code
            if code in wanted and feature.get("geometry"):
                found[code].append(feature["geometry"])
        for code, shapes in found.items():
            if len(shapes) != wanted[code]:
                mismatches.append(f"{LEVEL_NAMES[level]} {code} has {len(shapes)} shapes in {file_name}, "
                                  f"the workbook expects {wanted[code]}")
            merged = shapes[0] if len(shapes) == 1 else {"type": "GeometryCollection", "geometries": shapes}
            boundaries[(level, code)] = json.dumps(merged)
    if mismatches:
        raise LoadError("Boundaries don't match the workbook:\n  " + "\n  ".join(mismatches[:20]))
    missing = [r.key for level_rows in rows.values() for r in level_rows if r.key not in boundaries]
    return boundaries, missing


# ── tenant DB ───────────────────────────────────────────────────────────────

@dataclass
class TenantLoad:
    tenant_id: int
    state_code: str
    schema: str
    level_titles: dict[int, str]
    ids: dict[Key, int] = field(default_factory=dict)
    stats: dict[int, Counter] = field(default_factory=lambda: defaultdict(Counter))
    untouched: Counter = field(default_factory=Counter)
    untouched_under_loaded: Counter = field(default_factory=Counter)


@dataclass(frozen=True)
class Existing:
    id: int
    code: str
    raw_code: str
    title: str
    parent_id: Optional[int]
    status: int


def _level_title(level_name: Any, level: int) -> str:
    """``level_name`` is a JSONB list of ``{title, ...}``; analytics' lgd_c_name is the first title."""
    if isinstance(level_name, str):
        try:
            level_name = json.loads(level_name)
        except ValueError:
            return level_name
    if isinstance(level_name, list) and level_name and isinstance(level_name[0], dict):
        level_name = level_name[0]
    if isinstance(level_name, dict) and level_name.get("title"):
        return str(level_name["title"])
    return LEVEL_NAMES[level]


def _resolve_tenant(cur, state_lgd_code: str) -> tuple[int, str]:
    cur.execute("SELECT id, state_code FROM common_schema.tenant_master_table "
                "WHERE lgd_code = %s AND deleted_at IS NULL", (int(state_lgd_code),))
    found = cur.fetchall()
    if len(found) != 1:
        raise LoadError(f"Expected one live tenant with lgd_code {state_lgd_code}, found {len(found)}")
    return found[0]


def _lgd_code_unique_indexes(cur, schema: str) -> list[str]:
    """Unique indexes keyed on lgd_code alone, which forbid one code at two levels."""
    cur.execute("""
        SELECT i.indexrelid::regclass::text
        FROM pg_index i
        JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
        WHERE i.indrelid = to_regclass(%s) AND i.indisunique AND i.indnkeyatts = 1 AND a.attname = 'lgd_code'
    """, (f'"{schema}".lgd_location_master_table',))
    return [name for (name,) in cur.fetchall()]


def load_tenant(conn, rows: dict[int, list[Row]]) -> TenantLoad:
    cur = conn.cursor()
    tenant_id, state_code = _resolve_tenant(cur, rows[1][0].code)
    schema = f"tenant_{state_code.lower()}"
    cur.execute("SELECT to_regclass(%s)", (f'"{schema}".lgd_location_master_table',))
    if cur.fetchone()[0] is None:
        raise LoadError(f"{schema}.lgd_location_master_table does not exist")
    table = sql.SQL("{}.lgd_location_master_table").format(sql.Identifier(schema))

    cur.execute(sql.SQL("SELECT id, level, level_name FROM {}.location_config_master_table "
                        "WHERE region_type = %s AND deleted_at IS NULL").format(sql.Identifier(schema)),
                (REGION_TYPE_LGD,))
    configs: dict[int, list[tuple[int, Any]]] = defaultdict(list)
    for config_id, level, level_name in cur.fetchall():
        configs[level].append((config_id, level_name))
    bad = [level for level in LEVEL_NAMES if len(configs.get(level, [])) != 1]
    if bad:
        raise LoadError(f"{schema}.location_config_master_table needs exactly one region_type "
                        f"{REGION_TYPE_LGD} row for levels {bad}")
    config_ids = {level: configs[level][0][0] for level in LEVEL_NAMES}
    level_of_config = {config_id: level for level, config_id in config_ids.items()}
    load = TenantLoad(tenant_id, state_code, schema,
                      {level: _level_title(configs[level][0][1], level) for level in LEVEL_NAMES})

    cur.execute(sql.SQL("SELECT id, lgd_code, title, parent_id, lgd_location_config_id, status "
                        "FROM {} WHERE deleted_at IS NULL").format(table))
    existing: dict[Key, list[Existing]] = defaultdict(list)
    for id_, raw_code, title, parent_id, config_id, status in cur.fetchall():
        level = level_of_config.get(config_id)
        code = parse_lgd_code(raw_code).code or (raw_code or "").strip()
        if level is not None:
            existing[(level, code)].append(Existing(id_, code, raw_code, title, parent_id, status))
        else:
            load.untouched["no LGD level"] += 1

    wanted = {r.key for level_rows in rows.values() for r in level_rows}
    clashes = [f"{LEVEL_NAMES[k[0]]} {k[1]}: ids {[e.id for e in v]}"
               for k, v in existing.items() if k in wanted and len(v) > 1]
    if clashes:
        raise LoadError(f"{schema} has duplicate live rows to update:\n  " + "\n  ".join(clashes[:20]))
    unique_indexes = _lgd_code_unique_indexes(cur, schema)
    levels_of_code: dict[str, set[int]] = defaultdict(set)
    for level, code in wanted | set(existing):
        levels_of_code[code].add(level)
    shared = sorted(code for code, levels in levels_of_code.items() if len(levels) > 1)
    if unique_indexes and shared:
        raise LoadError(f"{', '.join(unique_indexes)} makes lgd_code unique across levels, but these codes are "
                        f"needed at two levels: {', '.join(shared)}")

    for level in LEVEL_NAMES:
        inserts: list[tuple] = []
        updates: list[tuple] = []
        for r in rows[level]:
            parent_id = load.ids[(level - 1, r.parent_code)] if level > 1 else None
            match = existing.get(r.key, [None])[0]
            if match is None:
                inserts.append((r.title, r.code, config_ids[level], parent_id, ACTIVE))
                continue
            load.ids[r.key] = match.id
            changes = [name for name, changed in (
                ("title", match.title != r.title), ("parent", match.parent_id != parent_id),
                ("status", match.status != ACTIVE), ("code text", match.raw_code != r.code)) if changed]
            if changes:
                updates.append((r.title, r.code, parent_id, ACTIVE, match.id))
                load.stats[level]["updated"] += 1
                load.stats[level].update(f"  {name} changed" for name in changes)
            else:
                load.stats[level]["unchanged"] += 1
        if inserts:
            returned = execute_values(
                cur, sql.SQL("INSERT INTO {} (title, lgd_code, lgd_location_config_id, parent_id, status) "
                             "VALUES %s RETURNING id, lgd_code").format(table).as_string(conn),
                inserts, page_size=PAGE_SIZE, fetch=True)
            load.ids.update(((level, code), id_) for id_, code in returned)
            load.stats[level]["inserted"] += len(returned)
        if updates:
            execute_batch(cur, sql.SQL("UPDATE {} SET title = %s, lgd_code = %s, parent_id = %s, status = %s, "
                                       "updated_at = NOW() WHERE id = %s").format(table).as_string(conn),
                          updates, page_size=PAGE_SIZE)

    loaded_ids = set(load.ids.values())
    for key, matches in existing.items():
        if key not in wanted:
            for e in matches:
                load.untouched[LEVEL_NAMES[key[0]]] += 1
                if e.parent_id in loaded_ids:
                    load.untouched_under_loaded[LEVEL_NAMES[key[0]]] += 1
    return load


# ── analytics DB ────────────────────────────────────────────────────────────

@dataclass
class AnalyticsLoad:
    postgis_schema: str
    stats: dict[int, Counter] = field(default_factory=lambda: defaultdict(Counter))
    untouched: Counter = field(default_factory=Counter)
    stale_duplicates: list[str] = field(default_factory=list)
    geometry: dict[int, tuple] = field(default_factory=dict)


def _postgis_schema(cur) -> str:
    cur.execute("SELECT n.nspname FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace "
                "WHERE e.extname = 'postgis'")
    found = cur.fetchone()
    if found is None:
        raise LoadError("PostGIS is not installed in the analytics database")
    return found[0]


def load_analytics(conn, rows: dict[int, list[Row]], tenant: TenantLoad, boundaries: dict[Key, str]) -> AnalyticsLoad:
    cur = conn.cursor()
    cur.execute("SELECT state_code FROM analytics_schema.dim_tenant_table WHERE tenant_id = %s", (tenant.tenant_id,))
    found = cur.fetchone()
    if found is None or found[0].strip().lower() != tenant.state_code.strip().lower():
        raise LoadError(f"analytics_schema.dim_tenant_table has no tenant {tenant.tenant_id} "
                        f"with state_code {tenant.state_code} (found {found[0] if found else 'none'})")
    load = AnalyticsLoad(_postgis_schema(cur))
    pg = lambda fn: sql.SQL("{}.{}").format(sql.Identifier(load.postgis_schema), sql.SQL(fn))  # noqa: E731

    cur.execute("SELECT lgd_id, lgd_level, lgd_code FROM analytics_schema.dim_lgd_location_table "
                "WHERE tenant_id = %s", (tenant.tenant_id,))
    present = {lgd_id: (level, code) for lgd_id, level, code in cur.fetchall()}
    ours = {tenant.ids[r.key]: r.key for level_rows in rows.values() for r in level_rows}
    for lgd_id, (level, code) in present.items():
        if lgd_id in ours:
            continue
        load.untouched[LEVEL_NAMES.get(level, f"level {level}")] += 1
        if (level, code) in ours.values():
            load.stale_duplicates.append(f"lgd_id {lgd_id}: {LEVEL_NAMES[level]} {code}")

    values: list[tuple] = []
    for level, level_rows in rows.items():
        for r in level_rows:
            lgd_id = tenant.ids[r.key]
            path = [tenant.ids[(k, r.ancestry[k - 1])] if k <= level else None
                    for k in range(1, ANALYTICS_LEVELS + 1)]
            values.append((lgd_id, tenant.tenant_id, r.code, tenant.level_titles[level], r.title, level,
                           *path, boundaries.get(r.key)))
            load.stats[level]["existing" if lgd_id in present else "inserted"] += 1

    geom = sql.SQL("{multi}({extract}({force2d}({valid}({srid}({from_json}(%s), 4326))), 3))").format(
        multi=pg("ST_Multi"), extract=pg("ST_CollectionExtract"), force2d=pg("ST_Force2D"),
        valid=pg("ST_MakeValid"), srid=pg("ST_SetSRID"), from_json=pg("ST_GeomFromGeoJSON"))
    level_columns = sql.SQL(", ").join(sql.Identifier(f"level_{k}_lgd_id") for k in range(1, ANALYTICS_LEVELS + 1))
    level_updates = sql.SQL(", ").join(sql.SQL("{0} = EXCLUDED.{0}").format(sql.Identifier(f"level_{k}_lgd_id"))
                                       for k in range(1, ANALYTICS_LEVELS + 1))
    upsert = sql.SQL("""
        INSERT INTO analytics_schema.dim_lgd_location_table AS d
            (lgd_id, tenant_id, lgd_code, lgd_c_name, title, lgd_level, {level_columns}, geom, created_at, updated_at)
        VALUES %s
        ON CONFLICT (lgd_id, tenant_id) DO UPDATE SET
            lgd_code = EXCLUDED.lgd_code, lgd_c_name = EXCLUDED.lgd_c_name, title = EXCLUDED.title,
            lgd_level = EXCLUDED.lgd_level, {level_updates},
            geom = COALESCE(EXCLUDED.geom, d.geom), updated_at = NOW()
    """).format(level_columns=level_columns, level_updates=level_updates)
    template = sql.SQL("({placeholders}, {geom}, NOW(), NOW())").format(
        placeholders=sql.SQL(", ").join([sql.Placeholder()] * (6 + ANALYTICS_LEVELS)), geom=geom)
    execute_values(cur, upsert.as_string(conn), values, template=template.as_string(conn), page_size=PAGE_SIZE)

    cur.execute(sql.SQL("""
        SELECT lgd_level, COUNT(*), COUNT(geom),
               COUNT(*) FILTER (WHERE geom IS NOT NULL AND (
                   NOT {is_valid}(geom) OR {is_empty}(geom) OR {srid}(geom) <> 4326
                   OR {ndims}(geom) <> 2 OR {geometry_type}(geom) <> 'MULTIPOLYGON'))
        FROM analytics_schema.dim_lgd_location_table
        WHERE tenant_id = %s AND lgd_id = ANY(%s)
        GROUP BY lgd_level ORDER BY lgd_level
    """).format(is_valid=pg("ST_IsValid"), is_empty=pg("ST_IsEmpty"), srid=pg("ST_SRID"),
                ndims=pg("ST_NDims"), geometry_type=pg("GeometryType")),
        (tenant.tenant_id, list(ours)))
    load.geometry = {level: (n, with_geom, bad) for level, n, with_geom, bad in cur.fetchall()}
    bad = {LEVEL_NAMES[level]: v[2] for level, v in load.geometry.items() if v[2]}
    if bad:
        raise LoadError(f"Stored geometries are invalid, empty, or not 2D SRID-4326 MULTIPOLYGON: {bad}")
    return load


# ── entry point ─────────────────────────────────────────────────────────────

def _target(conn) -> str:
    return f"{conn.info.dbname} on {conn.info.host}:{conn.info.port} as {conn.info.user}"


def _print_report(tenant: TenantLoad, analytics: AnalyticsLoad, held: Counter, missing: list[Key]) -> None:
    print(f"\nTenant {tenant.tenant_id} ({tenant.state_code}), schema {tenant.schema}; "
          f"PostGIS in {analytics.postgis_schema}")
    print(f"\n{'level':<10} {'tenant: inserted':>16} {'updated':>8} {'unchanged':>10} "
          f"{'analytics: inserted':>20} {'existing':>9} {'with geom':>10}")
    for level, name in LEVEL_NAMES.items():
        t, a = tenant.stats[level], analytics.stats[level]
        print(f"{name:<10} {t['inserted']:>16} {t['updated']:>8} {t['unchanged']:>10} "
              f"{a['inserted']:>20} {a['existing']:>9} {analytics.geometry.get(level, (0, 0))[1]:>10}")
    changes = Counter()
    for counter in tenant.stats.values():
        changes.update({k.strip(): v for k, v in counter.items() if k.startswith("  ")})
    if changes:
        print("tenant updates by change: " + ", ".join(f"{k} {v}" for k, v in sorted(changes.items())))
    if held:
        print("held back (ON_HOLD): " + ", ".join(f"{LEVEL_NAMES[k]} {v}" for k, v in sorted(held.items())))
    if missing:
        print(f"no boundary ({len(missing)}): " + ", ".join(f"{LEVEL_NAMES[level]} {code}" for level, code in missing[:20]))
    if tenant.untouched:
        print("tenant rows not in the workbook, left as they are: "
              + ", ".join(f"{k} {v}" for k, v in tenant.untouched.items()))
    if tenant.untouched_under_loaded:
        print("  of which children of a loaded row: "
              + ", ".join(f"{k} {v}" for k, v in tenant.untouched_under_loaded.items()))
    if analytics.untouched:
        print("analytics rows not in the workbook, left as they are: "
              + ", ".join(f"{k} {v}" for k, v in analytics.untouched.items()))
    if analytics.stale_duplicates:
        print(f"analytics rows with a loaded row's level and code but another lgd_id "
              f"({len(analytics.stale_duplicates)}): " + "; ".join(analytics.stale_duplicates[:20]))


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--workbook", type=Path, required=True)
    parser.add_argument("--boundary-dir", type=Path, required=True)
    parser.add_argument("--commit", action="store_true", help="commit; without it everything is rolled back")
    args = parser.parse_args(argv)
    urls = {name: os.environ.get(name) for name in ("TENANT_DB_URL", "ANALYTICS_DB_URL")}
    if not all(urls.values()):
        parser.error("set TENANT_DB_URL and ANALYTICS_DB_URL")

    try:
        rows, held = read_workbook(args.workbook)
        boundaries, missing = read_boundaries(args.boundary_dir, rows)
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
        tenant = load_tenant(tenant_conn, rows)
        analytics = load_analytics(analytics_conn, rows, tenant, boundaries)
        _print_report(tenant, analytics, held, missing)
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
