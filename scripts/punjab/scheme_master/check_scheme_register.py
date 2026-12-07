"""Check the Punjab scheme register against what scheme ingestion needs, and report which schemes qualify.

Reads every sheet of the register (or of the sheet ``combine_scheme_register.py`` builds from it, whose rows
are reported by their source tab and row) and writes a report workbook; nothing is loaded. What is already ingested
comes from the master workbooks the pilot was loaded from: READY villages, panchayats and blocks of the LGD
master (``--lgd-workbook``) and READY sub-divisions of the department master (``--dept-workbook``).

A scheme qualifies when it has, after trimming:
    state and centre scheme ids, scheme name;
    planned and achieved FHTC (whole numbers, 0 or more);
    work and operating status, mapped to the scheme-service vocabulary (``WORK_STATUS``, ``OPERATING_STATUS``);
    pump discharge (L/min) and power units consumed per hour (kWh): ELM formula F1's inputs, each above 0;
    a village LGD code or name that resolves (below);
    a sub-division whose register name the aliases file maps to an ingested sub-division title.
An exact repeat of a row is ignored. A state scheme id given to two different schemes is only a warning:
ingestion is by our own scripts, which load both, but the UI upload (upsert by state scheme id) and readings or
operator mappings sent by state scheme id reach only one.

A village cell may name several villages ("33571 & 33570", "Kheri & Jhameri"); the scheme serves each.
Each village is resolved on its own:
    a code that is an ingested village's code is that village; nothing else in the row's hierarchy is checked;
    with no code, a name that identifies exactly one ingested village (its title or Census name, compared
    without case, punctuation or hadbast numbers; the row's panchayat breaks a tie) is that village;
    a code that isn't ingested is a new village, and the report says whether it and its hierarchy can be
    added: a name, no clash with an ingested code, no ingested village of that title in the same block, and a
    parent panchayat that is ingested, or new with a name under an ingested block;
    anything else is unresolved.
A new village's place in the hierarchy comes from our data wherever the register's codes don't fit it:
    the block is the register's block code if it is an ingested block, else the ingested block of the
    register's block name (the register's 228/229 are no Ludhiana block);
    the panchayat is the register's panchayat code if it is an ingested panchayat, else the ingested panchayat
    of that block with the register's panchayat name (its code ignored, even when it is the village's code),
    else a new panchayat with the register's code and name.
The Survey of India names in the LGD master are only hints: 445 of the 907 differ from the title, and some
belong to another village.

Warnings never fail a scheme. Coordinates and the other pump ratings are reported, not required.

Usage (needs openpyxl), from this directory:
    python check_scheme_register.py --register ../output/punjab_scheme_register_combined_ludhiana.xlsx \
        --lgd-workbook ../output/punjab_lgd_master_ludhiana.xlsx \
        --dept-workbook ../output/punjab_dept_master_ludhiana.xlsx \
        --out ../output/punjab_scheme_register_check_ludhiana.xlsx
"""

from __future__ import annotations

import argparse
import difflib
import math
import re
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from datetime import date
from pathlib import Path
from typing import Any, Optional

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "dept_master"))
from build_dept_master_sheet import collapse, lgd_code, load_aliases, title_key, usable_name  # noqa: E402

READY = "READY"
SUB_DIVISION_LEVEL = 5
DEFAULT_ALIASES = Path(__file__).resolve().parent.parent / "data" / "dept" / "Ludhiana_PHED_Register_Aliases.csv"

# Register headers, compared without whitespace or case.
COLUMNS = {
    "centre_id": "Centre Scheme Id (aka IMIS Id)",
    "state_id": "Punjab State Scheme Id",
    "name": "Scheme Name",
    "work_status": "Work Status",
    "operating_status": "Operational Status",
    "planned_fhtc": "planned_ fhtc",
    "achieved_fhtc": "achieved_ fhtc",
    "bhp": "Pump BHP",
    "head": "Working Head (Static Water Level + Drawdown + FSL) (Metres)",
    "units": "Power Units Consumed per Hour (KWH)",
    "discharge": "Present Pump Discharge (LPM)",
    "lat": "Latitude",
    "lon": "Longitude",
    "bfm": "Bulk Flow Meter is Installed (Yes/No)",
    "village_code": "Village LGD Code",
    "village_name": "Village Name",
    "panchayat_code": "Panchayat LGD Code",
    "panchayat_name": "Panchayat Name",
    "block_code": "Block LGD Code",
    "block_name": "Block Name",
    "sub_division": "Sub Division Name",
    "division": "Division Name",
}
# Written by combine_scheme_register.py: a combined sheet's rows are reported by the tab and row they came from.
SOURCE = {"sourcesheet": "source_sheet", "sourcerow": "source_row"}

# Register spelling (casefolded, hyphens as spaces) → scheme-service label (SchemeWorkStatus, SchemeOperatingStatus).
WORK_STATUS = {"complete": "Completed", "completed": "Completed", "ongoing": "Ongoing",
               "not started": "Not Started", "handed over": "Handed Over"}
OPERATING_STATUS = {"operational": "Operative", "operative": "Operative",
                    "non operational": "Non-Operative", "non operative": "Non-Operative",
                    "partial operational": "Partially Operative", "partially operational": "Partially Operative",
                    "partially operative": "Partially Operative"}

STATE_ID = re.compile(r"[A-Za-z]{2,4}\d+")
CENTRE_ID = re.compile(r"\d+")
MULTI = re.compile(r"\s*(?:&|,|/|\n|\band\b)\s*", re.IGNORECASE)
BLANK_MARKS = {"", "-", "--", "na", "n/a", "nil"}

# Sanity bounds for warnings only.
NAME_SIMILARITY = 0.75           # register village name vs the title of the village its code matched
FUZZY_CUTOFF = 0.8               # name suggestions for villages that didn't resolve
EFFICIENCY_RANGE = (0.10, 1.00)  # implied wire-to-water efficiency: rho*g*Q*H / kWh-per-hour
UNITS_PER_BHP_KW = (0.5, 2.0)    # units/hour against the pump's BHP in kW
BHP_KW = 0.7457
PUNJAB_LAT, PUNJAB_LON = (29.5, 32.6), (73.8, 77.0)

