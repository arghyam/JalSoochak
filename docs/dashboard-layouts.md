# Public dashboard layouts (per tenant)

**Scope:** how a tenant's public dashboard is laid out at each LGD and departmental level: which widgets
show, in what order, in rows of 1 to 3 columns, and with a few display options.

**Services:** `tenant-service` (the `DASHBOARD_LAYOUT` key, write-time validation, public read) and the
frontend public dashboard (built-in layouts, the renderer). analytics-service is unchanged.

**For:** whoever sets up or changes a tenant's dashboard, and whoever investigates a dashboard that doesn't
look as configured.

**Status:** tenant-service accepts, validates and serves the key. Layouts render only once the frontend
release that adds this feature is deployed (§10 step 3). That release draws them at every LGD and
departmental level, including a sixth level where the tenant's hierarchy has one. Until then, the deployed
frontend ignores a stored layout.

A tenant with no config sees today's dashboard with the supply-outage charts off, which is what every
deployment except dev shows today (§10 keeps dev as it is). Nothing has to be written for an existing
tenant.

---

## 1. What a tenant can and can't change

| Per tenant (this key) | Elsewhere |
| --- | --- |
| Which widgets each level shows, from a fixed catalogue (§4) | Widget titles and labels (frontend i18n) |
| Their order, in rows of 1 to 3 columns | Whether the map shows inside `MAP_PERFORMANCE`: the 12 `DISPLAY_*MAP*_LEVEL_N` keys (§4.3) |
| Which KPI tiles show, and in what order | The national page: a fixed layout, its outage row behind a deployment flag (§9) |
| The view and time scale a chart opens in | The `/staff` pages and their `SHOW_STAFF_OVERVIEW_*` flags |
| | Card sizes, colours, the breakpoint below which rows become one column |

Only data analytics already serves can be shown. A new widget is a code change in both repos (§11).

## 2. How a level is resolved

The config is one GENERIC tenant config key, `DASHBOARD_LAYOUT`, stored in
`common_schema.tenant_config_master_table`. It is **public**: the anonymous dashboard reads it through
`GET /api/v1/tenants/{tenantId}/config/public`, a call it already makes. A reload picks a change up at
once; an open dashboard keeps what it read for up to 5 minutes.

| Situation | The level shows |
| --- | --- |
| No row, `{"version": 1}`, or the level isn't listed | Its built-in layout (§6) |
| `{"useDefault": true}` | Its built-in layout |
| `{"rows": [...]}` | Those rows. A widget type the frontend doesn't know is skipped, and an invalid option is dropped (the widget uses its default), each with a `console.warn`. If nothing on the level can be drawn: its built-in layout |
| A `version` the frontend doesn't know, or a value it can't read | Every level's built-in layout |
| The public config call fails | Every level's built-in layout |

The dashboard waits for the config before drawing widgets (the filters show at once), so a layout never
flashes, and a widget that isn't shown makes no API calls.

To return a tenant to the built-ins, PUT `{"version": 1}`. There is no delete endpoint.

## 3. The config document

```json
{
  "version": 1,
  "levels": {
    "LGD_1": { "rows": [
      { "columns": 1, "widgets": [ { "type": "KPI_SUMMARY", "options": { "kpis": ["REGULARITY", "QUANTITY_LPCD"] } } ] },
      { "columns": 1, "widgets": [ { "type": "MAP_PERFORMANCE" } ] },
      { "columns": 2, "widgets": [
          { "type": "REGULARITY_PERFORMANCE", "options": { "defaultViewBy": "TIME", "defaultTimeScale": "MONTH" } },
          { "type": "QUANTITY_PERFORMANCE" } ] },
      { "columns": 2, "widgets": [ { "type": "SUPPLY_OUTAGE_REASONS" }, { "type": "SUPPLY_OUTAGE_DISTRIBUTION" } ] }
    ] },
    "LGD_2": { "useDefault": true }
  }
}
```

