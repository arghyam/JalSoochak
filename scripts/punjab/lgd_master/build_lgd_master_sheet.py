"""Build the Punjab LGD master workbook from the state's GeoJSON layers.

Hierarchy (location_config_master_table, region_type 1):
    1 State → 2 District → 3 Block → 4 Panchayat → 5 Village

Scope: the state, every district, and the blocks, panchayats and villages of one district
(``--district-lgd-code``). Geometry is not read; the map data is loaded separately.

The workbook feeds both the tenant schema (``lgd_location_master_table``) and
``analytics_schema.dim_lgd_location_table``. Database ids exist only after the tenant insert, so
every row carries its full ancestry as LGD codes (``state_lgd_code`` … ``village_lgd_code``,
including its own); the loader resolves them to ids for ``level_N_lgd_id``.

Rows with a missing name or code, a duplicate code, or a missing or conflicting parent are kept
with ``ingest_status = ON_HOLD`` and listed on the ``Issues`` sheet; every row below a held row is
held too. Load only READY rows.

Decided corrections, applied before the checks and noted in each row's remarks:
- a panchayat with no name is titled ``Panchayat <LGD code>``;
- ``PANCHAYAT_BLOCK_OVERRIDES`` moves a panchayat, with all its villages, to another block.

Usage (needs openpyxl), from this directory:
    python build_lgd_master_sheet.py --data-dir ../data/lgd --district-lgd-code 36 \
        --out ../output/punjab_lgd_master_ludhiana.xlsx
"""

from __future__ import annotations

import argparse
import json
import math
import re
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Iterable, Optional

READY = "READY"
HOLD = "ON_HOLD"
ISSUES_SHEET = "Issues"

LEVEL_NAMES = {1: "State", 2: "District", 3: "Block", 4: "Panchayat", 5: "Village"}
ANCESTRY_COLUMNS = {1: "state_lgd_code", 2: "district_lgd_code", 3: "block_lgd_code",
                    4: "panchayat_lgd_code", 5: "village_lgd_code"}

DEFAULT_FILES = {
    "state": "Punjab_st_bnd.geojson",
    "districts": "JJM_Punjab_Districts.geojson",
    "blocks": "JJM_Punjab_Blocks_Updated.geojson",
    "panchayats": "Ludhiana_GP.geojson",
    "villages": "Ludhiana_villages.geojson",
}

# Panchayat LGD code → the block it, and every village under it, belongs to, overriding the source.
# 248338 Ludhiana (Municipal Corporation): the panchayat file puts it in Dehlon (292), but three of its
# four villages are in Ludhiana-2 (297); it and all four villages go to Ludhiana-2.
PANCHAYAT_BLOCK_OVERRIDES: dict[str, str] = {"248338": "297"}

# A float LGD code further than this from an integer is not a code at all.
_CODE_TOLERANCE = 1e-6
# Hadbast number in a Census village name: "(9)", "(108J)", "(80j)".
_HADBAST = re.compile(r"\(\s*\d+\s*[A-Za-z]?\s*\)")
# The same number with its opening bracket lost: "Pohir 338)".
_HADBAST_UNOPENED = re.compile(r"\s\d+[A-Za-z]?\s*\)\s*$")


# ── value parsing ───────────────────────────────────────────────────────────

@dataclass(frozen=True)
class ParsedCode:
    code: Optional[str]
    rounded: bool = False


def parse_lgd_code(raw: Any) -> ParsedCode:
    """Return the code as integer text. The GeoJSON stores some codes as floats with noise
    (``800193.9999999999``), so they are rounded, never truncated."""
    if raw is None or isinstance(raw, bool):
        return ParsedCode(None)
    if isinstance(raw, int):
        return ParsedCode(str(raw)) if raw > 0 else ParsedCode(None)
    if isinstance(raw, float):
        value = raw
    elif isinstance(raw, str):
        try:
            value = float(raw.strip())
        except ValueError:
            return ParsedCode(None)
    else:
        return ParsedCode(None)
    if not math.isfinite(value):
        return ParsedCode(None)
    nearest = round(value)
    if nearest <= 0 or abs(value - nearest) > _CODE_TOLERANCE:
        return ParsedCode(None)
    return ParsedCode(str(int(nearest)), rounded=value != nearest)