# Overall statuses.
ELIGIBLE = "ELIGIBLE"
ELIGIBLE_PENDING_LGD = "ELIGIBLE_AFTER_LGD_ADDITION"
ELIGIBLE_PARTIAL = "ELIGIBLE_PARTIAL_VILLAGES"
NOT_ELIGIBLE = "NOT_ELIGIBLE"
DUPLICATE = "DUPLICATE_ROW"
STATUS_ORDER = [ELIGIBLE, ELIGIBLE_PENDING_LGD, ELIGIBLE_PARTIAL, NOT_ELIGIBLE, DUPLICATE]
STATUS_MEANING = {
    ELIGIBLE: "Every required field is valid and every village is an ingested one.",
    ELIGIBLE_PENDING_LGD: "As ELIGIBLE once its new village(s) are added to the LGD hierarchy (LGD_Additions, "
                          "all ADDABLE).",
    ELIGIBLE_PARTIAL: "Fields valid; some villages resolve (or are addable), others don't. Accepted: ingested "
                      "with the resolved ones only, the rest dropped.",
    NOT_ELIGIBLE: "A required field is missing or invalid, or no village resolves.",
    DUPLICATE: "Exact repeat of an earlier row (same ids, name, village, FHTC, pump and status); ignored.",
}

# Village resolutions.
BY_CODE = "MATCHED_BY_CODE"
BY_NAME = "MATCHED_BY_NAME"
ADDABLE = "NEW_VILLAGE_ADDABLE"
BLOCKED = "NEW_VILLAGE_NOT_ADDABLE"
UNRESOLVED = "UNRESOLVED"
RESOLUTION_ORDER = [BY_CODE, BY_NAME, ADDABLE, BLOCKED, UNRESOLVED]
RESOLUTION_MEANING = {
    BY_CODE: "The code is an ingested village's code. Hierarchy not checked.",
    BY_NAME: "No code; the name identifies exactly one ingested village.",
    ADDABLE: "Code not ingested; the village and any new panchayat can be added without conflicts, under the "
             "panchayat and block in LGD_Additions (no boundary).",
    BLOCKED: "Code not ingested, and adding it has a problem (see remarks).",
    UNRESOLVED: "No code, and the name matches no ingested village or several. Cannot be added without a code.",
}


# ── value parsing ───────────────────────────────────────────────────────────

def is_blank(raw: Any) -> bool:
    return raw is None or (isinstance(raw, str) and (collapse(raw) or "").casefold() in BLANK_MARKS)


def header_key(raw: Any) -> str:
    return re.sub(r"\s+", "", raw).casefold() if isinstance(raw, str) else ""


def text(raw: Any) -> Optional[str]:
    """A cell as trimmed text (numbers without a trailing .0), or None when blank."""
    if is_blank(raw):
        return None
    if isinstance(raw, float) and raw.is_integer():
        return str(int(raw))
    return collapse(str(raw))


def status_key(raw: Any) -> str:
    return " ".join((text(raw) or "").casefold().replace("-", " ").split())


def whole_number(raw: Any) -> tuple[Optional[int], Optional[str]]:
    if is_blank(raw):
        return None, "missing"
    try:
        value = float(str(raw).strip()) if isinstance(raw, str) else float(raw)
    except (TypeError, ValueError):
        return None, "not a number"
    if isinstance(raw, bool) or not math.isfinite(value) or not value.is_integer() or value < 0:
        return None, "not a whole number of 0 or more"
    return int(value), None


def pump_values(raw: Any) -> tuple[list[float], Optional[str]]:
    """A pump rating cell, one value per pump ("15 & 11" is two), and the reason it is unusable, if it is."""
    if is_blank(raw):
        return [], "missing"
    if isinstance(raw, bool):
        return [], "not a number"
    parts = [raw] if isinstance(raw, (int, float)) else [p for p in MULTI.split(str(raw).strip()) if p]
    values = []
    for part in parts:
        try:
            values.append(float(part))
        except ValueError:
            return [], "not a number"
    if any(not math.isfinite(v) or v <= 0 for v in values):
        return values, "not above 0"
    return values, None


def coordinate(raw: Any) -> tuple[Optional[float], Optional[str]]:
    """Decimal degrees from a number, a decimal string or D°M'S" text; the note says if it was converted."""
    if is_blank(raw):
        return None, None
    if isinstance(raw, (int, float)) and not isinstance(raw, bool):
        return float(raw), None
    s = str(raw).strip().strip("`'\",; ")
    try:
        return float(s), ("stray characters removed" if s != str(raw).strip() else None)
    except ValueError:
        pass
    m = re.fullmatch(r"(\d+(?:\.\d+)?)\s*°\s*(?:(\d+(?:\.\d+)?)\s*['′]\s*)?(?:(\d+(?:\.\d+)?)\s*(?:\"|″|'')?\s*)?([NSEW])?",
                     s, re.IGNORECASE)
    if not m:
        return None, "unreadable"
    deg, minutes, seconds, hemi = m.groups()
    value = float(deg) + float(minutes or 0) / 60 + float(seconds or 0) / 3600
    return (-value if hemi and hemi.upper() in "SW" else value), "converted from D°M'S\""


def split_codes(raw: Any) -> tuple[list[str], list[str]]:
    """LGD codes in a cell, and the parts that aren't codes."""
    if is_blank(raw):
        return [], []
    parts = [raw] if isinstance(raw, (int, float)) else [p for p in MULTI.split(str(raw).strip()) if p]
    codes, bad = [], []
    for part in parts:
        code = lgd_code(part)
        (codes if code else bad).append(code or str(part))
    return codes, bad


def split_names(raw: Any) -> list[str]:
    if is_blank(raw):
        return []
    return [n for n in (usable_name(p) for p in MULTI.split(str(raw))) if n and not is_blank(n)]


def name_key(raw: Optional[str], loose: bool = False) -> str:
    """How village names are compared: no case, punctuation or hadbast number; loose drops every bracket."""
    s = (raw or "").casefold()
    s = re.sub(r"\(\s*[^)]*\)" if loose else r"\(\s*\d+\s*[a-z]?\s*\)", " ", s)
    return " ".join(re.sub(r"[^0-9a-z]+", " ", s).split())


def similarity(a: str, b: str) -> float:
    return difflib.SequenceMatcher(None, a, b).ratio() if a and b else 0.0


def same_place(name: str, keys: set[str]) -> bool:
    """A name is consistent with a place when it is close to one of its keys, or one holds the other's words
    ('Malakpur' in 'Devi Nagar Urf Malakpur', 'Bajra Colony' around 'Bajra')."""
    key = name_key(name, loose=True)
    for k in keys:
        short, long_ = sorted((key, k), key=len)
        if similarity(key, k) >= NAME_SIMILARITY or (len(short) >= 4 and f" {short} " in f" {long_} "):
            return True
    return False


# ── ingested master data ────────────────────────────────────────────────────