- `version` is required and must be `1`. `levels` is optional.
- A level entry is exactly one of `{"useDefault": true}` or `{"rows": [...]}`. Each entry is
  all-or-nothing: to change one row of a built-in layout, copy the built-in (§6) and edit the copy.
- A row has `columns` (1, 2 or 3) and 1 to `columns` widgets, left to right. Below the `lg` breakpoint
  every row becomes one column.
- A widget is `{"type": "...", "options": {...}}`; `options` is optional.

### 3.1 Level keys

| Key | LGD screen | Key | Departmental screen |
| --- | --- | --- | --- |
| `LGD_1` | State | `DEPARTMENT_1` | State |
| `LGD_2` | District | `DEPARTMENT_2` | Zone |
| `LGD_3` | Block | `DEPARTMENT_3` | Circle |
| `LGD_4` | Gram Panchayat | `DEPARTMENT_4` | Division |
| `LGD_5` | Village (leaf) | `DEPARTMENT_5` | Subdivision (leaf) |
| `LGD_6` | Habitation (leaf) | `DEPARTMENT_6` | Village (leaf) |

**A key is accepted only for a level the tenant's hierarchy of that type has:** its rows in
`tenant_<state>.location_config_master_table`, shown by
`GET /api/v1/tenants/{tenantId}/location-hierarchy/{LGD|DEPARTMENT}`. Every tenant today has levels 1-5 in
both, so `LGD_6` and `DEPARTMENT_6` are rejected everywhere until a tenant adds a sixth level. A hierarchy
level deeper than 6 has no dashboard level.

Levels 5 and 6 are both leaves. Picking a level-6 location narrows the level-5 view to that location's
schemes. The dashboard offers a sixth breadcrumb slot only to a tenant whose hierarchy has a level 6.

A stored layout isn't checked again when the hierarchy changes later. An entry for a level the tenant no
longer has is never used, and the next PUT is rejected until the entry is removed.

## 4. Catalogue

### 4.1 Widgets

| Widget | Levels 1-4 | Leaf (5-6) | Own row | Shows |
| --- | --- | --- | --- | --- |
| `KPI_SUMMARY` | ✓ | ✓ | ✓ | The KPI tiles |
| `MAP_PERFORMANCE` | ✓ | | ✓ | The map and the Performance Summary (§4.3) |
| `REGULARITY_PERFORMANCE` | ✓ | ✓ (time view only) | | Regularity by child region or over time |
| `QUANTITY_PERFORMANCE` | ✓ | ✓ (time view only) | | Quantity by child region or over time |
| `SUPPLY_OUTAGE_REASONS` | ✓ | ✓ | | Supply outage reasons |
| `SUPPLY_OUTAGE_DISTRIBUTION` | ✓ | | | Outage reasons by child region or over time |
| `READING_SUBMISSION_STATUS` | ✓ | ✓ | | Reading submission status |
| `READING_SUBMISSION_RATE` | ✓ | | | Reading submission rate by child region |
| `SCHEME_STATUS` | ✓ | | | Scheme status |
| `SCHEME_PERFORMANCE_TABLE` | ✓ | | | The schemes performance table |
| `READING_COMPLIANCE` | | ✓ | ✓ | The pump-operator card and table |

"Own row" widgets must be alone in a `columns: 1` row: they lay out their own columns. Each type appears at
most once per level.

The widget `SUPPLY_OUTAGE_REASONS` is unrelated to the config key of the same name (the tenant's reason
list).

### 4.2 Options

