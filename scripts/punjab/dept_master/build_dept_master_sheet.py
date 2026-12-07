"""Build the Punjab department (PHED) master workbook from the state's GeoJSON layers and scheme register.

Hierarchy (location_config_master_table, region_type 2):
    1 State → 2 Zone → 3 Circle → 4 Division → 5 Sub Division

Scope: the state, every zone and circle, the divisions of one circle (``--division-circle``; the division layer
has no circle attribute), and their sub-divisions, which only the scheme register (``--register``) names.
Geometry is not read; the boundaries are loaded separately, and sub-divisions have none.

Department nodes have no codes, so a node is identified by its title path: the titles of the state, zone,
circle, division and sub-division above it, its own included, compared case-insensitively with whitespace
collapsed. Every row carries that path (``state_title`` … ``sub_division_title``); the loader resolves it to ids.

The register spells names its own way, so its zone, circle, division and sub-division names go through the
aliases file (``level,register_name,title``; names compared like titles). Every sub-division needs an entry
there. Its title is what scheme upload matches ``sub_division_name`` against, by title alone, so it must not
repeat any other node's title.

The mapping workbook is a second source: a circle whose zone differs from it, or a circle or division only one
source has, is an issue.

Rows with a missing name, a title repeated under the same parent, a missing or ambiguous parent, or a conflict
with the mapping workbook are kept with ``ingest_status = ON_HOLD`` and listed on the ``Issues`` sheet, as are
sub-divisions with no alias, a register circle or zone other than the division circle's, or another node's
title; every row below a held row is held too. Load only READY rows.

Usage (needs openpyxl), from this directory:
    python build_dept_master_sheet.py --data-dir ../data/dept --division-circle Ludhiana \
        --register "../data/Jal Soochak Sheet 25.11.2026-1.xlsx" --out ../output/punjab_dept_master_ludhiana.xlsx
"""

from __future__ import annotations

import argparse
import csv
import json
import math
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Optional

READY = "READY"
HOLD = "ON_HOLD"
ISSUES_SHEET = "Issues"

LEVEL_NAMES = {1: "State", 2: "Zone", 3: "Circle", 4: "Division", 5: "Sub Division"}
PATH_COLUMNS = {1: "state_title", 2: "zone_title", 3: "circle_title", 4: "division_title",
                5: "sub_division_title"}

DEFAULT_FILES = {
    "state": "Punjab_st_bnd.geojson",
    "zones": "Punjab_PHED_Zones.geojson",
    "circles": "Punjab_PHED_Circles.geojson",
    "divisions": "Ludhiana_PHED_Division.geojson",
    "mapping": "Punjab_PHED_Zone_Circle_District_Mapping.xlsx",
    "aliases": "Ludhiana_PHED_Register_Aliases.csv",
}
MAPPING_CIRCLES_SHEET = "punjab_phed_circles"
DEFAULT_MAPPING_DIVISIONS_SHEET = "LudhianaCircle_Divisions"

# Level → the scheme register column naming it; every sheet of the register must have them all.
REGISTER_COLUMNS = {2: "Zone Name", 3: "Circle Name", 4: "Division Name", 5: "Sub Division Name"}
ALIAS_COLUMNS = ("level", "register_name", "title")

# A float LGD code further than this from an integer is not a code at all.
_CODE_TOLERANCE = 1e-6


# ── value parsing ───────────────────────────────────────────────────────────

def collapse(raw: Any) -> Optional[str]:
    """Text with whitespace collapsed, or None when blank or not text."""
    if not isinstance(raw, str):
        return None
    return " ".join(raw.split()) or None


def usable_name(raw: Any) -> Optional[str]:
    """Collapsed name, or None when blank or only digits."""
    text = collapse(raw)
    return None if text is None or text.replace(" ", "").isdigit() else text


def title_key(title: Optional[str]) -> str:
    """How titles are compared: whitespace collapsed, case folded."""
    return (collapse(title) or "").casefold()