def _collapse(raw: Any) -> Optional[str]:
    if not isinstance(raw, str):
        return None
    text = " ".join(raw.split())
    return text or None


def usable_name(raw: Any) -> Optional[str]:
    """Whitespace-normalised name, or None when blank or only digits (a code in the name field)."""
    text = _collapse(raw)
    if text is None or text.replace(" ", "").isdigit():
        return None
    return text


def village_title(census_name: Any, soi_name: Any) -> tuple[Optional[str], Optional[str]]:
    """Village title: the Census 2011 name without its hadbast number (``(9)``, ``(108J)``); every
    other bracket (``(Becharag)``, ``(Ct)``, ``(M Cl)`` …) is kept. Falls back to the Survey of India
    name, title-cased, when the Census name is blank. Returns ``(title, note)``; the note records a
    repair or a fallback."""
    census = _collapse(census_name)
    if census:
        stripped = _HADBAST.sub(" ", census)
        note = None
        if stripped.count(")") > stripped.count("(") and _HADBAST_UNOPENED.search(stripped):
            stripped = _HADBAST_UNOPENED.sub(" ", stripped)
            note = f"Village name {census!r} has no opening bracket; used {usable_name(stripped)!r}"
        title = usable_name(stripped)
        if title:
            return title, note
    soi = usable_name(soi_name)
    if soi:
        return soi.title(), f"Census name blank for {soi!r}; used the Survey of India name"
    return None, None


def panchayat_title(name: Optional[str], code: Optional[str]) -> tuple[Optional[str], Optional[str]]:
    """Panchayat title: the source name, or ``Panchayat <LGD code>`` when the name is missing.
    Returns ``(title, remark)``; the remark records the fallback."""
    title = usable_name(name)
    if title or code is None:
        return title, None
    shown = f" (the name field holds {name!r})" if name else ""
    return f"Panchayat {code}", f"Name missing in the source{shown}; titled by its LGD code."


def overridden_block(panchayat_code: Optional[str], source_block: Optional[str]) -> tuple[Optional[str], Optional[str]]:
    """The block for a panchayat, or for a village through its panchayat's code, after
    ``PANCHAYAT_BLOCK_OVERRIDES``. Returns ``(block, remark)``; the remark records a change."""
    target = PANCHAYAT_BLOCK_OVERRIDES.get(panchayat_code or "")
    if target is None or target == source_block:
        return source_block, None
    return target, f"Block set to {target} by override; the source has {source_block or 'none'}."


# ── model ───────────────────────────────────────────────────────────────────

@dataclass(eq=False)
class Node:
    level: int
    code: Optional[str]
    title: Optional[str]
    parent_code: Optional[str]
    source_name: Optional[str]
    alternate_name: Optional[str] = None
    parent_title: Optional[str] = None
    ancestry: dict[int, str] = field(default_factory=dict)
    status: str = READY
    remarks: list[str] = field(default_factory=list)
    root_issue: Optional[str] = None

    def hold(self, reason: str, issue_id: str) -> None:
        self.status = HOLD
        self.root_issue = self.root_issue or issue_id
        if reason not in self.remarks:
            self.remarks.append(reason)

    def describe(self) -> str:
        return f"{LEVEL_NAMES[self.level]} {self.title or self.source_name or '(no name)'} ({self.code or 'no code'})"


@dataclass(eq=False)
class Issue:
    issue_id: str
    level: int
    lgd_code: Optional[str]
    name_in_source: Optional[str]
    parent: str
    issue: str
    question: str
    rows_on_hold: int = 0


@dataclass
class Result:
    nodes: dict[int, list[Node]]
    issues: list[Issue]
    notes: list[str]


# ── build ───────────────────────────────────────────────────────────────────

