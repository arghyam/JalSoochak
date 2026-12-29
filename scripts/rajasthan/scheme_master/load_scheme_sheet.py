"""Load Rajasthan's scheme sheet: one scheme per row, with the villages the LGD master doesn't have.

    tenant DB     tenant_<state_code>.lgd_location_master_table          the villages in ``NEW_VILLAGES``
                  tenant_<state_code>.scheme_master_table                the schemes
                  tenant_<state_code>.scheme_lgd_mapping_table           each scheme's village
                  tenant_<state_code>.scheme_department_mapping_table    each scheme to the state's department row
    analytics DB  analytics_schema.dim_lgd_location_table                the new villages (no geom)
                  analytics_schema.dim_scheme_table                      the schemes' rows

A sheet row is one village of a bigger IMIS scheme, with its own connections and valve operator, and loads as a
scheme of its own:
    name               the VTC name; one typed in a single case gets capitalised words ('BAGOT' → 'Bagot')
    centre_scheme_id   the IMIS id, shared by the rows
    state_scheme_id    the sheet has none, so an artificial one: 'TMP-00001', 'TMP-00002', … in sheet order, going on
                       from the highest number in the table, deleted schemes included
    fhtc_count         achieved FHTC; planned_fhtc = planned; house_hold_count 0
    coordinates        the sheet mixes decimal degrees with degrees-minutes-seconds typed as a decimal (26.573268 for
                       26°57'32.68"). Of the two readings, the one nearer to the village's panchayat is stored, in
                       decimal degrees; none when both are over ``MAX_KM_FROM_PANCHAYAT`` away
    channel_id, k_factor, state_scheme_code   NULL, as after a UI upload

A row is skipped, untouched, when a live scheme with its IMIS id is already mapped to its village, so a re-run inserts
nothing twice and a replaced artificial id stays replaced. The shared steps, and the SQL that writes the analytics
rows as scheme-service's SCHEME_MAPPINGS_REPLACED event would, are ``scripts/punjab/scheme_master``'s.

Needs the LGD master (``lgd_master``) and the state's department row (``dept_master``) loaded first. Analytics' Redis
caches are not cleared.

Dry run by default: both transactions are rolled back after the report. ``--commit`` commits the tenant DB, then the
analytics DB, and writes ``--ids-out``: each sheet row's state scheme id, for the operator upload. A re-run is safe if
the second commit fails.

Connections come from the environment only (libpq URI or key=value DSN; both may name the same DB):
    TENANT_DB_URL      database holding common_schema and tenant_<state_code>
    ANALYTICS_DB_URL   database holding analytics_schema

Usage (needs openpyxl and psycopg2), from this directory:
    python load_scheme_sheet.py --sheet "../data/Rajasthan Scheme Master Data Acquisition - Parbatsar.xlsx" \
        --ids-out ../output/rajasthan_scheme_ids_parbatsar.xlsx --actor-user-id N [--commit]
"""

from __future__ import annotations

import argparse
import os
import sys
import uuid
from collections import Counter, defaultdict
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Optional

import psycopg2
from openpyxl import Workbook, load_workbook
from psycopg2 import sql
from psycopg2.extras import execute_values

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "punjab" / "scheme_master"))
import load_scheme_register as shared  # noqa: E402
from load_scheme_register import LoadError, PANCHAYAT, VILLAGE  # noqa: E402

APPLICATION_NAME = "scheme-sheet-loader"
STATE_LGD_CODE = "8"
DEPARTMENT_STATE_LEVEL = 1
DEPARTMENT_MAPPING_LEVEL = "state"
STATE_ID_PREFIX = "TMP-"
STATE_ID_DIGITS = 5
MAX_KM_FROM_PANCHAYAT = 3.0

WORK_STATUS_CODES = {"complete": shared.WORK_STATUS_CODES["Completed"]}
OPERATING_STATUS_CODES = {"ongoing": shared.OPERATING_STATUS_CODES["Operative"]}