def lgd_code(raw: Any) -> Optional[str]:
    """An LGD code as integer text; floats with noise are rounded, never truncated."""
    if isinstance(raw, bool) or not isinstance(raw, (int, float, str)):
        return None
    try:
        value = float(raw.strip()) if isinstance(raw, str) else float(raw)
    except ValueError:
        return None
    nearest = round(value) if math.isfinite(value) else 0
    return str(int(nearest)) if nearest > 0 and abs(value - nearest) <= _CODE_TOLERANCE else None


# ── model ───────────────────────────────────────────────────────────────────

@dataclass(eq=False)
class Node:
    level: int
    title: Optional[str]
    parent_title: Optional[str]
    source_name: Any
    lgd_code: Optional[str] = None  # the state's only
    path: dict[int, str] = field(default_factory=dict)
    status: str = READY
    remarks: list[str] = field(default_factory=list)
    root_issue: Optional[str] = None

    def hold(self, reason: str, issue_id: str) -> None:
        self.status = HOLD
        self.root_issue = self.root_issue or issue_id
        if reason not in self.remarks:
            self.remarks.append(reason)

    def describe(self) -> str:
        return f"{LEVEL_NAMES[self.level]} {self.title or '(no name)'}"


@dataclass(eq=False)
class Issue:
    issue_id: str
    level: int
    title: Optional[str]
    parent: str
    issue: str
    question: str
    rows_on_hold: int = 0


@dataclass
class Result:
    nodes: dict[int, list[Node]]
    issues: list[Issue]


@dataclass
class Mapping:
    """The mapping workbook, keyed by ``title_key``: each circle's zones and title, and the division circle's
    division titles."""
    circle_zones: dict[str, set[str]]
    circle_titles: dict[str, str]
    divisions: dict[str, str]


@dataclass(eq=False)
class RegisterSubDivision:
    """A sub-division of the scheme register: one per division and title, or per register name when the aliases
    file has none (``title`` is then None). Zone, circle and division are aliased titles."""
    title: Optional[str]
    division: str
    source_names: set[str] = field(default_factory=set)
    zones: set[str] = field(default_factory=set)
    circles: set[str] = field(default_factory=set)


@dataclass
class Register:
    sub_divisions: list[RegisterSubDivision]
    unnamed_rows: Counter  # per sheet: rows with no sub-division or division name


# ── build ───────────────────────────────────────────────────────────────────

