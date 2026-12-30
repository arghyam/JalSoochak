"""Load Rajasthan's department tree as far as it is known: the state, alone.

    tenant DB     tenant_<state_code>.department_location_master_table   one level 1 row
    analytics DB  analytics_schema.dim_department_location_table          the same row (department_id = its id)

Until PHED's zones, circles, divisions and sub-divisions arrive, every scheme is mapped to this row. Its title is
the tenant's own (common_schema.tenant_master_table), because the dashboard finds the department root by that name.
Its boundary is copied from the state's LGD row in analytics: when that gets one, re-run this to copy it here.

The tenant must have exactly department levels 1 to 5: once a department row exists, the app can rename levels but
not add or remove them. A live level 1 row with the same title is reused (made ACTIVE, its title text corrected);
one with another title, or a second one, aborts the load. Rows below the state are never touched.

Dry run by default: both transactions are rolled back after the report. ``--commit`` commits the tenant DB, then
the analytics DB; a re-run is safe if the second commit fails.

Connections come from the environment only (libpq URI or key=value DSN; both may name the same DB):
    TENANT_DB_URL      database holding common_schema and tenant_<state_code>
    ANALYTICS_DB_URL   database holding analytics_schema

Usage (needs psycopg2):
    python load_dept_state.py [--commit]
"""

from __future__ import annotations

import argparse
import os
import sys
from dataclasses import dataclass
from typing import Optional

import psycopg2
from psycopg2 import sql

STATE_LGD_CODE = 8
STATE_LEVEL = 1
DEPARTMENT_LEVELS = [1, 2, 3, 4, 5]
REGION_TYPE_DEPARTMENT = 2
ACTIVE = 1
APPLICATION_NAME = "dept-state-loader"
DIM_TABLE = "analytics_schema.dim_department_location_table"


class LoadError(Exception):
    """A precondition failed; nothing is committed."""


@dataclass(frozen=True)
class State:
    tenant_id: int
    state_code: str
    schema: str
    title: str
    level_title: str
    department_id: int
    action: str


def load_tenant(conn) -> State:
    cur = conn.cursor()
    cur.execute("SELECT id, state_code, btrim(title) FROM common_schema.tenant_master_table "
                "WHERE lgd_code = %s AND deleted_at IS NULL", (STATE_LGD_CODE,))
    tenants = cur.fetchall()
    if len(tenants) != 1 or not tenants[0][2]:
        raise LoadError(f"Expected one live, titled tenant with lgd_code {STATE_LGD_CODE}, found {tenants}")
    tenant_id, state_code, title = tenants[0]
    schema = f"tenant_{state_code.strip().lower()}"
    table = sql.Identifier(schema, "department_location_master_table")

    cur.execute(sql.SQL("SELECT level, id, level_name->0->>'title' FROM {} "
                        "WHERE region_type = %s AND deleted_at IS NULL ORDER BY level")
                .format(sql.Identifier(schema, "location_config_master_table")), (REGION_TYPE_DEPARTMENT,))
    configs = cur.fetchall()
    if [level for level, _, _ in configs] != DEPARTMENT_LEVELS:
        raise LoadError(f"{schema} must have department levels {DEPARTMENT_LEVELS}, found "
                        f"{[(level, name) for level, _, name in configs]}")
    _, config_id, level_title = configs[0]

    # Nothing in the table stops a second state row, so keep other writers out until the transaction ends.
    cur.execute(sql.SQL("LOCK TABLE {} IN SHARE ROW EXCLUSIVE MODE").format(table))
    cur.execute(sql.SQL("SELECT id, title, parent_id, status FROM {} "
                        "WHERE department_location_config_id = %s AND deleted_at IS NULL").format(table), (config_id,))
    live = cur.fetchall()
    if len(live) > 1 or any(t.strip().casefold() != title.casefold() or parent is not None for _, t, parent, _ in live):
        raise LoadError(f"{schema} already has other level 1 department rows (id, title, parent, status): {live}")

    if not live:
        cur.execute(sql.SQL("INSERT INTO {} (title, department_location_config_id, status) VALUES (%s, %s, %s) "
                            "RETURNING id").format(table), (title, config_id, ACTIVE))
        department_id, action = cur.fetchone()[0], "inserted"
    else:
        department_id, stored_title, _, status = live[0]
        action = "unchanged"
        if (stored_title, status) != (title, ACTIVE):
            cur.execute(sql.SQL("UPDATE {} SET title = %s, status = %s, updated_at = NOW() WHERE id = %s")
                        .format(table), (title, ACTIVE, department_id))
            action = "updated"
    return State(tenant_id, state_code, schema, title, level_title or "State", department_id, action)