IMIS_ID, VTC_NAME, WORK_STATUS, OPERATIONAL_STATUS = "IMIS Id", "VTC Name", "Work Status", "Operational Status"
ACHIEVED, PLANNED, LATITUDE, LONGITUDE = "achieved_fhtc", "planned_fhtc", "Latitude", "Longitude"
VILLAGE_CODE, VILLAGE_NAME = "village LGD Code", "Village Name"
HEADERS = (IMIS_ID, VTC_NAME, WORK_STATUS, OPERATIONAL_STATUS, ACHIEVED, PLANNED, LATITUDE, LONGITUDE, VILLAGE_CODE,
           VILLAGE_NAME)

# Panchayat → villages of the sheet that the LGD boundary files, and so the LGD master, don't have. Placed by the
# sheet's coordinates in the panchayat shapes of Parbatsar block (user, 2026-12-29); Naka Basti is 0.7 km outside
# Manglana, and Manglana itself, whose coordinates are unusable, goes by its name.
NEW_VILLAGES = {
    "40730": ("83521", "83523"),            # Bhadwa: Gujron Ki Dhani, Jhunjharpura
    "40732": ("83494", "83495"),            # Bidiyad: Deogarh, Kishorpura
    "40733": ("83533",),                    # Bithwaliya: Antroli Sanga
    "40737": ("83538", "902087"),           # Gular: Jagdishpura, Shiv Nagar
    "40738": ("83525", "83526"),            # Harnawa: Garhi, Hukmpura
    "40742": ("83588",),                    # Kaletara: Kaletara
    "40744": ("83514",),                    # Kinsariya: Basra
    "40745": ("83601",),                    # Kundari: Gorji Ka Pura
    "40747": ("83498", "83499", "83500"),   # Manglana: Manglana, Gurah, Naka Basti
    "40750": ("83578",),                    # Netiyas: Jalampura
    "40752": ("83583",),                    # Peelwa: Malas Charnan
    "40756": ("83519", "915954"),           # Rohindi: Haripura, Siyothgarh
    "40757": ("83509", "936945"),           # Runija: Shyampura, Shiv Sagar
    "294401": ("83606",),                   # Raghunathpura: Peeh
    "800539": ("83507",),                   # Parbatsar (M): Parbatsar (rural)
}
PANCHAYAT_OF_NEW_VILLAGE = {village: panchayat for panchayat, villages in NEW_VILLAGES.items()
                            for village in villages}

LatLon = tuple[float, float]


# ── sheet ───────────────────────────────────────────────────────────────────

@dataclass
class Scheme:
    row: int
    centre_id: str
    name: str
    work_status: int
    operating_status: int
    achieved: int
    planned: int
    sheet_point: LatLon
    village_code: str
    village_name: str
    point: Optional[LatLon] = None        # as stored
    point_note: str = ""
    id: Optional[int] = None
    state_id: Optional[str] = None
    inserted: bool = False


def _name(value: Any) -> str:
    return shared.lgd_title(" ".join(str(value or "").split()))