def build_hierarchy(state: list[dict], zones: list[dict], circles: list[dict], divisions: list[dict],
                    mapping: Mapping, division_circle: str, register: Register) -> Result:
    nodes: dict[int, list[Node]] = {level: [] for level in LEVEL_NAMES}
    for p in state:
        nodes[1].append(Node(1, usable_name(p.get("stname")), None, p.get("stname"), lgd_code(p.get("state_lgd"))))
    state_title = nodes[1][0].title if len(nodes[1]) == 1 else None
    for p in zones:
        nodes[2].append(Node(2, usable_name(p.get("PHED_Zone")), state_title, p.get("PHED_Zone")))
    for p in circles:
        nodes[3].append(Node(3, usable_name(p.get("Circle")), usable_name(p.get("Zone")), p.get("Circle")))
    for p in divisions:
        nodes[4].append(Node(4, usable_name(p.get("Division")), division_circle, p.get("Division")))
    sub_divisions = [(Node(5, s.title, s.division, "; ".join(sorted(s.source_names))), s)
                     for s in register.sub_divisions]
    nodes[5] = [n for n, _ in sub_divisions]

    by_title = {level: _index(nodes[level]) for level in nodes}
    found: dict[int, list[tuple[str, str]]] = defaultdict(list)
    orphans: list[Issue] = []

    def raise_issue(node: Node, issue: str, question: str) -> None:
        found[id(node)].append((issue, question))

    if len(nodes[1]) != 1:
        for n in nodes[1]:
            raise_issue(n, f"The state file has {len(nodes[1])} features.", "Which feature is the state?")
    if nodes[1] and nodes[1][0].lgd_code is None:
        raise_issue(nodes[1][0], "The state's LGD code (state_lgd) is missing.", "What is the state's LGD code?")

    for level, level_nodes in nodes.items():
        siblings = Counter((title_key(n.parent_title), title_key(n.title)) for n in level_nodes if n.title)
        for n in level_nodes:
            if n.title is None and level == 5:
                raise_issue(n, f"The aliases file has no title for register name {n.source_name!r}.",
                            "What should the sub division be called?")
            elif n.title is None:
                shown = f" (the name field holds {n.source_name!r})" if n.source_name is not None else ""
                raise_issue(n, f"Name is missing{shown}.", f"What is the {LEVEL_NAMES[level].lower()}'s name?")
            elif (count := siblings[(title_key(n.parent_title), title_key(n.title))]) > 1:
                raise_issue(n, f"{n.title!r} appears {count} times under {n.parent_title}.",
                            "Which entry is correct, and what is the other one called?")
            if level == 1:
                continue
            parent_name = LEVEL_NAMES[level - 1].lower()
            parents = by_title[level - 1].get(title_key(n.parent_title), [])
            if n.parent_title is None:
                raise_issue(n, f"Parent {parent_name} is missing.", f"Which {parent_name} does it belong to?")
            elif not parents:
                raise_issue(n, f"Parent {parent_name} {n.parent_title!r} is not in the {parent_name} data.",
                            f"Which {parent_name} does it belong to?")
            elif len(parents) > 1:
                raise_issue(n, f"{len(parents)} {parent_name}s are called {n.parent_title!r}.",
                            f"Which {parent_name} does it belong to?")

    for n in nodes[3]:
        sheet_zones = mapping.circle_zones.get(title_key(n.title))
        if n.title is None:
            continue
        if sheet_zones is None:
            raise_issue(n, "The circle is not in the mapping workbook.", "Is this circle correct?")
        elif {title_key(z) for z in sheet_zones} != {title_key(n.parent_title)}:
            raise_issue(n, f"The circle layer puts it in zone {n.parent_title!r}, the mapping workbook in "
                           f"{', '.join(sorted(sheet_zones))!r}.", "Which zone does this circle belong to?")
    for key in mapping.circle_titles.keys() - by_title[3].keys():
        orphans.append(Issue("", 3, mapping.circle_titles[key], "—", "In the mapping workbook but not in the "
                             "circle layer.", "Is the circle missing from the layer, or wrong in the workbook?"))
    for n in nodes[4]:
        if n.title is not None and title_key(n.title) not in mapping.divisions:
            raise_issue(n, f"The division is not in the mapping workbook's {division_circle} divisions.",
                        "Is this division correct?")
    for key in mapping.divisions.keys() - by_title[4].keys():
        orphans.append(Issue("", 4, mapping.divisions[key], f"Circle {division_circle}", "In the mapping workbook "
                             "but not in the division layer.", "Is the division missing from the layer?"))

    circle_zones = {title_key(c.parent_title): c.parent_title
                    for c in by_title[3].get(title_key(division_circle), []) if c.parent_title}
    by_any_title = _index([n for level_nodes in nodes.values() for n in level_nodes])
    for n, s in sub_divisions:
        if {title_key(c) for c in s.circles} != {title_key(division_circle)}:
            raise_issue(n, f"The register puts it in circle {', '.join(sorted(s.circles))!r}, not "
                           f"{division_circle!r}.", "Which circle does it belong to?")
        if circle_zones and {title_key(z) for z in s.zones} != circle_zones.keys():
            raise_issue(n, f"The register puts it in zone {', '.join(sorted(s.zones))!r}, but circle "
                           f"{division_circle} is in zone {', '.join(sorted(circle_zones.values()))!r}.",
                        "Which zone does it belong to?")
        others = [o for o in by_any_title.get(title_key(n.title), []) if o is not n]
        if others:
            raise_issue(n, "Its title is also used by " + ", ".join(
                f"{LEVEL_NAMES[o.level]} {o.title!r}" + (f" under {o.parent_title}" if o.parent_title else "")
                for o in others)
                + "; scheme upload matches sub-divisions by title alone.", "What should it be called instead?")
    for sheet, count in register.unnamed_rows.items():
        orphans.append(Issue("", 5, "(no name)", f"Register sheet {sheet!r}", f"{count} register rows have no "
                             "sub-division or division name.", "Which sub-division do they belong to?"))

    issues = _make_issues(nodes, found, orphans)
    _propagate_holds(nodes, by_title)
    _fill_paths(nodes, by_title)
    for issue in issues:
        issue.rows_on_hold = sum(1 for level in nodes.values() for n in level if n.root_issue == issue.issue_id)
    return Result(nodes, issues)