@dataclass(frozen=True)
class Place:
    level: int
    code: str
    title: str
    parent_code: Optional[str]
    alternate: Optional[str] = None
    source_name: Optional[str] = None

    @property
    def title_keys(self) -> set[str]:
        """The Census name, as titled and as in the source (with its hadbast number)."""
        return {k for n in (self.title, self.source_name) if n for k in (name_key(n), name_key(n, loose=True)) if k}

    @property
    def alternate_keys(self) -> set[str]:
        """The Survey of India name, which is sometimes another place's."""
        return {k for k in (name_key(self.alternate), name_key(self.alternate, loose=True)) if k}

    @property
    def keys(self) -> set[str]:
        return self.title_keys | self.alternate_keys

    def label(self) -> str:
        return f"{self.code} '{self.title}'"


class Ingested:
    """The LGD places and sub-division titles the pilot holds."""

    LEVEL_NAMES = {1: "state", 2: "district", 3: "block", 4: "panchayat", 5: "village"}

    def __init__(self, places: list[Place], sub_division_titles: list[str]):
        self.by_level: dict[int, dict[str, Place]] = defaultdict(dict)
        self.by_code: dict[str, list[Place]] = defaultdict(list)
        for p in places:
            self.by_level[p.level][p.code] = p
            self.by_code[p.code].append(p)
        self.villages = self.by_level[5]
        self.panchayats = self.by_level[4]
        self.blocks = self.by_level[3]
        self.village_keys: dict[str, set[str]] = defaultdict(set)
        self.alternate_keys: dict[str, set[str]] = defaultdict(set)
        for v in self.villages.values():
            for k in v.title_keys:
                self.village_keys[k].add(v.code)
            for k in v.alternate_keys:
                self.alternate_keys[k].add(v.code)
        self.block_keys = {name_key(b.title, loose=True): b for b in self.blocks.values()}
        self.panchayat_keys: dict[tuple[Optional[str], str], set[str]] = defaultdict(set)  # (block, key) → codes
        for p in self.panchayats.values():
            for k in p.title_keys:
                self.panchayat_keys[(p.parent_code, k)].add(p.code)
        self.sub_divisions = {title_key(t): t for t in sub_division_titles}

    def other_levels(self, code: str, level: int) -> list[Place]:
        return [p for p in self.by_code.get(code, []) if p.level != level]

    def villages_named(self, name: str, alternate: bool = False) -> list[Place]:
        """Villages titled so (exactly, else ignoring brackets), or with that Survey of India name."""
        index = self.alternate_keys if alternate else self.village_keys
        codes = index.get(name_key(name), set()) or index.get(name_key(name, True), set())
        return sorted((self.villages[c] for c in codes), key=lambda v: v.code)

    def describe(self, villages: list[Place]) -> str:
        return ", ".join(f"{v.label()} ({self.village_path(v)})" for v in villages)

    def block_named(self, name: Any) -> Optional[Place]:
        key = name_key(text(name), loose=True)
        key = re.sub(r"\b(ii|i)$", lambda m: str(len(m.group(1))), key)
        return self.block_keys.get(key)

    def block_for(self, raw_code: Any, raw_name: Any) -> tuple[Optional[Place], Optional[str]]:
        """The ingested block a register row names: by code, else by name; and a note when the name decided."""
        code = lgd_code(raw_code)
        if code in self.blocks:
            return self.blocks[code], None
        block = self.block_named(raw_name)
        if block is None:
            return None, None
        return block, f"register block code {text(raw_code)!r} is no Ludhiana block; its name " \
                      f"{text(raw_name)!r} is {block.label()}"

    def block_of(self, place: Place) -> Optional[str]:
        """The block code of an ingested panchayat or village."""
        if place.level == 5:
            place = self.panchayats.get(place.parent_code or "")
        return place.parent_code if place else None

    def panchayats_named(self, name: str, block_code: str) -> list[Place]:
        """Ingested panchayats of a block titled so (exactly, else ignoring brackets)."""
        codes = (self.panchayat_keys.get((block_code, name_key(name)), set())
                 or self.panchayat_keys.get((block_code, name_key(name, True)), set()))
        return sorted((self.panchayats[c] for c in codes), key=lambda p: p.code)

    def villages_like(self, name: str, near_panchayat: Optional[str]) -> list[Place]:
        """Up to three villages with a similar name, those in the given panchayat first."""
        key = name_key(name, loose=True)
        scored = {}
        for k, codes in self.village_keys.items():
            score = similarity(key, k)
            if score >= FUZZY_CUTOFF:
                for c in codes:
                    scored[c] = max(scored.get(c, 0), score)
        ranked = sorted(scored, key=lambda c: (self.villages[c].parent_code != near_panchayat, -scored[c], c))
        return [self.villages[c] for c in ranked[:3]]

    def village_path(self, v: Place) -> str:
        p = self.panchayats.get(v.parent_code or "")
        b = self.blocks.get(p.parent_code or "") if p else None
        return " / ".join(x.label() for x in (b, p) if x)


def load_lgd_workbook(path: Path) -> list[Place]:
    from openpyxl import load_workbook

    wb = load_workbook(path, read_only=True, data_only=True)
    places = []
    try:
        for sheet in wb.sheetnames:
            if not re.fullmatch(r"[1-5]_\w+", sheet):
                continue
            rows = wb[sheet].iter_rows(values_only=True)
            header = list(next(rows))
            col = {h: i for i, h in enumerate(header)}
            for r in rows:
                if r[col["ingest_status"]] != READY:
                    continue
                places.append(Place(int(r[col["level"]]), str(r[col["lgd_code"]]), r[col["title"]],
                                    text(r[col["parent_lgd_code"]]), text(r[col["alternate_name"]]),
                                    text(r[col["source_name"]])))
    finally:
        wb.close()
    if not any(p.level == 5 for p in places):
        raise ValueError(f"{path.name} has no READY village")
    return places


def load_sub_division_titles(path: Path) -> list[str]:
    from openpyxl import load_workbook

    wb = load_workbook(path, read_only=True, data_only=True)
    try:
        sheet = next((s for s in wb.sheetnames if s.startswith(f"{SUB_DIVISION_LEVEL}_")), None)
        if sheet is None:
            raise ValueError(f"{path.name} has no level {SUB_DIVISION_LEVEL} sheet")
        rows = wb[sheet].iter_rows(values_only=True)
        header = list(next(rows))
        t, s = header.index("title"), header.index("ingest_status")
        return [r[t] for r in rows if r[s] == READY]
    finally:
        wb.close()


# ── register ────────────────────────────────────────────────────────────────

