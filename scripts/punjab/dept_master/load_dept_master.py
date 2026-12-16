"""Load the department master workbook (``build_dept_master_sheet.py``) and its boundaries into the databases.

    tenant DB     tenant_<state_code>.department_location_master_table   (the tenant is found by the state's LGD code)
    analytics DB  analytics_schema.dim_department_location_table          (department_id = the tenant row's id, plus geom)

Only READY rows are loaded, top-down. Department nodes have no codes, so a row is matched on its level and title
path among the tenant's live department rows (titles compared case-insensitively, whitespace collapsed): a match
gets the workbook's title text and ACTIVE status; anything else is inserted. Nothing is deleted or re-parented,
rows the workbook doesn't mention are left as they are and counted in the report, and ``state_dept_id`` is never
written. The tenant's region_type 2 levels must carry the workbook's level names (State, Zone, Circle, Division,
Sub Division).

``dim_department_location_table`` has no unique key, so it is locked against other writers for the transaction;
rows are updated by (tenant_id, department_id) and inserted when absent, and the load aborts if a department_id
it loads already has two rows there. ``department_c_name`` is the level's title, as ``lgd_c_name`` is for LGD.

Boundaries come from one GeoJSON file per level (``BOUNDARY_FILES``), matched by title on the level's name
property; a level with no file there (Sub Division) has no boundaries. The geometry stored is
``ST_Multi(ST_CollectionExtract(ST_Force2D(ST_MakeValid(ST_SetSRID(ST_GeomFromGeoJSON(..), 4326))), 3))``:
WGS84, 2D, valid, polygons only, always MULTIPOLYGON. The load aborts if any stored geometry is invalid,
empty, or not a 2D SRID-4326 MULTIPOLYGON; a row with no boundary keeps the one it has.

Dry run by default: both transactions are rolled back after the report. ``--commit`` commits the tenant
DB, then the analytics DB; a re-run is safe if the second commit fails.

Connections come from the environment only (libpq URI or key=value DSN; both may name the same DB):
    TENANT_DB_URL      database holding common_schema and tenant_<state_code>
    ANALYTICS_DB_URL   database holding analytics_schema

Usage (needs openpyxl and psycopg2), from this directory:
    python load_dept_master.py --workbook ../output/punjab_dept_master_ludhiana.xlsx \
        --boundary-dir ../data/dept/compressed [--commit]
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
from psycopg2.extras import execute_values

sys.path.insert(0, str(Path(__file__).resolve().parent))
from build_dept_master_sheet import LEVEL_NAMES, PATH_COLUMNS, READY, collapse, title_key  # noqa: E402

ACTIVE = 1
REGION_TYPE_DEPARTMENT = 2
ANALYTICS_LEVELS = 6  # dim_department_location_table carries level_1_dept_id … level_6_dept_id
PAGE_SIZE = 500
APPLICATION_NAME = "dept-master-loader"
DIM_TABLE = "analytics_schema.dim_department_location_table"

# Level → (file in --boundary-dir, property holding the level's name). Levels absent here have no boundaries.
BOUNDARY_FILES = {
    1: ("Punjab_st_bnd_final.json", "stname"),
    2: ("Punjab_PHED_Zones_final.json", "PHED_Zone"),
    3: ("Punjab_PHED_Circles_final.json", "Circle"),
    4: ("Ludhiana_PHED_Division_final.json", "Division"),
}

Key = tuple[int, tuple[str, ...]]  # (level, title_key of each title on the path, own included)


class LoadError(Exception):
    """A precondition failed; nothing is committed."""


# ── input ───────────────────────────────────────────────────────────────────

@dataclass(frozen=True)
class Row:
    level: int
    title: str
    path: tuple[Optional[str], ...]  # titles of levels 1..5, the row's own included

    @property
    def key(self) -> Key:
        return self.level, tuple(title_key(t) for t in self.path[:self.level])

    @property
    def parent_key(self) -> Key:
        return self.level - 1, self.key[1][:-1]

    def label(self) -> str:
        return " / ".join(t or "?" for t in self.path[:self.level])


def read_workbook(path: Path) -> tuple[dict[int, list[Row]], Counter, str]:
    """READY rows per level, checked for a complete, consistent path; the count held back; the state's LGD code."""
    from openpyxl import load_workbook

    wb = load_workbook(path, read_only=True)
    rows: dict[int, list[Row]] = {}
    held: Counter = Counter()
    state_codes: list[Optional[str]] = []
    for level, name in LEVEL_NAMES.items():
        values = wb[f"{level}_{name}"].iter_rows(values_only=True)
        col = {header: i for i, header in enumerate(next(values))}
        cell = lambda v, c: collapse(None if v[col[c]] is None else str(v[col[c]]))  # noqa: E731
        rows[level] = []
        for v in values:
            if v[col["ingest_status"]] != READY:
                held[level] += 1
                continue
            rows[level].append(Row(level, cell(v, "title"), tuple(cell(v, c) for c in PATH_COLUMNS.values())))
            if level == 1:
                state_codes.append(cell(v, "state_lgd_code"))
    wb.close()

    problems: list[str] = []
    if len(rows[1]) != 1 or not state_codes[0] or not state_codes[0].isdigit():
        problems.append(f"need exactly one READY state with a state_lgd_code; found {len(rows[1])}: {state_codes}")
    keys = {r.key for level_rows in rows.values() for r in level_rows}
    for level, level_rows in rows.items():
        for key, n in Counter(r.key for r in level_rows).items():
            if n > 1:
                problems.append(f"{LEVEL_NAMES[level]} {' / '.join(key[1])} appears {n} times")
        for r in level_rows:
            if not r.title or any(not t for t in r.path[:level]) or title_key(r.path[level - 1]) != title_key(r.title):
                problems.append(f"{LEVEL_NAMES[level]} {r.label()}: title or title path incomplete or inconsistent")
            elif level > 1 and r.parent_key not in keys:
                problems.append(f"{LEVEL_NAMES[level]} {r.label()}: parent is not a READY {LEVEL_NAMES[level - 1].lower()}")
    if problems:
        raise LoadError("Workbook rows are not loadable:\n  " + "\n  ".join(problems[:20]))
    return rows, held, state_codes[0]