def _index(level_nodes: list[Node]) -> dict[str, list[Node]]:
    index: dict[str, list[Node]] = defaultdict(list)
    for n in level_nodes:
        if n.title:
            index[title_key(n.title)].append(n)
    return index


def _make_issues(nodes, found, orphans: list[Issue]) -> list[Issue]:
    issues: list[Issue] = []
    for level in sorted(nodes):
        for n in sorted(nodes[level], key=lambda x: (title_key(x.parent_title), title_key(x.title))):
            entries = found.get(id(n))
            if not entries:
                continue
            issue_id = f"I-{len(issues) + 1:02d}"
            parent = f"{LEVEL_NAMES[level - 1]} {n.parent_title}" if level > 1 else "—"
            issues.append(Issue(issue_id, level, n.title or "(no name)", parent, " ".join(i for i, _ in entries),
                                " ".join(dict.fromkeys(q for _, q in entries))))
            n.hold(f"See {issue_id} on the {ISSUES_SHEET} sheet.", issue_id)
    for orphan in sorted(orphans, key=lambda i: (i.level, title_key(i.title))):
        orphan.issue_id = f"I-{len(issues) + 1:02d}"
        issues.append(orphan)
    return issues


def _propagate_holds(nodes, by_title) -> None:
    for level in range(2, max(nodes) + 1):
        for n in nodes[level]:
            held = [p for p in by_title[level - 1].get(title_key(n.parent_title), []) if p.status == HOLD]
            if held:
                n.hold(f"Parent {held[0].describe()} is on hold ({held[0].root_issue}).", held[0].root_issue)


def _fill_paths(nodes, by_title) -> None:
    for level in sorted(nodes):
        for n in nodes[level]:
            parents = by_title[level - 1].get(title_key(n.parent_title), []) if level > 1 else []
            parent = parents[0] if len(parents) == 1 else None
            n.parent_title = parent.title if parent else n.parent_title
            n.path = dict(parent.path) if parent else {}
            if n.title:
                n.path[level] = n.title


# ── workbook ────────────────────────────────────────────────────────────────

LEVEL_COLUMNS = ["level", "level_name", "title", "parent_title", *PATH_COLUMNS.values(), "source_name",
                 "ingest_status", "remarks"]
STATE_COLUMNS = [*LEVEL_COLUMNS[:3], "state_lgd_code", *LEVEL_COLUMNS[3:]]
ISSUE_COLUMNS = ["issue_id", "level", "title", "parent", "issue", "question", "rows_on_hold"]


def _level_row(n: Node) -> list[Any]:
    row = [n.level, LEVEL_NAMES[n.level], n.title, n.parent_title, *(n.path.get(level) for level in PATH_COLUMNS),
           None if n.source_name is None else str(n.source_name), n.status, " ".join(n.remarks) or None]
    return [*row[:3], n.lgd_code, *row[3:]] if n.level == 1 else row