@dataclass
class VillagePart:
    index: int
    code: Optional[str]
    name: Optional[str]
    panchayat_code: Optional[str]                 # as in the register
    resolution: str = UNRESOLVED
    village: Optional[Place] = None
    parent_code: Optional[str] = None             # a new village's panchayat: ingested, or new (new_panchayat)
    parent_title: Optional[str] = None
    block: Optional[Place] = None                 # the ingested block that panchayat is, or goes, under
    new_panchayat: bool = False
    name_points_elsewhere: bool = False
    problems: list[str] = field(default_factory=list)  # why a new village can't be added
    remarks: list[str] = field(default_factory=list)


@dataclass
class Scheme:
    sheet: str
    row: int
    raw: dict[str, Any]
    state_id: Optional[str] = None
    centre_id: Optional[str] = None
    name: Optional[str] = None
    planned: Optional[int] = None
    achieved: Optional[int] = None
    work_status: Optional[str] = None
    operating_status: Optional[str] = None
    discharge: list[float] = field(default_factory=list)
    units: list[float] = field(default_factory=list)
    bhp: list[float] = field(default_factory=list)
    head: list[float] = field(default_factory=list)
    lat: Optional[float] = None
    lon: Optional[float] = None
    coordinate_notes: list[str] = field(default_factory=list)  # categories, for the summary
    coordinate_note: Optional[str] = None
    sub_division_title: Optional[str] = None
    villages: list[VillagePart] = field(default_factory=list)
    failures: list[tuple[str, str]] = field(default_factory=list)  # (reason, detail)
    warnings: list[tuple[str, str]] = field(default_factory=list)  # (kind, detail)
    status: str = NOT_ELIGIBLE
    duplicate_of: Optional[str] = None

    def fail(self, reason: str, detail: Optional[str] = None) -> None:
        self.failures.append((reason, f"{reason} ({detail})" if detail else reason))

    def warn(self, kind: str, detail: str) -> None:
        self.warnings.append((kind, detail))

    @property
    def ref(self) -> str:
        return f"{self.sheet} r{self.row}"

    @property
    def pump_count(self) -> int:
        return max(len(self.discharge), len(self.units), len(self.bhp), len(self.head), 1)

    def identity(self) -> tuple:
        """Everything but coordinates, which the register rounds differently on repeated rows."""
        return (self.state_id, self.centre_id, name_key(self.name), text(self.raw["village_code"]),
                name_key(text(self.raw["village_name"])), self.planned, self.achieved, tuple(self.discharge),
                tuple(self.units), tuple(self.bhp), tuple(self.head), self.sub_division_title, self.work_status,
                self.operating_status)


def read_register(path: Path) -> list[Scheme]:
    from openpyxl import load_workbook

    wanted = {header_key(h): k for k, h in COLUMNS.items()}
    wb = load_workbook(path, read_only=True, data_only=True)
    schemes = []
    try:
        for ws in wb.worksheets:
            rows = ws.iter_rows(values_only=True)
            header = [wanted.get(header_key(h), SOURCE.get(header_key(h))) for h in next(rows, [])]
            missing = sorted(set(COLUMNS) - set(header))
            if missing:
                raise ValueError(f"sheet {ws.title!r} has no column {[COLUMNS[m] for m in missing]}")
            for n, r in enumerate(rows, start=2):
                if all(is_blank(v) for v in r):
                    continue
                raw = {k: v for k, v in zip(header, r) if k}
                sheet, row = raw.pop("source_sheet", None), raw.pop("source_row", None)
                schemes.append(Scheme(sheet or ws.title, row or n, raw))
    finally:
        wb.close()
    return schemes


# ── checks ──────────────────────────────────────────────────────────────────

def check_fields(s: Scheme, aliases: dict[tuple[int, str], str], ingested: Ingested) -> None:
    raw = s.raw

    s.state_id = text(raw["state_id"])
    if s.state_id is None:
        s.fail("state_scheme_id: missing")
    elif not STATE_ID.fullmatch(s.state_id):
        s.fail("state_scheme_id: not a scheme id", repr(s.state_id))

    s.centre_id = text(raw["centre_id"])
    if s.centre_id is None:
        s.fail("centre_scheme_id: missing")
    elif not CENTRE_ID.fullmatch(s.centre_id):
        s.fail("centre_scheme_id: not a number", repr(s.centre_id))

    s.name = usable_name(text(raw["name"]))
    if s.name is None:
        s.fail("scheme_name: missing")

    for attr, column in (("planned", "planned_fhtc"), ("achieved", "achieved_fhtc")):
        value, problem = whole_number(raw[column])
        setattr(s, attr, value)
        if problem:
            s.fail(f"{column}: {problem}", None if problem == "missing" else repr(raw[column]))

    for attr, column, vocabulary in (("work_status", "work_status", WORK_STATUS),
                                     ("operating_status", "operating_status", OPERATING_STATUS)):
        key = status_key(raw[column])
        setattr(s, attr, vocabulary.get(key))
        if not key:
            s.fail(f"{column}: missing")
        elif key not in vocabulary:
            s.fail(f"{column}: unknown value", repr(text(raw[column])))

    for attr, column, label in (("discharge", "discharge", "pump_discharge_lpm"),
                                ("units", "units", "units_consumed_per_hour")):
        values, problem = pump_values(raw[column])
        setattr(s, attr, values)
        if problem:
            s.fail(f"{label}: {problem}", None if problem == "missing" else repr(raw[column]))
    s.bhp, _ = pump_values(raw["bhp"])
    s.head, _ = pump_values(raw["head"])

    name = usable_name(text(raw["sub_division"]))
    if name is None:
        s.fail("sub_division: missing")
    else:
        title = aliases.get((SUB_DIVISION_LEVEL, title_key(name)))
        if title is None:
            s.fail("sub_division: no alias", repr(name))
        elif title_key(title) not in ingested.sub_divisions:
            s.fail("sub_division: not ingested", repr(title))
        else:
            s.sub_division_title = ingested.sub_divisions[title_key(title)]

    if not split_codes(raw["village_code"])[0] and not split_names(raw["village_name"]):
        s.fail("village: neither an LGD code nor a name")