def build_hierarchy(state: list[dict], districts: list[dict], blocks: list[dict],
                    panchayats: list[dict], villages: list[dict], district_code: str) -> Result:
    notes: list[str] = []

    def code_of(props: dict, key: str, level: int) -> Optional[str]:
        parsed = parse_lgd_code(props.get(key))
        if parsed.rounded:
            notes.append(f"{LEVEL_NAMES[level]} code {props.get(key)!r} read as {parsed.code}")
        return parsed.code

    in_scope = lambda p: parse_lgd_code(p.get("dist_lgd")).code == district_code  # noqa: E731

    nodes: dict[int, list[Node]] = {level: [] for level in LEVEL_NAMES}
    for p in state:
        name = _collapse(p.get("stname"))
        nodes[1].append(Node(1, code_of(p, "state_lgd", 1), usable_name(name), None, name))
    for p in districts:
        name = _collapse(p.get("dtname"))
        nodes[2].append(Node(2, code_of(p, "dist_lgd", 2), usable_name(name),
                             code_of(p, "state_lgd", 1), name))
    for p in filter(in_scope, blocks):
        name = _collapse(p.get("block_name"))
        nodes[3].append(Node(3, code_of(p, "block_lgd", 3), usable_name(name),
                             code_of(p, "dist_lgd", 2), name))
    for p in filter(in_scope, panchayats):
        name = _collapse(p.get("gp_name"))
        code = code_of(p, "gp_code", 4)
        title, title_remark = panchayat_title(name, code)
        block, block_remark = overridden_block(code, code_of(p, "block_lgd", 3))
        node = Node(4, code, title, block, name)
        node.remarks.extend(r for r in (title_remark, block_remark) if r)
        nodes[4].append(node)
    village_blocks: dict[int, Optional[str]] = {}
    for p in filter(in_scope, villages):
        title, note = village_title(p.get("vilname11"), p.get("vilnam_soi"))
        if note:
            notes.append(note)
        node = Node(5, code_of(p, "vil_lgd", 5), title, code_of(p, "gp_code", 4),
                    _collapse(p.get("vilname11")), alternate_name=_collapse(p.get("vilnam_soi")))
        village_blocks[id(node)], block_remark = overridden_block(node.parent_code, code_of(p, "block_lgd", 3))
        if block_remark:
            node.remarks.append(block_remark)
        nodes[5].append(node)

    by_code = {level: _index(nodes[level]) for level in nodes}
    found: dict[int, list[tuple[str, str]]] = defaultdict(list)

    def raise_issue(node: Node, issue: str, question: str) -> None:
        found[id(node)].append((issue, question))

    for level, level_nodes in nodes.items():
        counts = Counter(n.code for n in level_nodes if n.code)
        for n in level_nodes:
            if n.code is None:
                raise_issue(n, "LGD code is missing.", "What is its LGD code?")
            elif counts[n.code] > 1:
                raise_issue(n, f"LGD code {n.code} appears {counts[n.code]} times at {LEVEL_NAMES[level]} level.",
                            "Which entry is correct, and what is the right code for the other?")
            if n.title is None:
                shown = f" (the name field holds {n.source_name!r})" if n.source_name else ""
                raise_issue(n, f"Name is missing{shown}.", f"What is the {LEVEL_NAMES[level].lower()}'s name?")
            if level > 1:
                parent_name = LEVEL_NAMES[level - 1].lower()
                if n.parent_code is None:
                    raise_issue(n, f"Parent {parent_name} code is missing.", f"Which {parent_name} does it belong to?")
                elif n.parent_code not in by_code[level - 1]:
                    raise_issue(n, f"Parent {parent_name} {n.parent_code} is not in the {parent_name} data.",
                                f"Which {parent_name} does it belong to?")

    _check_panchayat_blocks(nodes, by_code, village_blocks, raise_issue)

    issues = _make_issues(nodes, by_code, found)
    _propagate_holds(nodes, by_code)
    _fill_parents(nodes, by_code)
    for issue in issues:
        issue.rows_on_hold = sum(1 for level in nodes.values() for n in level if n.root_issue == issue.issue_id)
    return Result(nodes, issues, list(dict.fromkeys(notes)))