| Widget | Option | Values | Left out | Levels |
| --- | --- | --- | --- | --- |
| `KPI_SUMMARY` | `kpis` | Ordered, distinct, non-empty list of `SCHEMES_SUPPLYING_WATER`, `QUANTITY_MLD`, `QUANTITY_LPCD`, `REGULARITY`, `CRITICAL_SCHEMES` | All five, in that order | All |
| `REGULARITY_PERFORMANCE`, `QUANTITY_PERFORMANCE` | `defaultViewBy` | `GEOGRAPHY`, `TIME` | `GEOGRAPHY` | 1-4 (the leaf shows time only) |
| | `defaultTimeScale` | `DAY`, `WEEK`, `MONTH`, `QUARTER`, `YEAR` | `DAY` on entering the time view; at a leaf, the current scale | All |
| `SUPPLY_OUTAGE_DISTRIBUTION` | `defaultViewBy` | `GEOGRAPHY`, `TIME` | `GEOGRAPHY`. `TIME` falls back to `GEOGRAPHY` for a one-day range | 1-4 |
| | `defaultTimeScale` | As above | `DAY`, set only when no scale is set yet | 1-4 |

`defaultTimeScale` is the scale a chart takes when it enters its time view: when it opens in that view
(always, at a leaf) and whenever the user switches to it. Any other widget takes no options. Titles can't
be changed: they come from i18n.

### 4.3 The map

`MAP_PERFORMANCE` places the map and its Performance Summary. Whether the map itself shows is still decided
by the level's `DISPLAY_MAP_LGD_LEVEL_N` / `DISPLAY_DEPARTMENT_MAP_LEVEL_N` key, edited in the State Admin
UI. Leaving `MAP_PERFORMANCE` out hides both, whatever those keys say. Folding the map keys into the layout
is left for the State Admin layout editor.

## 5. Ready-made documents

Both are tested in tenant-service (valid for a tenant with levels 1-5 in both hierarchies) and copied to
the frontend's fixtures, whose tests check they draw as described.

| File | Use |
| --- | --- |
| [default-layout.json](../backend/tenant-service/src/test/resources/dashboard-layouts/default-layout.json) | The built-in layouts (§6) for `LGD_1-5` and `DEPARTMENT_1-5`. A starting point to edit |
| [with-outage-charts-layout.json](../backend/tenant-service/src/test/resources/dashboard-layouts/with-outage-charts-layout.json) | The same with today's outage rows: `[SUPPLY_OUTAGE_REASONS, SUPPLY_OUTAGE_DISTRIBUTION]` after Quantity at levels 1-4, and `[SUPPLY_OUTAGE_REASONS, READING_SUBMISSION_STATUS]` in place of the leaf's Submission Status row. **Dev's layout** (§10) |

[full-sample.json](../backend/tenant-service/src/test/resources/dashboard-layouts/full-sample.json) uses
every widget, option and level key (including `*_6`). It is a test fixture, not a layout to apply.

## 6. Built-in layouts

Owned by the frontend; each one passes the tenant-service validator.

| Level(s) | Rows (`·` separates rows) |
| --- | --- |
| `LGD_1`, `DEPARTMENT_1` | `KPI_SUMMARY` · `MAP_PERFORMANCE` · `REGULARITY_PERFORMANCE` · `QUANTITY_PERFORMANCE` · `[READING_SUBMISSION_STATUS, READING_SUBMISSION_RATE]` |
| `LGD_2`, `DEPARTMENT_2` | As level 1, then `[SCHEME_STATUS, SCHEME_PERFORMANCE_TABLE]` |
| `LGD_3`, `LGD_4`, `DEPARTMENT_3`, `DEPARTMENT_4` | `KPI_SUMMARY` · `MAP_PERFORMANCE` · `REGULARITY_PERFORMANCE` · `QUANTITY_PERFORMANCE` · `[SCHEME_STATUS, SCHEME_PERFORMANCE_TABLE]` · `[READING_SUBMISSION_STATUS, READING_SUBMISSION_RATE]` |
| `LGD_5`, `LGD_6`, `DEPARTMENT_5`, `DEPARTMENT_6` | `KPI_SUMMARY` · `REGULARITY_PERFORMANCE` · `QUANTITY_PERFORMANCE` · `READING_SUBMISSION_STATUS` · `READING_COMPLIANCE` |