def add_warnings(s: Scheme) -> None:
    if s.planned is not None and s.achieved is not None and s.achieved > s.planned:
        s.warn("achieved_fhtc > planned_fhtc", f"achieved_fhtc {s.achieved} > planned_fhtc {s.planned}")
    if s.work_status == "Not Started":
        s.warn("work status Not Started", "work status Not Started")

    counts = {"discharge": len(s.discharge), "units": len(s.units), "BHP": len(s.bhp), "head": len(s.head)}
    if s.pump_count > 1:
        single = [k for k, n in counts.items() if n == 1]
        s.warn("several pumps ('&' values)", f"{s.pump_count} pumps" + (
            f"; {', '.join(single)} given once (total or per pump?)" if single else ""))
    if len(s.discharge) == len(s.units) == len(s.head) >= 1:
        for q, u, h in zip(s.discharge, s.units, s.head):
            efficiency = 9.81 * (q / 60000) * h / u
            if not EFFICIENCY_RANGE[0] <= efficiency <= EFFICIENCY_RANGE[1]:
                s.warn("implied pump efficiency outside 10–100%: discharge or units likely wrong, so F1 volumes "
                       "would be too", f"implied pump efficiency {efficiency:.0%} ({q:g} L/min at {h:g} m on "
                       f"{u:g} kWh/h): discharge or units likely wrong")
    if len(s.units) == len(s.bhp) >= 1:
        for u, b in zip(s.units, s.bhp):
            ratio = u / (b * BHP_KW)
            if not UNITS_PER_BHP_KW[0] <= ratio <= UNITS_PER_BHP_KW[1]:
                s.warn("units/hour outside 0.5–2x the BHP rating",
                       f"units/hour {u:g} is {ratio:.1f}x the {b:g} BHP rating in kW")

    lat, lat_note = coordinate(s.raw["lat"])
    lon, lon_note = coordinate(s.raw["lon"])
    notes = sorted({n for n in (lat_note, lon_note) if n})
    shown = [f"{n} ({', '.join(repr(text(s.raw[c])) for c, cn in (('lat', lat_note), ('lon', lon_note)) if cn == n)})"
             if n == "unreadable" else n for n in notes]
    if lat is not None and lon is not None and not (-90 <= lat <= 90 and -180 <= lon <= 180):
        notes.append("not a latitude/longitude")
        shown.append(f"{notes[-1]} ({lat:g}, {lon:g})")
        lat = lon = None
    if lat is None or lon is None:
        notes.append("no usable coordinates")
        shown.append(notes[-1])
        lat = lon = None
    elif not (PUNJAB_LAT[0] <= lat <= PUNJAB_LAT[1]) and PUNJAB_LAT[0] <= lon <= PUNJAB_LAT[1]:
        lat, lon = lon, lat
        notes.append("latitude and longitude swapped")
        shown.append(notes[-1])
    if lat is not None and not (PUNJAB_LAT[0] <= lat <= PUNJAB_LAT[1] and PUNJAB_LON[0] <= lon <= PUNJAB_LON[1]):
        notes.append("outside Punjab")
        shown.append(notes[-1])
    s.lat, s.lon, s.coordinate_notes, s.coordinate_note = lat, lon, notes, "; ".join(shown) or None


def mark_duplicates(schemes: list[Scheme]) -> None:
    by_state: dict[str, list[Scheme]] = defaultdict(list)
    for s in schemes:
        if s.state_id:
            by_state[s.state_id.casefold()].append(s)
    for group in by_state.values():
        distinct: list[Scheme] = []
        for s in group:
            first = next((d for d in distinct if d.identity() == s.identity()), None)
            if first:
                s.duplicate_of = first.ref
            else:
                distinct.append(s)
        if len(distinct) > 1:
            for s in distinct:
                others = [o for o in distinct if o is not s]
                same_pump = all(o.centre_id == s.centre_id and o.discharge == s.discharge and o.units == s.units
                                and text(o.raw["village_code"]) == text(s.raw["village_code"]) for o in others)
                s.warn("state_scheme_id shared with another scheme: both loaded, but the UI upload and readings "
                       "or operator mappings by state id reach one",
                       f"state_scheme_id {s.state_id} also on " + ", ".join(f"{o.ref} '{o.name}'" for o in others)
                       + (": same centre id, pump and village, so likely one scheme entered twice" if same_pump
                          else ""))

    by_centre: dict[str, set[str]] = defaultdict(set)
    for s in schemes:
        if s.centre_id and s.state_id and not s.duplicate_of:
            by_centre[s.centre_id].add(s.state_id)
    for s in schemes:
        others = sorted(by_centre.get(s.centre_id or "", set()) - {s.state_id})
        if others and not s.duplicate_of:
            s.warn("centre_scheme_id shared with another state scheme id",
                   f"centre_scheme_id {s.centre_id} also on {', '.join(others)}: a reading sent with only the "
                   "centre id reaches one of them")


def pair_villages(s: Scheme, ingested: Ingested) -> list[VillagePart]:
    codes, bad_codes = split_codes(s.raw["village_code"])
    names = split_names(s.raw["village_name"])
    panchayats, _ = split_codes(s.raw["panchayat_code"])
    parts: list[tuple[Optional[str], Optional[str], int]] = []  # (code, name, position in the cells)
    if len(codes) == 1 and len(names) > 1:
        matched = ingested.villages.get(codes[0])
        best = max(range(len(names)), key=lambda j: max(
            (similarity(name_key(names[j], True), k) for k in matched.keys), default=0)) if matched else 0
        parts = [(codes[0], names[best], best)] + [(None, n, j) for j, n in enumerate(names) if j != best]
    else:
        for i in range(max(len(codes), len(names))):
            parts.append((codes[i] if i < len(codes) else None, names[i] if i < len(names) else None, i))
    result = []
    for i, (code, name, position) in enumerate(parts, start=1):
        if len(panchayats) == len(parts):
            panchayat = panchayats[position]
        else:
            panchayat = panchayats[0] if len(panchayats) == 1 else None
        part = VillagePart(i, code, name, panchayat)
        if bad_codes and i == 1:
            part.remarks.append(f"unreadable village code part(s) {bad_codes}")
        if codes and names and len(codes) != len(names) and not (len(codes) == 1 and len(names) > 1):
            part.remarks.append(f"{len(codes)} codes but {len(names)} names; paired in order")
        result.append(part)
    return result


def resolve_village(part: VillagePart, s: Scheme, ingested: Ingested) -> None:
    if part.code and part.code in ingested.villages:
        v = ingested.villages[part.code]
        part.resolution, part.village = BY_CODE, v
        panchayat = ingested.panchayats.get(v.parent_code or "")
        if part.name and not same_place(part.name, v.keys | (panchayat.title_keys if panchayat else set())):
            others = [o for o in ingested.villages_named(part.name) if o.code != v.code]
            if others:
                part.name_points_elsewhere = True
                part.remarks.append(f"code is {v.label()} ({ingested.village_path(v)}), but the name {part.name!r} "
                                    "is the title of " + ", ".join(f"{o.label()} ({ingested.village_path(o)})"
                                                                   for o in others))
            else:
                part.remarks.append(f"register name {part.name!r} differs from {v.label()}")
        return

    if part.code is None:
        resolve_by_name(part, s, ingested)
        return
    check_new_village(part, s, ingested)