def write_workbook(result: Result, out: Path, scope_label: str) -> None:
    from openpyxl import Workbook
    from openpyxl.styles import Alignment, Font

    wb = Workbook()
    summary = wb.active
    summary.title = "Summary"
    summary.append(["Punjab department (PHED) master data", scope_label])
    summary.append([])
    summary.append(["level", "level_name", "rows", READY, HOLD])
    for level, level_nodes in result.nodes.items():
        statuses = Counter(n.status for n in level_nodes)
        summary.append([level, LEVEL_NAMES[level], len(level_nodes), statuses[READY], statuses[HOLD]])
    summary.append([])
    for line in [
        f"Load only READY rows, top-down (State → Sub Division). ON_HOLD rows wait until their {ISSUES_SHEET} entry "
        "is resolved.",
        "Department nodes have no codes: *_title columns give each row's title path, including itself, which is "
        "its identity and gives analytics level_N_dept_id.",
        "Titles: source name with whitespace collapsed. Sub Divisions come from the scheme register, titled by "
        "the aliases file (source_name is the register's spelling); scheme upload's sub_division_name must be "
        "the title. state_lgd_code (State sheet) finds the tenant.",
        "Not in the source: state_dept_id (left NULL). Geometry is loaded separately; Sub Divisions have none.",
    ]:
        summary.append([line])

    issues_ws = wb.create_sheet(ISSUES_SHEET)
    issues_ws.append(ISSUE_COLUMNS)
    for i in result.issues:
        issues_ws.append([i.issue_id, LEVEL_NAMES[i.level], i.title, i.parent, i.issue, i.question, i.rows_on_hold])

    for level, level_nodes in result.nodes.items():
        ws = wb.create_sheet(f"{level}_{LEVEL_NAMES[level]}")
        ws.append(STATE_COLUMNS if level == 1 else LEVEL_COLUMNS)
        for n in sorted(level_nodes, key=lambda x: (title_key(x.parent_title), title_key(x.title))):
            ws.append(_level_row(n))

    for ws in wb.worksheets:
        header = [c.value for c in ws[1]]
        if ws.title != "Summary":
            for cell in ws[1]:
                cell.font = Font(bold=True)
            ws.freeze_panes = "A2"
            ws.auto_filter.ref = ws.dimensions
        if "state_lgd_code" in header:
            for row in ws.iter_rows(min_row=2, min_col=header.index("state_lgd_code") + 1,
                                    max_col=header.index("state_lgd_code") + 1):
                row[0].number_format = "@"
        for column in ws.columns:
            width = max((len(str(c.value)) for c in column if c.value is not None), default=8)
            ws.column_dimensions[column[0].column_letter].width = min(max(width + 2, 10), 70)
        if ws.title == ISSUES_SHEET:
            for row in ws.iter_rows(min_row=2):
                for cell in row:
                    cell.alignment = Alignment(wrap_text=True, vertical="top")
    out.parent.mkdir(parents=True, exist_ok=True)
    wb.save(out)


# ── entry point ─────────────────────────────────────────────────────────────

def load_properties(path: Path) -> list[dict]:
    with path.open(encoding="utf-8") as fh:
        return [feature.get("properties") or {} for feature in json.load(fh)["features"]]


def _sheet_records(wb, sheet: str, required: list[str]) -> list[dict[str, Any]]:
    if sheet not in wb.sheetnames:
        raise ValueError(f"mapping workbook has no sheet {sheet!r} (has {wb.sheetnames})")
    rows = wb[sheet].iter_rows(values_only=True)
    header = [collapse(h) if isinstance(h, str) else h for h in next(rows)]
    missing = [c for c in required if c not in header]
    if missing:
        raise ValueError(f"sheet {sheet!r} has no column {missing}")
    return [dict(zip(header, r)) for r in rows if any(v is not None for v in r)]


def load_mapping(path: Path, divisions_sheet: str) -> Mapping:
    from openpyxl import load_workbook

    wb = load_workbook(path, read_only=True)
    try:
        circle_zones: dict[str, set[str]] = defaultdict(set)
        circle_titles: dict[str, str] = {}
        for r in _sheet_records(wb, MAPPING_CIRCLES_SHEET, ["Circle", "Zone"]):
            if usable_name(r["Circle"]):
                circle_zones[title_key(r["Circle"])].add(collapse(r["Zone"]) or "(none)")
                circle_titles.setdefault(title_key(r["Circle"]), usable_name(r["Circle"]))
        divisions = {title_key(r["Division"]): usable_name(r["Division"])
                     for r in _sheet_records(wb, divisions_sheet, ["Division"]) if usable_name(r["Division"])}
    finally:
        wb.close()
    return Mapping(dict(circle_zones), circle_titles, divisions)