def read_boundaries(directory: Path, rows: dict[int, list[Row]]) -> tuple[dict[Key, str], list[Row]]:
    """GeoJSON geometry text per workbook row, and the rows of a level with a boundary file but no feature in it.
    The files carry only a node's own name, so a title used twice at one level can't be told apart and aborts
    the load."""
    boundaries: dict[Key, str] = {}
    problems: list[str] = []
    for level, (file_name, name_property) in BOUNDARY_FILES.items():
        by_title: dict[str, list[Row]] = defaultdict(list)
        for r in rows[level]:
            by_title[title_key(r.title)].append(r)
        problems += [f"{LEVEL_NAMES[level]} title {rs[0].title!r} is used {len(rs)} times; its boundary is ambiguous"
                     for rs in by_title.values() if len(rs) > 1]
        path = directory / file_name
        if not path.is_file():
            problems.append(f"{path} does not exist")
            continue
        with path.open(encoding="utf-8") as fh:
            features = json.load(fh)["features"]
        found: dict[str, list[dict]] = defaultdict(list)
        for feature in features:
            name = (feature.get("properties") or {}).get(name_property)
            if title_key(name if isinstance(name, str) else None) in by_title and feature.get("geometry"):
                found[title_key(name)].append(feature["geometry"])
        for key, geometries in found.items():
            if len(geometries) > 1:
                problems.append(f"{LEVEL_NAMES[level]} {by_title[key][0].title!r} has {len(geometries)} features in {file_name}")
            boundaries[by_title[key][0].key] = json.dumps(geometries[0])
    if problems:
        raise LoadError("Boundaries are not loadable:\n  " + "\n  ".join(problems[:20]))
    missing = [r for level in BOUNDARY_FILES for r in rows[level] if r.key not in boundaries]
    return boundaries, missing