def resolve_by_name(part: VillagePart, s: Scheme, ingested: Ingested) -> None:
    if part.name is None:
        part.remarks.append("no code and no name")
        return
    found = ingested.villages_named(part.name)
    if len(found) > 1 and part.panchayat_code:
        in_panchayat = [v for v in found if v.parent_code == part.panchayat_code]
        if len(in_panchayat) == 1:
            part.remarks.append(f"name shared by {len(found)} villages; the row's panchayat picks one")
            found = in_panchayat
    if len(found) == 1:
        part.resolution, part.village = BY_NAME, found[0]
        return
    if found:
        part.remarks.append("name matches several ingested villages: " + ", ".join(v.label() for v in found))
    else:
        soi = ingested.villages_named(part.name, alternate=True)
        similar = [v for v in ingested.villages_like(part.name, part.panchayat_code) if v not in soi]
        part.remarks.append("no ingested village has this title"
                            + (f"; it is the Survey of India name of {', '.join(v.label() for v in soi)}"
                               if soi else "")
                            + (f"; similar titles: {', '.join(v.label() for v in similar)}" if similar else ""))
    panchayat = ingested.panchayats.get(part.panchayat_code or "")
    if panchayat:
        children = sorted((v for v in ingested.villages.values() if v.parent_code == panchayat.code),
                          key=lambda v: v.code)
        part.remarks.append(f"the row's panchayat {panchayat.label()} is ingested; its villages: "
                            + ", ".join(v.label() for v in children))


def place_parent(part: VillagePart, s: Scheme, ingested: Ingested) -> None:
    """Where a new village goes: the panchayat and block, from the register's codes where they fit our data,
    else from its names (module docstring)."""
    block, block_note = ingested.block_for(s.raw["block_code"], s.raw["block_name"])
    pc = part.panchayat_code
    if pc in ingested.panchayats:
        p = ingested.panchayats[pc]
        part.parent_code, part.parent_title, part.block = p.code, p.title, ingested.blocks.get(p.parent_code or "")
        where = part.block.label() if part.block else "?"
        part.remarks.append(f"add under ingested panchayat {p.label()} (block {where})")
        if block and part.block and block.code != part.block.code:
            part.remarks.append(f"the register's block {text(s.raw['block_name'])!r} is {block.label()}, not the "
                                "panchayat's")
        return

    names = split_names(s.raw["panchayat_name"])
    pname = names[0] if len(names) == 1 else None
    if block_note:
        part.remarks.append(block_note)
    named = ingested.panchayats_named(pname, block.code) if block and pname else []
    if len(named) == 1:
        p = named[0]
        part.parent_code, part.parent_title, part.block = p.code, p.title, block
        part.remarks.append(f"add under ingested panchayat {p.label()} (block {block.label()}), the block's "
                            f"panchayat of that name; register panchayat code {pc or 'blank'} ignored")
        return
    if named:
        part.remarks.append(f"panchayat name {pname!r} is several panchayats of block {block.label()}: "
                            + ", ".join(p.label() for p in named))

    clash = ingested.by_code.get(pc or "")
    if pc is None:
        part.problems.append("no panchayat code, and no ingested panchayat of the block has the register's "
                             f"panchayat name {text(s.raw['panchayat_name'])!r}")
    elif clash:
        part.problems.append("panchayat code is the ingested " + ", ".join(
            f"{Ingested.LEVEL_NAMES[p.level]} {p.label()}" for p in clash))
    else:
        part.parent_code, part.parent_title, part.block, part.new_panchayat = pc, pname, block, True
        if pname is None:
            part.problems.append(f"new panchayat {pc} needs a single name (register: "
                                 f"{text(s.raw['panchayat_name'])!r})")
        if block is None:
            part.problems.append(f"new panchayat {pc} needs a block, and neither block code "
                                 f"{text(s.raw['block_code'])!r} nor name {text(s.raw['block_name'])!r} is an "
                                 "ingested Ludhiana block")
        else:
            part.remarks.append(f"add new panchayat {pc} {pname!r} under block {block.label()}")


def check_new_village(part: VillagePart, s: Scheme, ingested: Ingested) -> None:
    clash = ingested.other_levels(part.code, 5)
    if clash:
        part.problems.append("code is the ingested " + ", ".join(f"{Ingested.LEVEL_NAMES[p.level]} {p.label()}"
                                                                 for p in clash))
    place_parent(part, s, ingested)
    if part.name is None:
        part.problems.append("no village name")
    else:
        # A namesake in the same block is likely this village under a wrong code; elsewhere it is another
        # village (Punjab repeats names: three ingested villages are titled Akalgarh).
        namesakes = ingested.villages_named(part.name)
        near = [v for v in namesakes if part.block and ingested.block_of(v) == part.block.code]
        if near:
            part.problems.append(f"name is the title of {ingested.describe(near)}, in the same block: wrong code?")
        elif namesakes:
            part.remarks.append(f"name is also the title of {ingested.describe(namesakes)}, in another block")
        else:
            soi = ingested.villages_named(part.name, alternate=True)
            if soi:
                part.remarks.append(f"name is the Survey of India name of {ingested.describe(soi)} (those names "
                                    "are unreliable)")
    part.resolution = BLOCKED if part.problems else ADDABLE


def check_additions(schemes: list[Scheme]) -> dict[str, list[tuple[Scheme, VillagePart]]]:
    """New villages by code; a code given different names or panchayats across rows, or a new panchayat given
    different names or blocks, is blocked everywhere."""
    by_code: dict[str, list[tuple[Scheme, VillagePart]]] = defaultdict(list)
    by_new_panchayat: dict[str, list[VillagePart]] = defaultdict(list)
    for s in schemes:
        if s.duplicate_of:
            continue
        for p in s.villages:
            if p.resolution in (ADDABLE, BLOCKED):
                by_code[p.code].append((s, p))
                if p.new_panchayat:
                    by_new_panchayat[p.parent_code].append(p)

    def mark_blocked(parts: list[VillagePart], problems: list[str]) -> None:
        for p in parts:
            if problems:
                p.resolution = BLOCKED
                p.problems += [r for r in problems if r not in p.problems]

    for code, uses in by_code.items():
        names = {name_key(p.name) for _, p in uses}
        panchayats = {p.parent_code for _, p in uses}
        problems = []
        if len(names) > 1:
            problems.append("rows name this code differently (choose its title): "
                            + ", ".join(sorted({p.name or '' for _, p in uses})))
        if len(panchayats) > 1:
            problems.append(f"rows give this code different panchayats: {sorted(panchayats, key=str)}")
        mark_blocked([p for _, p in uses], problems)
    for code, parts in by_new_panchayat.items():
        problems = []
        if len({name_key(p.parent_title) for p in parts}) > 1:
            problems.append(f"rows name new panchayat {code} differently: "
                            + ", ".join(sorted({p.parent_title or '' for p in parts})))
        if len({p.block.code if p.block else None for p in parts}) > 1:
            problems.append(f"rows put new panchayat {code} under different blocks")
        mark_blocked(parts, problems)
    return by_code