def load_analytics(conn, state: State) -> tuple[str, bool]:
    """What was done to the analytics row, and whether it now has a boundary."""
    cur = conn.cursor()
    cur.execute("SELECT state_code FROM analytics_schema.dim_tenant_table WHERE tenant_id = %s", (state.tenant_id,))
    found = cur.fetchone()
    if found is None or found[0].strip().lower() != state.state_code.strip().lower():
        raise LoadError(f"analytics_schema.dim_tenant_table has no tenant {state.tenant_id} "
                        f"with state_code {state.state_code} (found {found[0] if found else 'none'})")
    cur.execute("SELECT lgd_id FROM analytics_schema.dim_lgd_location_table WHERE tenant_id = %s AND lgd_level = %s",
                (state.tenant_id, STATE_LEVEL))
    lgd_states = [lgd_id for (lgd_id,) in cur.fetchall()]
    if len(lgd_states) != 1:
        raise LoadError(f"Expected one LGD state row for tenant {state.tenant_id} in analytics, found {lgd_states}")

    # No unique key to upsert on: keep other writers out until the transaction ends (reads still go through).
    cur.execute(f"LOCK TABLE {DIM_TABLE} IN SHARE ROW EXCLUSIVE MODE")
    cur.execute(f"SELECT department_id, department_level, title FROM {DIM_TABLE} "
                "WHERE tenant_id = %s AND (department_level = %s OR department_id = %s)",
                (state.tenant_id, STATE_LEVEL, state.department_id))
    present = cur.fetchall()
    if len(present) > 1 or any(row[:2] != (state.department_id, STATE_LEVEL) for row in present):
        raise LoadError(f"{DIM_TABLE} already has other rows for this state (id, level, title): {present}")

    values = {"tenant": state.tenant_id, "id": state.department_id, "level": STATE_LEVEL, "title": state.title,
              "level_title": state.level_title, "lgd_state": lgd_states[0]}
    lgd_geom = ("(SELECT geom FROM analytics_schema.dim_lgd_location_table "
                "WHERE tenant_id = %(tenant)s AND lgd_id = %(lgd_state)s)")
    if present:
        cur.execute(f"""
            UPDATE {DIM_TABLE}
            SET department_c_name = %(level_title)s, title = %(title)s, level_1_dept_id = %(id)s,
                geom = COALESCE({lgd_geom}, geom), updated_at = NOW()
            WHERE tenant_id = %(tenant)s AND department_id = %(id)s
            RETURNING geom IS NOT NULL
        """, values)
    else:
        cur.execute(f"""
            INSERT INTO {DIM_TABLE} (department_id, tenant_id, department_c_name, title, department_level,
                                     level_1_dept_id, geom, created_at, updated_at)
            VALUES (%(id)s, %(tenant)s, %(level_title)s, %(title)s, %(level)s, %(id)s, {lgd_geom}, NOW(), NOW())
            RETURNING geom IS NOT NULL
        """, values)
    return "refreshed" if present else "inserted", cur.fetchone()[0]


def _target(conn) -> str:
    return f"{conn.info.dbname} on {conn.info.host}:{conn.info.port} as {conn.info.user}"


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--commit", action="store_true", help="commit; without it everything is rolled back")
    args = parser.parse_args(argv)
    urls = [os.environ.get(name) for name in ("TENANT_DB_URL", "ANALYTICS_DB_URL")]
    if not all(urls):
        parser.error("set TENANT_DB_URL and ANALYTICS_DB_URL")

    connections = []
    try:
        for url in urls:
            connections.append(psycopg2.connect(url, application_name=APPLICATION_NAME))
        tenant_conn, analytics_conn = connections
        for conn in connections:
            with conn.cursor() as cur:
                cur.execute("SET LOCAL lock_timeout = '10s'")
        print(f"tenant DB:    {_target(tenant_conn)}\nanalytics DB: {_target(analytics_conn)}", flush=True)

        state = load_tenant(tenant_conn)
        analytics_action, has_boundary = load_analytics(analytics_conn, state)
        print(f"\nTenant {state.tenant_id} ({state.state_code}), schema {state.schema}"
              f"\n{state.level_title} {state.title!r}, department id {state.department_id}"
              f"\n  tenant row:    {state.action}"
              f"\n  analytics row: {analytics_action}, {'with' if has_boundary else 'no'} boundary")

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
        return 0
    except LoadError as e:
        print(f"\nABORTED, nothing committed: {e}", file=sys.stderr)
        return 1
    finally:
        for conn in connections:
            conn.close()  # rolls back whatever was not committed


if __name__ == "__main__":
    sys.exit(main())