No built-in layout has an outage widget.

## 7. Validation

tenant-service (`DashboardLayoutValidator`) checks the whole document on PUT and answers one 400 listing
every problem it finds, each with its path:

```text
DASHBOARD_LAYOUT has 2 problems: levels.LGD_6: this tenant's LGD hierarchy has no level 6 (it has levels 1-5); levels.LGD_2.rows[0]: KPI_SUMMARY must be alone in a 1-column row
```

Two things can hide the rest, so a PUT that fixes everything listed may still answer 400 with new problems:

- A value of the wrong JSON type (`"levels": []`, `"columns": "two"`) fails to bind before the validator
  runs. The 400 has only that error: `Invalid value for config key DASHBOARD_LAYOUT: ...`.
- At most 50 unknown properties are listed.

| Rule |
| --- |
| `version` is required and is `1` |
| No unknown properties anywhere in the structure (`options` is checked by the option rules instead) |
| At most 32 KB as stored: the value is public, and the national page fetches it for every tenant |
| Level keys are from §3.1 and exist in the tenant's hierarchy of that type |
| A level entry has exactly one of `"useDefault": true` or `rows`; `"useDefault": false` is an error |
| 1 to 20 rows; `columns` is 1, 2 or 3; 1 to `columns` widgets per row |
| A widget's `type` is known and allowed at the level, appears at most once per level, and an own-row type is alone in a 1-column row |
| `options` is an object, with only the options its type takes at that level (§4.2), each with a valid value |
| A `null` row, widget or `type` is reported with its path |

Nothing is stored, and no `TENANT_CONFIG_UPDATED` event is published, unless the whole PUT is valid.

The check is strict on write only. The dashboard reads leniently (§2), so a stored value never blanks the
dashboard, whichever repo is ahead.

## 8. Runbook: change a tenant's layout

Writing the key needs `SUPER_USER`, or `STATE_ADMIN` of that tenant. No UI edits it yet.

1. **Start from what's stored.** Read the current value, if there is one (no token needed):

   ```bash
   curl -s "$GATEWAY/api/v1/tenants/$TENANT_ID/config/public" | jq '.data.configs.DASHBOARD_LAYOUT'
   ```

   For a new layout, start from [default-layout.json](../backend/tenant-service/src/test/resources/dashboard-layouts/default-layout.json)
   and keep only the levels you change: a level left out keeps its built-in layout.
2. **Write it.** The body wraps the document in `configs`:

   ```bash
   jq '{configs: {DASHBOARD_LAYOUT: .}}' layout.json |
     curl -s -X PUT -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
       --data-binary @- "$GATEWAY/api/v1/tenants/$TENANT_ID/config"
   ```

   A 400 lists the problems found (§7). Fix them all and PUT again, until it answers 200: a wrong-type
   value or more than 50 unknown properties hides the rest.
3. **Check.** Reload the tenant's public dashboard and walk each
   level you changed, in both tabs if you changed both hierarchies. The browser console has a warning for
   anything that was skipped.
4. **Try it on staging first** for anything beyond a small change.

**Roll back:** PUT `{"version": 1}`. Every level returns to its built-in layout.

## 9. The national page

The national landing page has no tenant, so this key can't lay it out. It is drawn by the same renderer
from a fixed layout: KPI tiles, map, Regularity, Quantity, then an "Outage Reasons | Reading Submission
Rate" row only when the deployment's `config.js` sets **`SHOW_NATIONAL_SUPPLY_OUTAGE_CHARTS: true`**
(default `false`).

That flag replaces `SHOW_SUPPLY_OUTAGE_CHARTS`, which this release no longer reads: a tenant shows outage
charts only through its layout. **Keep the old key in `config.js`** until a rollback past this release is
no longer possible: the previous frontend still reads it, and without it shows no outage charts (§10).