def read_sheet(path: Path) -> list[Scheme]:
    wb = load_workbook(path, data_only=True)
    if len(wb.worksheets) != 1:
        raise LoadError(f"{path.name} must have one sheet, has {wb.sheetnames}")
    rows = wb.worksheets[0].iter_rows(values_only=True)
    column = {str(header or "").strip(): i for i, header in enumerate(next(rows))}
    missing = [h for h in HEADERS if h not in column]
    if missing:
        raise LoadError(f"{path.name} has no column {', '.join(missing)}")

    schemes, problems = [], []
    for number, values in enumerate(rows, start=2):
        if all(v is None for v in values):
            continue
        cell = {h: values[column[h]] for h in HEADERS}
        bad = [h for h in (IMIS_ID, ACHIEVED, PLANNED, VILLAGE_CODE)
               if type(cell[h]) is not int or not 0 <= cell[h] <= shared.INT_MAX]
        bad += [h for h in (LATITUDE, LONGITUDE) if type(cell[h]) not in (int, float)]
        bad += [h for h in (VTC_NAME, VILLAGE_NAME) if not 0 < len(_name(cell[h])) <= 255]
        work = WORK_STATUS_CODES.get(str(cell[WORK_STATUS]).strip().casefold())
        operating = OPERATING_STATUS_CODES.get(str(cell[OPERATIONAL_STATUS]).strip().casefold())
        bad += [h for h, code in ((WORK_STATUS, work), (OPERATIONAL_STATUS, operating)) if code is None]
        if bad:
            problems.append(f"row {number}: " + ", ".join(f"{h} {cell[h]!r}" for h in bad))
            continue
        schemes.append(Scheme(number, str(cell[IMIS_ID]), _name(cell[VTC_NAME]), work, operating, cell[ACHIEVED],
                              cell[PLANNED], (float(cell[LATITUDE]), float(cell[LONGITUDE])), str(cell[VILLAGE_CODE]),
                              _name(cell[VILLAGE_NAME])))
    shared_villages = [code for code, n in Counter(s.village_code for s in schemes).items() if n > 1]
    if shared_villages:
        problems.append(f"more than one row for village {', '.join(shared_villages)}")
    if problems or not schemes:
        raise LoadError(f"{path.name} is not loadable:\n  " + "\n  ".join(problems[:20] or ["no rows"]))
    return schemes


# ── tenant DB ───────────────────────────────────────────────────────────────

@dataclass
class Tenant:
    load: shared.TenantLoad               # what the shared steps read and fill
    village_ids: dict[str, int]
    department: tuple[int, str]


def resolve_tenant(conn, schemes: list[Scheme], actor_id: int) -> Tenant:
    """Finds what the schemes hang on, and inserts the new villages."""
    cur = conn.cursor()
    tenant_id, state_code = shared._resolve_tenant(cur, STATE_LGD_CODE)
    schema = f"tenant_{state_code.lower()}"
    shared._check_tables(cur, schema)
    cur.execute(sql.SQL("LOCK TABLE {}, {} IN SHARE ROW EXCLUSIVE MODE").format(
        shared._t(schema, "lgd_location_master_table"), shared._t(schema, "scheme_master_table")))
    load = shared.TenantLoad(tenant_id, state_code, schema, *shared._resolve_actor(cur, schema, actor_id))

    configs = shared._config_ids(cur, schema, shared.REGION_TYPE_LGD, shared.LGD_LEVELS)
    load.level_titles = {level: shared._level_title(name, level) for level, (_, name) in configs.items()}
    level_of_config = {config_id: level for level, (config_id, _) in configs.items()}
    cur.execute(sql.SQL("SELECT id, lgd_code, title, parent_id, lgd_location_config_id FROM {} "
                        "WHERE deleted_at IS NULL").format(shared._t(schema, "lgd_location_master_table")))
    live: dict[shared.LgdKey, list[shared.LgdRow]] = defaultdict(list)
    for id_, code, title, parent_id, config_id in cur.fetchall():
        if config_id in level_of_config:
            row = shared.LgdRow(id_, level_of_config[config_id], (code or "").strip(), title, parent_id)
            live[(row.level, row.code)].append(row)
            load.lgd_rows[id_] = row

    additions = [shared.NewPlace(VILLAGE, s.village_code, s.village_name,
                                 (PANCHAYAT, PANCHAYAT_OF_NEW_VILLAGE[s.village_code]), [f"row {s.row}"])
                 for s in schemes if s.village_code in PANCHAYAT_OF_NEW_VILLAGE]
    shared._add_lgd(cur, conn, load, shared.Plan(STATE_LGD_CODE, [], [], {p.key: p for p in additions}, Counter()),
                    live, configs)
    unknown = [f"row {s.row}: village {s.village_code} {s.village_name!r} has {n} live rows, not 1"
               for s in schemes if (n := len(live.get((VILLAGE, s.village_code), []))) != 1]
    if unknown:
        raise LoadError(f"Villages are not in {schema}, nor in NEW_VILLAGES:\n  " + "\n  ".join(unknown[:20]))

    config_id, _ = shared._config_ids(cur, schema, shared.REGION_TYPE_DEPARTMENT,
                                      (DEPARTMENT_STATE_LEVEL,))[DEPARTMENT_STATE_LEVEL]
    cur.execute(sql.SQL("SELECT id, title FROM {} WHERE deleted_at IS NULL AND department_location_config_id = %s")
                .format(shared._t(schema, "department_location_master_table")), (config_id,))
    departments = cur.fetchall()
    if len(departments) != 1:
        raise LoadError(f"{schema} needs one live state department row, has {departments}")
    return Tenant(load, {s.village_code: live[(VILLAGE, s.village_code)][0].id for s in schemes}, departments[0])