# ── tenant DB ───────────────────────────────────────────────────────────────

@dataclass
class TenantLoad:
    tenant_id: int
    state_code: str
    schema: str
    level_titles: dict[int, Optional[str]]  # every region_type 2 level, including those the workbook lacks
    ids: dict[Key, int] = field(default_factory=dict)
    stats: dict[int, Counter] = field(default_factory=lambda: defaultdict(Counter))
    untouched: Counter = field(default_factory=Counter)
    untouched_under_loaded: Counter = field(default_factory=Counter)


@dataclass(frozen=True)
class Existing:
    id: int
    title: str
    parent_id: Optional[int]
    level: Optional[int]
    status: int


def _level_title(level_name: Any) -> Optional[str]:
    """``level_name`` is a JSONB list of ``{title, ...}``; the level's title is the first one."""
    if isinstance(level_name, str):
        try:
            level_name = json.loads(level_name)
        except ValueError:
            return collapse(level_name)
    if isinstance(level_name, list) and level_name and isinstance(level_name[0], dict):
        level_name = level_name[0]
    return collapse(level_name.get("title")) if isinstance(level_name, dict) else None


def _resolve_tenant(cur, state_lgd_code: str) -> tuple[int, str]:
    cur.execute("SELECT id, state_code FROM common_schema.tenant_master_table "
                "WHERE lgd_code = %s AND deleted_at IS NULL", (int(state_lgd_code),))
    found = cur.fetchall()
    if len(found) != 1:
        raise LoadError(f"Expected one live tenant with lgd_code {state_lgd_code}, found {len(found)}")
    return found[0]


def _path_keys(existing: dict[int, Existing]) -> dict[int, Optional[Key]]:
    """Each live row's (level, title path), or None when its parent chain is broken or skips a level."""
    keys: dict[int, Optional[Key]] = {}

    def key_of(row_id: int, seen: frozenset[int] = frozenset()) -> Optional[Key]:
        if row_id in keys:
            return keys[row_id]
        row = existing[row_id]
        key: Optional[Key] = None
        if row.level == 1 and row.parent_id is None:
            key = (1, (title_key(row.title),))
        elif row.level and row.level > 1 and row.parent_id in existing and row.parent_id not in seen:
            parent = key_of(row.parent_id, seen | {row_id})
            if parent is not None and parent[0] == row.level - 1:
                key = (row.level, parent[1] + (title_key(row.title),))
        keys[row_id] = key
        return key

    for row_id in existing:
        key_of(row_id)
    return keys