def decide(s: Scheme) -> None:
    if s.duplicate_of:
        s.status = DUPLICATE
        return
    resolved = [p for p in s.villages if p.resolution in (BY_CODE, BY_NAME, ADDABLE)]
    if s.villages and not resolved:
        s.fail("village: none resolves")
    if s.failures:
        s.status = NOT_ELIGIBLE
    elif len(resolved) < len(s.villages):
        s.status = ELIGIBLE_PARTIAL
    elif any(p.resolution == ADDABLE for p in s.villages):
        s.status = ELIGIBLE_PENDING_LGD
    else:
        s.status = ELIGIBLE
    for p in s.villages:
        if p.resolution != BY_CODE:
            continue
        for remark in p.remarks:
            if p.name_points_elsewhere:
                kind = "village: code's village differs, and the name is another ingested village's title"
            else:
                kind = "village: name differs from the code's village (hamlet, colony or spelling?)"
            s.warn(kind, f"village {p.index}: {remark}")


def run(schemes: list[Scheme], aliases, ingested: Ingested) -> dict[str, list[tuple[Scheme, VillagePart]]]:
    for s in schemes:
        check_fields(s, aliases, ingested)
    mark_duplicates(schemes)
    for s in schemes:
        add_warnings(s)
        s.villages = pair_villages(s, ingested)
        for p in s.villages:
            resolve_village(p, s, ingested)
    additions = check_additions(schemes)
    for s in schemes:
        decide(s)
    return additions


# ── report ──────────────────────────────────────────────────────────────────

def _fmt(values: list[float]) -> Optional[str]:
    return " & ".join(f"{v:g}" for v in values) if values else None


SCHEME_COLUMNS = [
    "sheet", "row", "status", "failures", "warnings", "state_scheme_id", "centre_scheme_id", "scheme_name",
    "division", "sub_division (register)", "sub_division_title", "planned_fhtc", "achieved_fhtc",
    "work_status (register)", "work_status", "operating_status (register)", "operating_status",
    "pump_count", "pump_discharge_lpm", "units_consumed_per_hour", "pump_bhp", "pump_head_m",
    "bulk_flow_meter", "latitude", "longitude", "coordinate_note", "village_lgd_code (register)",
    "village_name (register)", "villages", "village_resolution",
]
VILLAGE_COLUMNS = [
    "sheet", "row", "scheme_status", "state_scheme_id", "scheme_name", "sub_division_title", "village_no",
    "register_code", "register_name", "register_panchayat_code", "register_panchayat_name", "register_block_code",
    "register_block_name", "resolution", "village_lgd_code", "village_title", "village_panchayat / block",
    "remarks",
]
ADDITION_COLUMNS = [
    "village_lgd_code", "village_name", "panchayat_code", "panchayat", "block", "feasibility", "problems",
    "notes", "register_panchayat", "register_block", "schemes",
]