def _index(level_nodes: Iterable[Node]) -> dict[str, list[Node]]:
    index: dict[str, list[Node]] = defaultdict(list)
    for n in level_nodes:
        if n.code:
            index[n.code].append(n)
    return index


def _check_panchayat_blocks(nodes, by_code, village_blocks, raise_issue) -> None:
    """A panchayat whose villages sit in a block other than the one the panchayat file gives it."""
    villages_of: dict[str, list[Node]] = defaultdict(list)
    for v in nodes[5]:
        if v.parent_code:
            villages_of[v.parent_code].append(v)
    block_label = lambda code: next(  # noqa: E731
        (f"{b.title} ({code})" for b in by_code[3].get(code, [])), f"block {code}")
    for gp in nodes[4]:
        if not gp.code:
            continue
        elsewhere = [v for v in villages_of.get(gp.code, [])
                     if village_blocks.get(id(v)) not in (None, gp.parent_code)]
        if elsewhere:
            listed = "; ".join(f"{v.title} ({v.code}) in {block_label(village_blocks[id(v)])}" for v in elsewhere)
            raise_issue(gp, f"The panchayat file puts it in block {block_label(gp.parent_code)}, but its villages "
                            f"{listed}.", "Which block does this panchayat belong to?")


def _make_issues(nodes, by_code, found) -> list[Issue]:
    issues: list[Issue] = []
    for level in sorted(nodes):
        for n in sorted(nodes[level], key=lambda x: (x.parent_code or "", x.code or "")):
            entries = found.get(id(n))
            if not entries:
                continue
            issue_id = f"I-{len(issues) + 1:02d}"
            parent = "—"
            if level > 1:
                parent_nodes = by_code[level - 1].get(n.parent_code or "", [])
                parent = parent_nodes[0].describe() if parent_nodes else f"{LEVEL_NAMES[level - 1]} {n.parent_code}"
            issues.append(Issue(issue_id, level, n.code, n.source_name, parent,
                                " ".join(i for i, _ in entries), " ".join(dict.fromkeys(q for _, q in entries))))
            n.hold(f"See {issue_id} on the {ISSUES_SHEET} sheet.", issue_id)
    return issues


def _propagate_holds(nodes, by_code) -> None:
    for level in range(2, max(nodes) + 1):
        for n in nodes[level]:
            held = [p for p in by_code[level - 1].get(n.parent_code or "", []) if p.status == HOLD]
            if held:
                n.hold(f"Parent {held[0].describe()} is on hold ({held[0].root_issue}).", held[0].root_issue)


def _fill_parents(nodes, by_code) -> None:
    for level in sorted(nodes):
        for n in nodes[level]:
            parents = by_code[level - 1].get(n.parent_code or "", []) if level > 1 else []
            parent = parents[0] if len(parents) == 1 else None
            n.parent_title = parent.title if parent else None
            n.ancestry = dict(parent.ancestry) if parent else {}
            if n.code:
                n.ancestry[level] = n.code


# ── workbook ────────────────────────────────────────────────────────────────

LEVEL_COLUMNS = ["level", "level_name", "lgd_code", "title", "parent_lgd_code", "parent_title",
                 *ANCESTRY_COLUMNS.values(), "source_name", "alternate_name", "ingest_status", "remarks"]
ISSUE_COLUMNS = ["issue_id", "level", "lgd_code", "name_in_source", "parent", "issue", "question", "rows_on_hold"]


def _level_row(n: Node) -> list[Any]:
    return [n.level, LEVEL_NAMES[n.level], n.code, n.title, n.parent_code, n.parent_title,
            *(n.ancestry.get(level) for level in ANCESTRY_COLUMNS), n.source_name, n.alternate_name,
            n.status, " ".join(n.remarks) or None]


def _sort_key(n: Node) -> tuple:
    return (n.parent_title or "", n.title or "", n.code or "")