def load_tenant(conn, rows: dict[int, list[Row]], state_lgd_code: str) -> TenantLoad:
    cur = conn.cursor()
    tenant_id, state_code = _resolve_tenant(cur, state_lgd_code)
    schema = f"tenant_{state_code.lower()}"
    cur.execute("SELECT to_regclass(%s)", (f'"{schema}".department_location_master_table',))
    if cur.fetchone()[0] is None:
        raise LoadError(f"{schema}.department_location_master_table does not exist")
    table = sql.SQL("{}.department_location_master_table").format(sql.Identifier(schema))

    cur.execute(sql.SQL("SELECT id, level, level_name FROM {}.location_config_master_table "
                        "WHERE region_type = %s AND deleted_at IS NULL").format(sql.Identifier(schema)),
                (REGION_TYPE_DEPARTMENT,))
    configs: dict[int, list[tuple[int, Optional[str]]]] = defaultdict(list)
    for config_id, level, level_name in cur.fetchall():
        configs[level].append((config_id, _level_title(level_name)))
    bad = [f"level {level}: expected one {name!r}, found {[t for _, t in configs.get(level, [])]}"
           for level, name in LEVEL_NAMES.items()
           if len(configs.get(level, [])) != 1 or title_key(configs[level][0][1]) != title_key(name)]
    if bad:
        raise LoadError(f"{schema}.location_config_master_table (region_type {REGION_TYPE_DEPARTMENT}) does not "
                        f"match the workbook:\n  " + "\n  ".join(bad))
    config_ids = {level: configs[level][0][0] for level in LEVEL_NAMES}
    level_of_config = {config_id: level for level, entries in configs.items() for config_id, _ in entries}
    load = TenantLoad(tenant_id, state_code, schema,
                      {level: entries[0][1] or f"level {level}" for level, entries in sorted(configs.items())})

    cur.execute(sql.SQL("SELECT id, title, parent_id, department_location_config_id, status "
                        "FROM {} WHERE deleted_at IS NULL").format(table))
    existing = {id_: Existing(id_, title, parent_id, level_of_config.get(config_id), status)
                for id_, title, parent_id, config_id, status in cur.fetchall()}
    path_keys = _path_keys(existing)
    by_key: dict[Key, list[Existing]] = defaultdict(list)
    for row_id, key in path_keys.items():
        if key is None:
            load.untouched["no department level or broken parent chain"] += 1
        else:
            by_key[key].append(existing[row_id])

    wanted = {r.key for level_rows in rows.values() for r in level_rows}
    clashes = [f"{LEVEL_NAMES[k[0]]} {' / '.join(k[1])}: ids {[e.id for e in v]}"
               for k, v in by_key.items() if k in wanted and len(v) > 1]
    if clashes:
        raise LoadError(f"{schema} has duplicate live rows to update:\n  " + "\n  ".join(clashes[:20]))

    for level in LEVEL_NAMES:
        inserts: dict[tuple[Optional[int], str], Key] = {}
        updates: list[tuple] = []
        for r in rows[level]:
            parent_id = load.ids[r.parent_key] if level > 1 else None
            match = by_key.get(r.key, [None])[0]
            if match is None:
                inserts[(parent_id, r.title)] = r.key
                continue
            load.ids[r.key] = match.id
            changes = [name for name, changed in (
                ("title", match.title != r.title), ("status", match.status != ACTIVE)) if changed]
            if changes:
                updates.append((r.title, ACTIVE, match.id))
                load.stats[level]["updated"] += 1
                load.stats[level].update(f"  {name} changed" for name in changes)
            else:
                load.stats[level]["unchanged"] += 1
        if inserts:
            returned = execute_values(
                cur, sql.SQL("INSERT INTO {} (title, department_location_config_id, parent_id, status) "
                             "VALUES %s RETURNING id, parent_id, title").format(table).as_string(conn),
                [(title, config_ids[level], parent_id, ACTIVE) for parent_id, title in inserts],
                page_size=PAGE_SIZE, fetch=True)
            load.ids.update((inserts[(parent_id, title)], id_) for id_, parent_id, title in returned)
            load.stats[level]["inserted"] += len(returned)
        if updates:
            cur.executemany(sql.SQL("UPDATE {} SET title = %s, status = %s, updated_at = NOW() "
                                    "WHERE id = %s").format(table).as_string(conn), updates)

    loaded_ids = set(load.ids.values())
    for key, matches in by_key.items():
        if key not in wanted:
            for e in matches:
                load.untouched[load.level_titles[key[0]]] += 1
                if e.parent_id in loaded_ids:
                    load.untouched_under_loaded[load.level_titles[key[0]]] += 1
    return load


# ── analytics DB ────────────────────────────────────────────────────────────