## 10. Deploy order

**This feature's first release:**

1. Deploy tenant-service. Nothing changes for anyone.
2. **Dev** (the only deployment with `SHOW_SUPPLY_OUTAGE_CHARTS` on): PUT
   [with-outage-charts-layout.json](../backend/tenant-service/src/test/resources/dashboard-layouts/with-outage-charts-layout.json)
   for each dev tenant, and set `SHOW_NATIONAL_SUPPLY_OUTAGE_CHARTS: true` in dev's `config.js`.
3. Deploy the frontend. Dev looks as before; no other deployment needs a change.
4. **Level 6 check (dev):** create a test tenant whose LGD and departmental hierarchies have six levels (a
   hierarchy's structure can change only before its location data is seeded), seed a few level-6
   locations and schemes, and drill to level 6 in both tabs. Where GA4 is on, register `habitation_name`
   as a custom dimension if it should be reportable.

**Later catalogue changes** (a new widget, option or value): **frontend first, then tenant-service**, so a
value can't be stored before the renderer knows it.

**Rolling back:** frontend: redeploy the previous image. It reads `SHOW_SUPPLY_OUTAGE_CHARTS`, not the
new flag, and treats it as off when absent; if the key was dropped from dev's `config.js`, restore it
(`true`) first.
Config: PUT `{"version": 1}`. tenant-service: the previous image ignores the stored row.

**Before turning outage charts on in production** (a tenant layout with an outage widget, or the national
flag): ask the author of frontend commit `39b551b` (`fix:supply outage charts disabled`) why the charts
were hidden.

## 11. Changing the catalogue

Each repo keeps its own copy of the catalogue.

| Repo | Change |
| --- | --- |
| Frontend | The layout types, the widget catalogue (levels, own row, options schema, data needs), the widget registry and the widget; the built-in layouts if it should show by default |
| tenant-service | `enums/dashboardlayout` (`DashboardWidgetType` with its levels, own-row flag and options; `DashboardWidgetOption`, `DashboardKpi`, `DashboardViewBy`, `DashboardTimeScale`) |
| Both | The shared fixtures: add the new value to `full-sample.json` and copy the changed files to the other repo |

A new level (beyond 6) also needs the frontend's drill-down and `DashboardLevel`. Deploy as in §10.

## 12. Troubleshooting

| Symptom | Where to look | Cause and fix |
| --- | --- | --- |
| PUT answers 400 | The message | It lists the problems found, with their paths (§7). Fix all of them and PUT again; the next PUT can show more if a wrong-type value or over 50 unknown properties hid them |
| 400 `this tenant's LGD hierarchy has no level 6` | | Expected: the tenant has no such level. Remove the entry. A level can be added to a hierarchy only before its location data is seeded |
| 400 `unknown widget type` for a widget the dashboard has | | tenant-service predates the frontend's catalogue. Deploy tenant-service (§10) |
| The layout is ignored; the level shows its built-in | Browser console warning; `.data.configs.DASHBOARD_LAYOUT` in the public config | The level isn't listed or says `useDefault`; nothing on it could be drawn (types the frontend doesn't know: deploy the frontend); or the stored value was written around the API (PUT it again) |
| A widget is missing | Browser console warning | Its type is unknown to this frontend (deploy order broken, §10), or it isn't in the layout |
| The map is missing but the Performance Summary shows | The level's map key | `DISPLAY_*MAP*_LEVEL_N` is off for that level (§4.3) |
| A change doesn't show | | An open dashboard keeps the config it read for up to 5 minutes. Reload |
| One widget shows an error card | Browser console | That widget failed to draw; the rest of the dashboard is unaffected. A frontend bug |
| National page shows (or lacks) the outage row | `config.js` | `SHOW_NATIONAL_SUPPLY_OUTAGE_CHARTS` (§9) |