def load_aliases(path: Path) -> dict[tuple[int, str], str]:
    """The register's names mapped to titles: (level, title_key of the register name) → title."""
    aliases: dict[tuple[int, str], str] = {}
    with path.open(encoding="utf-8-sig", newline="") as fh:
        reader = csv.DictReader(fh)
        missing = [c for c in ALIAS_COLUMNS if c not in (reader.fieldnames or [])]
        if missing:
            raise ValueError(f"{path.name} has no column {missing}")
        for line, r in enumerate(reader, start=2):
            level = r["level"].strip() if r["level"] else ""
            name, title = collapse(r["register_name"]), usable_name(r["title"])
            if not level.isdigit() or int(level) not in REGISTER_COLUMNS or name is None or title is None:
                raise ValueError(f"{path.name} line {line}: needs a level in {list(REGISTER_COLUMNS)}, "
                                 "a register_name and a title")
            key = (int(level), title_key(name))
            if aliases.setdefault(key, title) != title:
                raise ValueError(f"{path.name} line {line}: {name!r} already maps to {aliases[key]!r}")
    return aliases


def load_register(path: Path, aliases: dict[tuple[int, str], str]) -> Register:
    """The sub-divisions on every sheet of the scheme register, with the zones, circles and division the
    register gives them, all names mapped through the aliases."""
    from openpyxl import load_workbook

    def aliased(level: int, raw: Any) -> Optional[str]:
        name = usable_name(raw)
        return aliases.get((level, title_key(name)), name) if name else None

    wb = load_workbook(path, read_only=True, data_only=True)
    found: dict[tuple[str, str], RegisterSubDivision] = {}
    unnamed: Counter = Counter()
    try:
        for sheet in wb.sheetnames:
            for r in _sheet_records(wb, sheet, list(REGISTER_COLUMNS.values())):
                name, division = usable_name(r[REGISTER_COLUMNS[5]]), aliased(4, r[REGISTER_COLUMNS[4]])
                if name is None or division is None:
                    unnamed[sheet] += 1
                    continue
                title = aliases.get((5, title_key(name)))
                s = found.setdefault((title_key(division), title_key(title or name)),
                                     RegisterSubDivision(title, division))
                s.source_names.add(str(r[REGISTER_COLUMNS[5]]))
                s.zones.add(aliased(2, r[REGISTER_COLUMNS[2]]) or "(none)")
                s.circles.add(aliased(3, r[REGISTER_COLUMNS[3]]) or "(none)")
    finally:
        wb.close()
    return Register(list(found.values()), unnamed)


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--data-dir", type=Path, required=True)
    parser.add_argument("--division-circle", required=True, help="the circle the division layer belongs to")
    parser.add_argument("--register", type=Path, required=True, help="the scheme register (.xlsx) naming the "
                        "division circle's sub-divisions")
    parser.add_argument("--out", type=Path, required=True)
    for key, default in DEFAULT_FILES.items():
        parser.add_argument(f"--{key}-file", default=default, help=f"default: {default}")
    parser.add_argument("--mapping-divisions-sheet", default=DEFAULT_MAPPING_DIVISIONS_SHEET,
                        help=f"the division circle's sheet in the mapping workbook; default: {DEFAULT_MAPPING_DIVISIONS_SHEET}")
    args = parser.parse_args(argv)

    division_circle = usable_name(args.division_circle)
    if division_circle is None:
        parser.error("--division-circle must be a circle name")
    try:
        mapping = load_mapping(args.data_dir / args.mapping_file, args.mapping_divisions_sheet)
        register = load_register(args.register, load_aliases(args.data_dir / args.aliases_file))
    except ValueError as e:
        parser.error(str(e))
    layers = {key: load_properties(args.data_dir / getattr(args, f"{key}_file"))
              for key in ("state", "zones", "circles", "divisions")}
    result = build_hierarchy(mapping=mapping, division_circle=division_circle, register=register, **layers)

    write_workbook(result, args.out, f"State, all zones and circles; divisions and sub-divisions of "
                                     f"{division_circle} circle")
    for level, level_nodes in result.nodes.items():
        held = sum(1 for n in level_nodes if n.status == HOLD)
        print(f"{LEVEL_NAMES[level]:<12} rows={len(level_nodes):3d}  ready={len(level_nodes) - held:3d}  "
              f"on_hold={held:3d}")
    print(f"issues: {len(result.issues)}  ->  {args.out}")
    for issue in result.issues:
        print(f"  {issue.issue_id} {LEVEL_NAMES[issue.level]} {issue.title}: {issue.issue}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