@dataclass
class AnalyticsLoad:
    postgis_schema: str
    stats: dict[int, Counter] = field(default_factory=lambda: defaultdict(Counter))
    untouched: Counter = field(default_factory=Counter)
    same_title: list[str] = field(default_factory=list)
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

    # No unique key to upsert on: keep other writers out until commit (reads still go through).
    cur.execute(f"LOCK TABLE {DIM_TABLE} IN SHARE ROW EXCLUSIVE MODE")
    cur.execute(f"SELECT department_id, department_level, title FROM {DIM_TABLE} WHERE tenant_id = %s",
                (tenant.tenant_id,))
    present = cur.fetchall()
    ours = {tenant.ids[r.key]: r for level_rows in rows.values() for r in level_rows}
    twice = sorted(dept_id for dept_id, n in Counter(d for d, _, _ in present).items() if n > 1 and dept_id in ours)
    if twice:
        raise LoadError(f"{DIM_TABLE} already has several rows for tenant {tenant.tenant_id}, department_id {twice}")
    present_ids = {dept_id for dept_id, _, _ in present}
    our_titles = {(r.level, title_key(r.title)) for r in ours.values()}
    for dept_id, level, title in present:
        if dept_id in ours:
            continue
        load.untouched[tenant.level_titles.get(level, f"level {level}")] += 1
        if (level, title_key(title)) in our_titles:
            load.same_title.append(f"department_id {dept_id}: {LEVEL_NAMES[level]} {title}")

    values: list[tuple] = []
    for dept_id, r in ours.items():
        path = [tenant.ids[(k, r.key[1][:k])] if k <= r.level else None for k in range(1, ANALYTICS_LEVELS + 1)]
        values.append((dept_id, tenant.tenant_id, tenant.level_titles[r.level], r.title, r.level, *path,
                       boundaries.get(r.key)))
        load.stats[r.level]["existing" if dept_id in present_ids else "inserted"] += 1

    level_columns = [f"level_{k}_dept_id" for k in range(1, ANALYTICS_LEVELS + 1)]
    source_columns = ["department_id", "tenant_id", "department_c_name", "title", "department_level",
                      *level_columns, "geojson"]
    source = sql.SQL("(VALUES %s) AS s ({})").format(sql.SQL(", ").join(map(sql.Identifier, source_columns)))
    template = "(" + ", ".join(["%s::int"] * 2 + ["%s::varchar"] * 2 + ["%s::int"] * (1 + ANALYTICS_LEVELS)
                               + ["%s::text"]) + ")"
    geom = sql.SQL("{multi}({extract}({force2d}({valid}({srid}({from_json}(s.geojson), 4326))), 3))").format(
        multi=pg("ST_Multi"), extract=pg("ST_CollectionExtract"), force2d=pg("ST_Force2D"),
        valid=pg("ST_MakeValid"), srid=pg("ST_SetSRID"), from_json=pg("ST_GeomFromGeoJSON"))
    copied = ["department_c_name", "title", "department_level", *level_columns]
    update = sql.SQL("""
        UPDATE {table} AS d SET {assignments}, geom = COALESCE({geom}, d.geom), updated_at = NOW()
        FROM {source}
        WHERE d.tenant_id = s.tenant_id AND d.department_id = s.department_id
    """).format(table=sql.SQL(DIM_TABLE), source=source, geom=geom, assignments=sql.SQL(", ").join(
        sql.SQL("{0} = s.{0}").format(sql.Identifier(c)) for c in copied))
    insert = sql.SQL("""
        INSERT INTO {table} (department_id, tenant_id, {columns}, geom, created_at, updated_at)
        SELECT s.department_id, s.tenant_id, {source_columns}, {geom}, NOW(), NOW()
        FROM {source}
        WHERE NOT EXISTS (SELECT 1 FROM {table} AS d
                          WHERE d.tenant_id = s.tenant_id AND d.department_id = s.department_id)
    """).format(table=sql.SQL(DIM_TABLE), source=source, geom=geom,
                columns=sql.SQL(", ").join(map(sql.Identifier, copied)),
                source_columns=sql.SQL(", ").join(sql.SQL("s.{}").format(sql.Identifier(c)) for c in copied))
    for statement in (update, insert):
        execute_values(cur, statement.as_string(conn), values, template=template, page_size=PAGE_SIZE)

    cur.execute(sql.SQL("""
        SELECT department_level, COUNT(*), COUNT(geom),
               COUNT(*) FILTER (WHERE geom IS NOT NULL AND (
                   NOT {is_valid}(geom) OR {is_empty}(geom) OR {srid}(geom) <> 4326
                   OR {ndims}(geom) <> 2 OR {geometry_type}(geom) <> 'MULTIPOLYGON'))
        FROM {table}
        WHERE tenant_id = %s AND department_id = ANY(%s)
        GROUP BY department_level ORDER BY department_level
    """).format(table=sql.SQL(DIM_TABLE), is_valid=pg("ST_IsValid"), is_empty=pg("ST_IsEmpty"),
                srid=pg("ST_SRID"), ndims=pg("ST_NDims"), geometry_type=pg("GeometryType")),
        (tenant.tenant_id, list(ours)))
    load.geometry = {level: (n, with_geom, bad) for level, n, with_geom, bad in cur.fetchall()}
    counts = {level: v[0] for level, v in load.geometry.items()}
    expected = Counter(r.level for r in ours.values())
    if counts != dict(expected):
        raise LoadError(f"{DIM_TABLE} rows after the load {counts} differ from the workbook's {dict(expected)}")
    bad = {LEVEL_NAMES[level]: v[2] for level, v in load.geometry.items() if v[2]}
    if bad:
        raise LoadError(f"Stored geometries are invalid, empty, or not 2D SRID-4326 MULTIPOLYGON: {bad}")
    return load