def insert_schemes(conn, schemes: list[Scheme], tenant: Tenant) -> None:
    cur, load = conn.cursor(), tenant.load
    table = shared._t(load.schema, "scheme_master_table")
    lgd_mapping = shared._t(load.schema, "scheme_lgd_mapping_table")

    cur.execute(sql.SQL("""
        SELECT DISTINCT btrim(s.centre_scheme_id), m.parent_lgd_id, s.id, s.state_scheme_id
        FROM {} s JOIN {} m ON m.scheme_id = s.id AND m.deleted_at IS NULL
        WHERE s.deleted_at IS NULL AND btrim(s.centre_scheme_id) = ANY(%s) AND m.parent_lgd_id = ANY(%s)
    """).format(table, lgd_mapping), (sorted({s.centre_id for s in schemes}), list(tenant.village_ids.values())))
    live: dict[tuple[str, int], list[tuple[int, str]]] = defaultdict(list)
    for centre_id, village_id, id_, state_id in cur.fetchall():
        live[(centre_id, village_id)].append((id_, state_id))
    for s in schemes:
        found = live.get((s.centre_id, tenant.village_ids[s.village_code]), [])
        if len(found) > 1:
            raise LoadError(f"row {s.row}: village {s.village_code} already has schemes {found} "
                            f"with IMIS id {s.centre_id}")
        if found:
            s.id, s.state_id = found[0]

    new = [s for s in schemes if s.id is None]
    if new:
        cur.execute(sql.SQL("SELECT COALESCE(MAX(substring(state_scheme_id FROM %s)::int), 0) FROM {}").format(table),
                    (f"^{STATE_ID_PREFIX}([0-9]{{1,9}})$",))
        for number, s in enumerate(new, start=cur.fetchone()[0] + 1):
            s.state_id = f"{STATE_ID_PREFIX}{number:0{STATE_ID_DIGITS}d}"
        by_uuid = {str(uuid.uuid4()): s for s in new}
        returned = execute_values(cur, sql.SQL("""
            INSERT INTO {} (uuid, state_scheme_id, centre_scheme_id, scheme_name, fhtc_count, planned_fhtc,
                            house_hold_count, latitude, longitude, work_status, operating_status,
                            created_at, created_by, updated_at, updated_by)
            VALUES %s RETURNING id, uuid
        """).format(table).as_string(conn), [
            (u, s.state_id, s.centre_id, s.name, s.achieved, s.planned, 0, *(s.point or (None, None)), s.work_status,
             s.operating_status, load.actor, load.actor) for u, s in by_uuid.items()],
            template="(%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, NOW(), %s, NOW(), %s)",
            page_size=shared.PAGE_SIZE, fetch=True)
        for id_, u in returned:
            by_uuid[u].id, by_uuid[u].inserted = id_, True

        for mapping, columns, rows in (
                (lgd_mapping, "scheme_id, parent_lgd_id, parent_lgd_level, created_by, updated_by",
                 [(s.id, tenant.village_ids[s.village_code], shared.LGD_MAPPING_LEVEL, load.actor, load.actor)
                  for s in new]),
                (shared._t(load.schema, "scheme_department_mapping_table"),
                 "scheme_id, parent_department_id, parent_department_level, created_by, updated_by",
                 [(s.id, tenant.department[0], DEPARTMENT_MAPPING_LEVEL, load.actor, load.actor) for s in new])):
            execute_values(cur, sql.SQL("INSERT INTO {} ({}) VALUES %s").format(
                mapping, sql.SQL(columns)).as_string(conn), rows, page_size=shared.PAGE_SIZE)
        cur.execute(sql.SQL("UPDATE {} SET version = version + 1, updated_at = NOW() WHERE resource_type = ANY(%s)")
                    .format(shared._t(load.schema, "data_versions_table")), (shared.REPORT_RESOURCE_TYPES,))

    load.analytics_scheme_ids = sorted(s.id for s in schemes)
    shared._read_analytics_payload(cur, load)