def write_report(schemes: list[Scheme], additions, ingested: Ingested, register: Path, out: Path) -> None:
    from openpyxl import Workbook
    from openpyxl.styles import Alignment, Font, PatternFill

    wb = Workbook()
    summary = wb.active
    summary.title = "Summary"
    bold = Font(bold=True)

    def line(*values, strong=False):
        summary.append(list(values))
        if strong:
            for c in summary[summary.max_row]:
                c.font = bold

    sheets = list(dict.fromkeys(s.sheet for s in schemes))
    line("Punjab scheme register check (Ludhiana)", strong=True)
    line(f"Register: {register.name}. Ingested data: {len(ingested.villages)} villages, "
         f"{len(ingested.panchayats)} panchayats, {len(ingested.blocks)} blocks, "
         f"{len(ingested.sub_divisions)} sub-divisions. Generated {date.today().isoformat()}.")
    line()
    line("Schemes by status", *sheets, "total", strong=True)
    for st in STATUS_ORDER:
        counts = Counter(s.sheet for s in schemes if s.status == st)
        line(st, *(counts[sh] for sh in sheets), sum(counts.values()))
    line("total rows", *(sum(1 for s in schemes if s.sheet == sh) for sh in sheets), len(schemes))
    line()
    for st in STATUS_ORDER:
        line(st, STATUS_MEANING[st])
    line()

    line("Why schemes are NOT_ELIGIBLE (a row can have several)", "rows", strong=True)
    reasons = Counter(r for s in schemes if s.status == NOT_ELIGIBLE for r in {r for r, _ in s.failures})
    for reason, n in reasons.most_common():
        line(reason, n)
    line()

    line("Villages by resolution (one per village a scheme names; duplicates excluded)", "villages", strong=True)
    resolutions = Counter(p.resolution for s in schemes if not s.duplicate_of for p in s.villages)
    for r in RESOLUTION_ORDER:
        line(r, resolutions[r], RESOLUTION_MEANING[r])
    feasible = Counter(BLOCKED if any(p.resolution == BLOCKED for _, p in uses) else ADDABLE
                       for uses in additions.values())
    line("distinct new village codes", len(additions),
         f"{feasible[ADDABLE]} addable, {feasible[BLOCKED]} not (LGD_Additions)")
    line("schemes naming more than one village", sum(1 for s in schemes if len(s.villages) > 1 and not s.duplicate_of))
    line()

    line("Warnings (do not fail a scheme)", "rows", strong=True)
    warns = Counter(k for s in schemes if not s.duplicate_of for k in {k for k, _ in s.warnings})
    for kind, n in warns.most_common():
        line(kind, n)
    coord = Counter(n for s in schemes if not s.duplicate_of for n in s.coordinate_notes)
    for note, n in coord.most_common():
        line(f"coordinates: {note}", n)
    line()

    line("Notes for the ingestion step (our own scripts, not the UI upload)", strong=True)
    bfm = [s for s in schemes if not s.duplicate_of and status_key(s.raw["bfm"]) == "yes"]
    for note in [
        "house_hold_count is not in the register; the column defaults to 0.",
        "Statuses are mapped: work Complete → Completed, Handed Over, Not Started; operating Operational → "
        "Operative, Non Operational → Non-Operative, Partial Operational → Partially Operative.",
        "sub_division_title is the ingested sub-division the aliases file maps the register's name to; the "
        "scheme is linked to it.",
        "Villages are linked by the ingested village (level 5) a code or name resolved to, so a code that is also "
        "another level's code is no problem.",
        "A shared state scheme id loads as separate schemes; the UI upload would upsert them into one, and "
        "readings or operator mappings sent by that id reach only the first.",
        "A new village has no boundary (no geometry), as level 5 sub-divisions have none.",
        f"Bulk flow meter installed on {len(bfm)} schemes: " + ", ".join(f"{s.state_id or s.name}" for s in bfm)
        + " (BFM readings instead of ELM?).",
        "Pump registry: pump_discharge_capacity = discharge (L/min), units_consumed_per_hour, pump_head = working "
        "head (m), motor_power = Pump BHP (unit bHP?). A '&' value means one pump each; a value given once on a "
        "multi-pump row may be the total.",
    ]:
        line(note)
    summary.column_dimensions["A"].width = 70
    for col in "BCDEFG":
        summary.column_dimensions[col].width = 16

    ws = wb.create_sheet("Schemes")
    ws.append(SCHEME_COLUMNS)
    for s in schemes:
        raw = s.raw
        ws.append([
            s.sheet, s.row, s.status if not s.duplicate_of else f"{DUPLICATE} of {s.duplicate_of}",
            "\n".join(d for _, d in s.failures) or None, "\n".join(d for _, d in s.warnings) or None,
            s.state_id, s.centre_id, s.name,
            text(raw["division"]), text(raw["sub_division"]), s.sub_division_title, s.planned, s.achieved,
            text(raw["work_status"]), s.work_status, text(raw["operating_status"]), s.operating_status,
            s.pump_count, _fmt(s.discharge) or text(raw["discharge"]), _fmt(s.units) or text(raw["units"]),
            _fmt(s.bhp) or text(raw["bhp"]), _fmt(s.head) or text(raw["head"]), text(raw["bfm"]),
            s.lat, s.lon, s.coordinate_note, text(raw["village_code"]), text(raw["village_name"]),
            "\n".join(f"{p.village.code} {p.village.title}" if p.village else f"{p.code or '-'} {p.name or ''}"
                      for p in s.villages) or None,
            ", ".join(p.resolution for p in s.villages) or None,
        ])

    vs = wb.create_sheet("Villages")
    vs.append(VILLAGE_COLUMNS)
    for s in schemes:
        if s.duplicate_of:
            continue
        for p in s.villages:
            v = p.village
            vs.append([
                s.sheet, s.row, s.status, s.state_id, s.name, s.sub_division_title, p.index, p.code, p.name,
                p.panchayat_code, text(s.raw["panchayat_name"]), text(s.raw["block_code"]),
                text(s.raw["block_name"]), p.resolution, v.code if v else None, v.title if v else None,
                ingested.village_path(v) if v else None, "\n".join(p.problems + p.remarks) or None,
            ])

    def distinct(values) -> Optional[str]:
        return "\n".join(dict.fromkeys(v for v in values if v)) or None

    ad = wb.create_sheet("LGD_Additions")
    ad.append(ADDITION_COLUMNS)
    for code, uses in sorted(additions.items(), key=lambda kv: int(kv[0])):
        parts = [p for _, p in uses]
        ad.append([
            code, distinct(p.name for p in parts), distinct(p.parent_code for p in parts),
            distinct(("NEW: " if p.new_panchayat else "") + (p.parent_title or "?") for p in parts if p.parent_code),
            distinct(p.block.label() for p in parts if p.block),
            BLOCKED if any(p.resolution == BLOCKED for p in parts) else ADDABLE,
            distinct(r for p in parts for r in p.problems),
            distinct(r for p in parts for r in p.remarks if not r.startswith("add ")),
            distinct(f"{p.panchayat_code or '-'} {text(s.raw['panchayat_name']) or ''}".strip() for s, p in uses),
            distinct(f"{text(s.raw['block_code']) or '-'} {text(s.raw['block_name']) or ''}".strip() for s, _ in uses),
            "\n".join(f"{x.ref} {x.state_id or '-'} '{x.name}'" for x, _ in uses),
        ])

    fills = {ELIGIBLE: "C6EFCE", ELIGIBLE_PENDING_LGD: "DDEBF7", ELIGIBLE_PARTIAL: "FFEB9C",
             NOT_ELIGIBLE: "FFC7CE", DUPLICATE: "D9D9D9", ADDABLE: "C6EFCE", BLOCKED: "FFC7CE",
             BY_CODE: "C6EFCE", BY_NAME: "C6EFCE", UNRESOLVED: "FFC7CE"}
    for sheet, status_col in ((ws, "status"), (vs, "resolution"), (ad, "feasibility")):
        header = [c.value for c in sheet[1]]
        for c in sheet[1]:
            c.font = bold
        sheet.freeze_panes = "A2"
        sheet.auto_filter.ref = sheet.dimensions
        idx = header.index(status_col)
        for row in sheet.iter_rows(min_row=2):
            colour = fills.get(str(row[idx].value).split(" ")[0])
            if colour:
                row[idx].fill = PatternFill("solid", fgColor=colour)
            for cell in row:
                cell.alignment = Alignment(wrap_text=True, vertical="top")
        for column in sheet.columns:
            width = max((max(len(x) for x in str(c.value).split("\n")) for c in column if c.value is not None),
                        default=8)
            sheet.column_dimensions[column[0].column_letter].width = min(max(width + 2, 8), 60)
    out.parent.mkdir(parents=True, exist_ok=True)
    wb.save(out)


# ── entry point ─────────────────────────────────────────────────────────────

def main(argv: Optional[list[str]] = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--register", type=Path, required=True)
    ap.add_argument("--lgd-workbook", type=Path, required=True)
    ap.add_argument("--dept-workbook", type=Path, required=True)
    ap.add_argument("--aliases", type=Path, default=DEFAULT_ALIASES)
    ap.add_argument("--out", type=Path, required=True)
    args = ap.parse_args(argv)

    ingested = Ingested(load_lgd_workbook(args.lgd_workbook), load_sub_division_titles(args.dept_workbook))
    schemes = read_register(args.register)
    additions = run(schemes, load_aliases(args.aliases), ingested)
    write_report(schemes, additions, ingested, args.register, args.out)

    counts = Counter(s.status for s in schemes)
    print(f"{len(schemes)} register rows: " + ", ".join(f"{st} {counts[st]}" for st in STATUS_ORDER))
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