def write_workbook(result: Result, out: Path, scope_label: str) -> None:
    from openpyxl import Workbook
    from openpyxl.styles import Alignment, Font

    wb = Workbook()
    summary = wb.active
    summary.title = "Summary"
    summary.append(["Punjab LGD master data", scope_label])
    summary.append([])
    summary.append(["level", "level_name", "rows", READY, HOLD])
    for level, level_nodes in result.nodes.items():
        statuses = Counter(n.status for n in level_nodes)
        summary.append([level, LEVEL_NAMES[level], len(level_nodes), statuses[READY], statuses[HOLD]])
    summary.append([])
    for line in [
        f"Load only READY rows, top-down (State → Village). ON_HOLD rows wait until their {ISSUES_SHEET} entry is resolved.",
        "lgd_code is text. *_lgd_code columns give each row's ancestry, including itself, for analytics level_N_lgd_id.",
        "Village title: Census 2011 name without its hadbast number, e.g. (9) or (108J); other brackets kept. "
        "The Survey of India name is used when the Census name is blank.",
        "Other titles: source name with whitespace collapsed; brackets kept. "
        "A panchayat with no name is titled 'Panchayat <LGD code>'.",
        "Block overrides (panchayat → block, with all its villages): "
        + (", ".join(f"{gp} → {block}" for gp, block in PANCHAYAT_BLOCK_OVERRIDES.items()) or "none") + ".",
        "Not in the source: house_hold_count (DB default 0) and state_lgd_id (left NULL). Geometry is loaded later.",
        "State file: only state_lgd and stname are read; its other attributes belong to Amritsar district.",
    ]:
        summary.append([line])
    if result.notes:
        summary.append([])
        summary.append(["Notes (no action needed)"])
        for note in result.notes:
            summary.append([note])

    issues_ws = wb.create_sheet(ISSUES_SHEET)
    issues_ws.append(ISSUE_COLUMNS)
    for i in result.issues:
        issues_ws.append([i.issue_id, LEVEL_NAMES[i.level], i.lgd_code, i.name_in_source, i.parent, i.issue,
                          i.question, i.rows_on_hold])

    for level, level_nodes in result.nodes.items():
        ws = wb.create_sheet(f"{level}_{LEVEL_NAMES[level]}")
        ws.append(LEVEL_COLUMNS)
        for n in sorted(level_nodes, key=_sort_key):
            ws.append(_level_row(n))

    text_columns = {"lgd_code", "parent_lgd_code", *ANCESTRY_COLUMNS.values()}
    for ws in wb.worksheets:
        header = [c.value for c in ws[1]]
        if ws.title != "Summary":
            for cell in ws[1]:
                cell.font = Font(bold=True)
            ws.freeze_panes = "A2"
            ws.auto_filter.ref = ws.dimensions
        for idx, name in enumerate(header, start=1):
            if name in text_columns:
                for row in ws.iter_rows(min_row=2, min_col=idx, max_col=idx):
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


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--data-dir", type=Path, required=True)
    parser.add_argument("--district-lgd-code", required=True, help="district whose blocks, panchayats and villages to include")
    parser.add_argument("--out", type=Path, required=True)
    for key, default in DEFAULT_FILES.items():
        parser.add_argument(f"--{key}-file", default=default, help=f"default: {default}")
    args = parser.parse_args(argv)

    district_code = parse_lgd_code(args.district_lgd_code).code
    if district_code is None:
        parser.error("--district-lgd-code must be an integer LGD code")
    layers = {key: load_properties(args.data_dir / getattr(args, f"{key}_file")) for key in DEFAULT_FILES}
    result = build_hierarchy(district_code=district_code, **layers)

    district = next((n.title for n in result.nodes[2] if n.code == district_code), None)
    if district is None:
        parser.error(f"district {district_code} is not in {args.districts_file}")
    write_workbook(result, args.out, f"State, all districts; blocks, panchayats and villages of {district} ({district_code})")

    for level, level_nodes in result.nodes.items():
        held = sum(1 for n in level_nodes if n.status == HOLD)
        print(f"{LEVEL_NAMES[level]:<10} rows={len(level_nodes):4d}  ready={len(level_nodes) - held:4d}  on_hold={held:3d}")
    print(f"issues: {len(result.issues)}  ->  {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