# ── coordinates ─────────────────────────────────────────────────────────────

def from_dms(value: float) -> Optional[float]:
    """The decimal degrees of DD.MMSSss, or None when the minutes or seconds are out of range."""
    degrees, digits = f"{value:.6f}".split(".")
    minutes, seconds = int(digits[:2]), int(digits[2:]) / 100
    return round(int(degrees) + minutes / 60 + seconds / 3600, 6) if minutes < 60 and seconds < 60 else None


def set_points(conn, schemes: list[Scheme], tenant: Tenant) -> None:
    """Picks the reading of each scheme's coordinates nearer to its panchayat's boundary in analytics."""
    cur = conn.cursor()
    cur.execute("SELECT n.nspname FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace "
                "WHERE e.extname = 'postgis'")
    postgis = cur.fetchone()
    if postgis is None:
        raise LoadError("PostGIS is not installed in the analytics database")

    readings, candidates = {}, []
    for s in schemes:
        dms = tuple(from_dms(v) for v in s.sheet_point)
        readings[s.row] = [("decimal", s.sheet_point)] + ([("DMS", dms)] if None not in dms else [])
        panchayat_id = tenant.load.lgd_rows[tenant.village_ids[s.village_code]].parent_id
        candidates += [(s.row, i, panchayat_id, lat, lon) for i, (_, (lat, lon)) in enumerate(readings[s.row])]
    found = execute_values(cur, sql.SQL("""
        SELECT v.sheet_row, v.reading, {pg}.ST_Distance(
                   d.geom::{pg}.geography, {pg}.ST_SetSRID({pg}.ST_MakePoint(v.lon, v.lat), 4326)::{pg}.geography) / 1000
        FROM (VALUES %s) AS v (sheet_row, reading, lgd_id, lat, lon)
        JOIN analytics_schema.dim_lgd_location_table d ON d.tenant_id = {tenant} AND d.lgd_id = v.lgd_id
        WHERE d.geom IS NOT NULL
        ORDER BY 1, 3, 2
    """).format(pg=sql.Identifier(postgis[0]), tenant=sql.Literal(tenant.load.tenant_id)).as_string(conn),
        candidates, template="(%s::int, %s::int, %s::int, %s::float8, %s::float8)", page_size=len(candidates),
        fetch=True)
    nearest: dict[int, tuple[int, float]] = {}
    for row, reading, km in found:
        nearest.setdefault(row, (reading, km))
    without = [str(s.row) for s in schemes if s.row not in nearest]
    if without:
        raise LoadError(f"No panchayat boundary in analytics for the villages of rows {', '.join(without)}")
    for s in schemes:
        reading, km = nearest[s.row]
        label, point = readings[s.row][reading]
        s.point, s.point_note = (point, label) if km <= MAX_KM_FROM_PANCHAYAT else (None, f"{km:.0f} km away")


# ── entry point ─────────────────────────────────────────────────────────────

def _target(conn) -> str:
    return f"{conn.info.dbname} on {conn.info.host}:{conn.info.port} as {conn.info.user}"