# ── entry point ─────────────────────────────────────────────────────────────

def _target(conn) -> str:
    return f"{conn.info.dbname} on {conn.info.host}:{conn.info.port} as {conn.info.user}"


def _print_report(tenant: TenantLoad, analytics: AnalyticsLoad, held: Counter, missing: list[Row]) -> None:
    print(f"\nTenant {tenant.tenant_id} ({tenant.state_code}), schema {tenant.schema}; "
          f"PostGIS in {analytics.postgis_schema}")
    print(f"\n{'level':<12} {'tenant: inserted':>16} {'updated':>8} {'unchanged':>10} "
          f"{'analytics: inserted':>20} {'existing':>9} {'with geom':>10}")
    for level, name in LEVEL_NAMES.items():
        t, a = tenant.stats[level], analytics.stats[level]
        print(f"{name:<12} {t['inserted']:>16} {t['updated']:>8} {t['unchanged']:>10} "
              f"{a['inserted']:>20} {a['existing']:>9} {analytics.geometry.get(level, (0, 0))[1]:>10}")
    changes = Counter()
    for counter in tenant.stats.values():
        changes.update({k.strip(): v for k, v in counter.items() if k.startswith("  ")})
    if changes:
        print("tenant updates by change: " + ", ".join(f"{k} {v}" for k, v in sorted(changes.items())))
    if held:
        print("held back (ON_HOLD): " + ", ".join(f"{LEVEL_NAMES[k]} {v}" for k, v in sorted(held.items())))
    if missing:
        print(f"no boundary ({len(missing)}): " + "; ".join(r.label() for r in missing[:20]))
    if tenant.untouched:
        print("tenant rows not in the workbook, left as they are: "
              + ", ".join(f"{k} {v}" for k, v in tenant.untouched.items()))
    if tenant.untouched_under_loaded:
        print("  of which children of a loaded row: "
              + ", ".join(f"{k} {v}" for k, v in tenant.untouched_under_loaded.items()))
    if analytics.untouched:
        print("analytics rows not in the workbook, left as they are: "
              + ", ".join(f"{k} {v}" for k, v in analytics.untouched.items()))
    if analytics.same_title:
        print(f"analytics rows with a loaded row's level and title but another department_id "
              f"({len(analytics.same_title)}): " + "; ".join(analytics.same_title[:20]))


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
        rows, held, state_lgd_code = read_workbook(args.workbook)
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
        tenant = load_tenant(tenant_conn, rows, state_lgd_code)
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