def _print_report(schemes: list[Scheme], tenant: Tenant, analytics: shared.AnalyticsLoad) -> None:
    load = tenant.load
    print(f"\nTenant {load.tenant_id} ({load.state_code}), schema {load.schema}; actor user {load.actor} "
          f"({load.actor_type}); department {tenant.department[0]} {tenant.department[1]!r}")

    print(f"\nVillages inserted {sum(new for _, new in load.added_lgd.values())}, "
          f"already live {sum(not new for _, new in load.added_lgd.values())}:")
    for (_, code), (id_, new) in sorted(load.added_lgd.items(), key=lambda kv: int(kv[0][1])):
        row = load.lgd_rows[id_]
        parent = load.lgd_rows[row.parent_id]
        print(f"  {code} {row.title!r} → id {id_} under {parent.code} {parent.title!r}"
              f"{'' if new else ' (already live)'}")
    for line in load.title_differs:
        print(f"  {line}")

    new = [s for s in schemes if s.inserted]
    print(f"\nSchemes inserted {len(new)}, already live (skipped, untouched) {len(schemes) - len(new)}")
    if new:
        print(f"  state scheme ids {new[0].state_id} to {new[-1].state_id}; "
              f"achieved FHTC {sum(s.achieved for s in new)}, planned {sum(s.planned for s in new)}")
        read_as = Counter(s.point_note for s in new if s.point)
        print("  coordinates read as " + ", ".join(f"{label} {n}" for label, n in read_as.items()))
        for s in new:
            if s.point is None:
                print(f"    left empty: row {s.row} {s.name} {s.sheet_point}, {s.point_note} from its panchayat")
        repeated = [name for name, n in Counter(s.name for s in new).items() if n > 1]
        if repeated:
            print(f"  names used more than once: {', '.join(repeated)}")

    print(f"\nAnalytics: dim_lgd_location_table upserted {analytics.lgd_rows}; dim_scheme_table {analytics.rows} rows "
          f"for {analytics.schemes} schemes ({analytics.rows_deleted} stale rows deleted)")


def write_ids(path: Path, schemes: list[Scheme]) -> None:
    wb = Workbook()
    ws = wb.active
    ws.title = "Scheme ids"
    ws.append(["sheet_row", "state_scheme_id", "centre_scheme_id", "scheme_name", "village_lgd_code"])
    for s in schemes:
        ws.append([s.row, s.state_id, s.centre_id, s.name, s.village_code])
    path.parent.mkdir(parents=True, exist_ok=True)
    wb.save(path)


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--sheet", type=Path, required=True)
    parser.add_argument("--ids-out", type=Path, required=True, help="workbook of the state scheme ids; --commit only")
    parser.add_argument("--actor-user-id", type=int, required=True, help="user_table id recorded as creator")
    parser.add_argument("--commit", action="store_true", help="commit; without it everything is rolled back")
    args = parser.parse_args(argv)
    urls = [os.environ.get(name) for name in ("TENANT_DB_URL", "ANALYTICS_DB_URL")]
    if not all(urls):
        parser.error("set TENANT_DB_URL and ANALYTICS_DB_URL")

    connections = []
    try:
        schemes = read_sheet(args.sheet)
        for url in urls:
            connections.append(psycopg2.connect(url, application_name=APPLICATION_NAME))
        tenant_conn, analytics_conn = connections
        for conn in connections:
            with conn.cursor() as cur:
                cur.execute("SET LOCAL lock_timeout = '10s'")
        print(f"tenant DB:    {_target(tenant_conn)}\nanalytics DB: {_target(analytics_conn)}", flush=True)

        tenant = resolve_tenant(tenant_conn, schemes, args.actor_user_id)
        set_points(analytics_conn, schemes, tenant)
        insert_schemes(tenant_conn, schemes, tenant)
        _print_report(schemes, tenant, shared.load_analytics(analytics_conn, tenant.load))

        if not args.commit:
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
        write_ids(args.ids_out, schemes)
        print(f"State scheme ids written to {args.ids_out}")
        return 0
    except LoadError as e:
        print(f"\nABORTED, nothing committed: {e}", file=sys.stderr)
        return 1
    finally:
        for conn in connections:
            conn.close()  # rolls back whatever was not committed


if __name__ == "__main__":
    sys.exit(main())
