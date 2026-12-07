"""Combine the register's pump operators, section officers and SDOs into one sheet of user-scheme mappings to review.

Every non-blank row of every tab, highlighted (yellow, skipped as a scheme) or not, gives one row per role: its pump
operator, section officer and SDO with the row's state scheme id. A row is highlighted by the rule
``combine_scheme_register.py`` uses, and a state scheme id is live when a row that is not highlighted has it (those
rows' schemes are what was loaded).

The cleaned values sit under user-service's upload headers (``full_name``, ``phone_number``, ``person_type``,
``state_scheme_id``); the upload takes one row per user and scheme, finds the user by phone, stores ``full_name`` as
the title and rejects the whole file when a row's scheme is not live. Names are trimmed and their inner whitespace
collapsed, case kept; a mobile loses its spaces and hyphens and must then be 10 digits starting 6-9.

The platform keeps one user, of one role and one name, per phone. A phone given with several names takes the most
frequent one on live rows, or its entry in ``NAME_CHOICES`` (a tie, or no name at all), on every row; the
Correction column shows each change. ``MOBILE_SPLITS`` lists cells giving one person several mobiles: each mobile
becomes a user of that name, mapped to the row's scheme.

Status, one per row:
    READY           can be uploaded as it is
    SKIPPED         not loaded, by the user's rule: no mobile, or one that is not a 10-digit mobile
    ISSUE           a data problem still open (Issue says what)
    DUPLICATE       an earlier row already maps this phone, role and scheme
    NO_USER         the register gives no person for the role ('-', 'NOT IDENTIFIED', ...)
    NO_LIVE_SCHEME  the row is highlighted, so its scheme was not loaded and cannot be mapped (Issue says whether
                    the person is still created through a live scheme, and lists any data problem)

Stops without writing when a decision doesn't match its row or matches none.

``--upload-out`` also writes the READY rows as user-service upload files (first sheet; header exactly
``first_name,last_name,full_name,phone_number,person_type,state_scheme_id``; names in ``full_name`` only, the only
one stored): one file per role, ``<stem>_<person_type>.xlsx``, split by whole users into ``_<n>`` parts above
``UPLOAD_MAX_ROWS``. The upload commits every 1000 rows and, per part, tells analytics that each user's mappings are
that part's schemes only (analytics replaces them), so a user must never span two parts; one role per file keeps
each user in one. An upload replaces the mappings of every user it holds, so a later file must list each of its
users' schemes in full; hence nothing is written while a live row is still an ISSUE.

Usage (needs openpyxl), from this directory:
    python combine_user_register.py --register "../data/Jal Soochak Sheet 25.11.2026-1.xlsx" \
        --out ../output/punjab_user_register_combined_ludhiana.xlsx \
        [--upload-out ../output/punjab_user_upload_ludhiana.xlsx]
"""

from __future__ import annotations

import argparse
import re
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass, field, replace
from pathlib import Path
from typing import Any, NamedTuple, Optional

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "scheme_master"))
from combine_scheme_register import (  # noqa: E402
    CORRECTION, SOURCE_ROW, SOURCE_SHEET, STATE_ID_HEADER, YELLOW, fill_rgb, header_key, is_blank, write_sheet,
)

SHEET = "Users"
READY, SKIPPED, ISSUE, DUPLICATE, NO_USER, NO_LIVE_SCHEME = (
    "READY", "SKIPPED", "ISSUE", "DUPLICATE", "NO_USER", "NO_LIVE_SCHEME")
STATUSES = (READY, SKIPPED, ISSUE, DUPLICATE, NO_USER, NO_LIVE_SCHEME)
USER_RULE = "user, 2026-11-26"
UPLOAD_HEADERS = ["first_name", "last_name", "full_name", "phone_number", "person_type", "state_scheme_id"]
UPLOAD_SHEET = "Upload"
UPLOAD_MAX_ROWS = 1000  # user-service PumpOperatorUploadServiceImpl.CHUNK_SIZE


@dataclass(frozen=True)
class Role:
    person_type: str
    label: str
    name_header: str
    mobile_header: str


ROLES = (
    Role("pump_operator", "pump operator", "Pump Operator Name", "Pump Operator Mobile"),
    Role("section_officer", "section officer", "Section Officer Name", "Section Officer Mobile"),
    Role("sub_divisional_officer", "SDO", "SDO Name", "SDO Mobile"),
)
CONTEXT_HEADERS = ("Scheme Name", "Sub Division Name", "JE Section No.")
HEADERS = ["state_scheme_id", "person_type", "full_name", "phone_number", "Status", "Issue", CORRECTION,
           "Register Name", "Register Mobile", *CONTEXT_HEADERS, SOURCE_SHEET, SOURCE_ROW, "Highlighted"]

MOBILE = re.compile(r"[6-9]\d{9}")
MOBILE_SEPARATORS = re.compile(r"[\n,;/&]")
NO_PERSON = re.compile(r"-+|n/?a|nil|none|not identified|non functional scheme|attached with .+", re.IGNORECASE)


class NameChoice(NamedTuple):
    """The name of the user whose mobile is on this row; the row's register name must read ``register_name``."""
    sheet: str
    row: int
    person_type: str
    state_id: str
    register_name: Optional[str]
    name: str
    reason: str


class MobileSplit(NamedTuple):
    """A row whose mobile cell gives one person several mobiles; each becomes a user named as the row."""
    sheet: str
    row: int
    person_type: str
    state_id: str
    register_name: str
    reason: str


# The user's choices, 2026-11-26. Each names the row's state scheme id and register name, so an edited or re-sorted
# register stops the run instead of changing another row.
NAME_CHOICES = [
    NameChoice("Final Khanna", 162, "pump_operator", "TW4812", "Kulwant Singh", "Chanan Singh",
               f"tied with 'Chanan Singh' (r4) for this mobile; 'Chanan Singh' chosen ({USER_RULE})"),
    NameChoice("Final Div 1 Ludhiana", 67, "pump_operator", "TW18678", "Conractor Harjot Singh", "Harjot Singh",
               f"tied with 'Harjot Singh' (r154) for this mobile; the name without 'Conractor' kept ({USER_RULE})"),
    NameChoice("Final Div 2 Ludhiana", 158, "pump_operator", "TW19403", "Sarabjit Singh", "Surinder Kumar",
               f"tied with 'Surinder Kumar' (r58) for this mobile; 'Surinder Kumar' chosen ({USER_RULE})"),
    NameChoice("Final Div 3 Ludhiana", 118, "pump_operator", "TW6605", "Parminder Singh", "Tek Singh",
               f"tied with 'Tek Singh' (r67) for this mobile; 'Tek Singh' chosen ({USER_RULE})"),
    NameChoice("Final Khanna", 202, "pump_operator", "TW4107", None, "Pump Operator",
               f"no name given; placeholder until the field team gives one ({USER_RULE})"),
]
MOBILE_SPLITS = [
    MobileSplit("Final Div 1 Ludhiana", 114, "pump_operator", "TW21633", "Parminder Singh",
                f"both mobiles get a user named 'Parminder Singh', mapped to the scheme ({USER_RULE})"),
]


@dataclass
class Entry:
    sheet: str
    row: int
    highlighted: bool
    state_id: str
    role: Role
    register_name: Any
    register_mobile: Any
    context: list[Any]
    mobile: Any = None
    name: Optional[str] = None
    name_problem: Optional[str] = None
    phone: Optional[str] = None
    no_person: bool = False
    skip: Optional[str] = None
    issues: list[str] = field(default_factory=list)
    corrections: list[str] = field(default_factory=list)
    status: str = READY

    @property
    def ref(self) -> str:
        return f"{self.sheet} r{self.row}"

    def matches(self, decision: NameChoice | MobileSplit) -> bool:
        return (self.sheet, self.row, self.role.person_type) == (decision.sheet, decision.row, decision.person_type)


def clean_text(raw: Any) -> str:
    return re.sub(r"\s+", " ", str(raw)).strip() if raw is not None else ""


def cell_text(raw: Any) -> str:
    if isinstance(raw, float) and raw.is_integer():
        raw = int(raw)
    return str(raw).strip()


def is_no_person(raw: Any) -> bool:
    return is_blank(raw) or NO_PERSON.fullmatch(clean_text(raw)) is not None


def mobile_parts(raw: Any) -> list[str]:
    return [p.strip() for p in MOBILE_SEPARATORS.split(cell_text(raw)) if p.strip()]


def parse_mobile(text: str) -> tuple[Optional[str], Optional[str]]:
    """(10-digit mobile, None), or (None, why it is not one)."""
    digits = re.sub(r"[\s\-]", "", text)
    if MOBILE.fullmatch(digits):
        return digits, None
    if not digits.isdigit():
        return None, f"mobile {text!r} is not a number"
    if len(digits) != 10:
        return None, f"mobile {text!r} has {len(digits)} digits, not 10"
    return None, f"mobile {text!r} starts with {digits[0]}, not 6-9 (a landline?)"


def read_entries(path: Path) -> list[Entry]:
    from openpyxl import load_workbook

    styled = load_workbook(path)
    values = load_workbook(path, data_only=True)
    entries: list[Entry] = []
    for ws in styled.worksheets:
        wv = values[ws.title]
        columns = {header_key(c.value): c.column for c in ws[1] if header_key(c.value)}
        needed = [STATE_ID_HEADER, *CONTEXT_HEADERS] + [h for r in ROLES for h in (r.name_header, r.mobile_header)]
        missing = [h for h in needed if header_key(h) not in columns]
        if missing:
            raise SystemExit(f"{ws.title}: no column {', '.join(missing)}")
        highlighted = {c.row for row in ws.iter_rows(min_row=2) for c in row if fill_rgb(c) == YELLOW}

        def cell(r: int, header: str) -> Any:
            return wv.cell(r, columns[header_key(header)]).value

        for r in range(2, ws.max_row + 1):
            if all(is_blank(wv.cell(r, col).value) for col in columns.values()):
                continue
            for role in ROLES:
                mobile = cell(r, role.mobile_header)
                entries.append(Entry(ws.title, r, r in highlighted, clean_text(cell(r, STATE_ID_HEADER)), role,
                                     cell(r, role.name_header), mobile, [cell(r, h) for h in CONTEXT_HEADERS],
                                     mobile=mobile))
    return entries


def expand_splits(entries: list[Entry], problems: list[str]) -> list[Entry]:
    out: list[Entry] = []
    used: set[MobileSplit] = set()
    for e in entries:
        split = next((s for s in MOBILE_SPLITS if e.matches(s)), None)
        if split is None:
            out.append(e)
            continue
        used.add(split)
        parts = mobile_parts(e.register_mobile)
        if e.state_id != split.state_id or clean_text(e.register_name) != split.register_name or len(parts) < 2:
            problems.append(f"mobile split for {e.ref} expects {split.state_id} with {split.register_name!r} and "
                            f"several mobiles; the row has {e.state_id} with {clean_text(e.register_name)!r} "
                            f"and {len(parts)} mobile(s)")
            out.append(e)
            continue
        for i, part in enumerate(parts, start=1):
            out.append(replace(e, mobile=part, issues=[], corrections=[
                f"mobile {i} of {len(parts)} in the cell: {split.reason}"]))
    problems.extend(f"mobile split for {s.sheet} r{s.row} matched no row" for s in MOBILE_SPLITS if s not in used)
    return out


def check_entry(e: Entry) -> None:
    """The row's own problems: what its name and mobile cells hold."""
    name_given, mobile_given = not is_no_person(e.register_name), not is_no_person(e.mobile)
    if not name_given and not mobile_given:
        e.no_person = True
        e.issues.append(f"no {e.role.label} given ({clean_text(e.register_name) or 'blank'})")
        return
    if not name_given:
        e.name_problem = f"no {e.role.label} name for the mobile"
    elif "\n" in str(e.register_name).strip():
        e.name_problem = f"name cell gives more than one person ({clean_text(e.register_name)!r})"
    else:
        e.name = clean_text(e.register_name)
    if not mobile_given:
        e.skip = f"no mobile for {clean_text(e.register_name)!r}"
        return
    parts = mobile_parts(e.mobile)
    if len(parts) > 1:
        e.issues.append(f"mobile {cell_text(e.mobile)!r} gives {len(parts)} numbers")
        return
    e.phone, why = parse_mobile(parts[0])
    if why:
        e.skip = why


def resolve_names(entries: list[Entry], live_ids: set[str], problems: list[str]) -> None:
    """Gives every row of a phone the phone's one name, and flags a phone given for two roles."""
    chosen: dict[str, NameChoice] = {}
    used: set[NameChoice] = set()
    for e in entries:
        for c in NAME_CHOICES:
            if not e.matches(c):
                continue
            used.add(c)
            if e.state_id != c.state_id or clean_text(e.register_name) != (c.register_name or "") or not e.phone:
                problems.append(f"name choice for {e.ref} expects {c.state_id} with {c.register_name!r} and a "
                                f"mobile; the row has {e.state_id} with {clean_text(e.register_name)!r}"
                                + ("" if e.phone else " and no mobile"))
            else:
                chosen[e.phone] = c
    problems.extend(f"name choice for {c.sheet} r{c.row} matched no row" for c in NAME_CHOICES if c not in used)

    by_phone: dict[str, list[Entry]] = defaultdict(list)
    for e in entries:
        if e.phone:
            by_phone[e.phone].append(e)
    for phone, group in by_phone.items():
        live_names = Counter(e.name for e in group if e.state_id in live_ids and e.name)
        name: Optional[str] = None
        if phone in chosen:
            name, reason = chosen[phone].name, chosen[phone].reason
        elif len(live_names) == 1:
            name, reason = next(iter(live_names)), f"the mobile's name on loaded rows ({USER_RULE})"
        elif live_names:
            (top, n), (_, runner_up) = live_names.most_common(2)
            if n > runner_up:
                name, reason = top, f"the mobile's most frequent name on loaded rows ({USER_RULE})"
        names = live_names or Counter(e.name for e in group if e.name)
        for e in group:
            if name is None:
                if len(names) > 1:
                    listed = ", ".join(f"{k!r} ×{v}" for k, v in names.most_common())
                    e.issues.append(f"mobile is given with {len(names)} names, none most frequent: {listed}")
            elif e.name != name:
                given = clean_text(e.register_name)
                e.corrections.append(f"name {repr(given) if given else 'blank'} → {name!r}: {reason}")
                e.name = name
        roles = Counter(e.role.label for e in group)
        if len(roles) > 1:
            listed = ", ".join(f"{r} ×{c}" for r, c in roles.most_common())
            for e in group:
                e.issues.append(f"mobile is given for {len(roles)} roles: {listed}")
    for e in entries:
        if e.name is None and e.name_problem:
            e.issues.append(e.name_problem)


def assign_status(entries: list[Entry], live_ids: set[str]) -> None:
    live = [e for e in entries if e.state_id in live_ids]
    seen: set[tuple[str, str, str]] = set()
    for e in live:
        if e.no_person:
            e.status = NO_USER
        elif e.skip:
            e.status = SKIPPED
            e.issues.insert(0, f"{e.skip}; skipped ({USER_RULE})")
        elif e.issues:
            e.status = ISSUE
        elif (key := (e.phone, e.role.person_type, e.state_id.casefold())) in seen:
            e.status = DUPLICATE
            e.issues.append("same phone, role and scheme as an earlier row")
        else:
            seen.add(key)

    # The live row that creates each person, a READY one when there is one.
    created_by: dict[tuple[str, str], Entry] = {}
    for e in sorted(live, key=lambda x: x.status != READY):
        if e.phone and e.name:
            created_by.setdefault((e.phone, e.role.person_type), e)
    for e in entries:
        if e.state_id in live_ids:
            continue
        e.status = NO_LIVE_SCHEME
        if e.skip:
            e.issues.insert(0, e.skip)
        via = created_by.get((e.phone, e.role.person_type)) if e.phone and e.name else None
        if via is None:
            e.issues.insert(0, "scheme not loaded" if e.no_person or not e.phone
                            else f"scheme not loaded, and the {e.role.label} is on no loaded scheme")
        else:
            e.issues.insert(0, f"scheme not loaded; the {e.role.label} is created through {via.ref}"
                               + (" once its issue is resolved" if via.status == ISSUE else ""))


def upload_parts(entries: list[Entry]) -> list[tuple[Role, list[Entry]]]:
    """Each role's READY rows, a user's rows together, in parts of at most UPLOAD_MAX_ROWS holding whole users."""
    parts: list[tuple[Role, list[Entry]]] = []
    for role in ROLES:
        by_user: dict[str, list[Entry]] = defaultdict(list)
        for e in entries:
            if e.role is role and e.status == READY:
                by_user[e.phone].append(e)
        current: list[Entry] = []
        for rows in by_user.values():
            if len(rows) > UPLOAD_MAX_ROWS:
                raise SystemExit(f"a {role.label} has {len(rows)} schemes, more than one upload part holds")
            if len(current) + len(rows) > UPLOAD_MAX_ROWS:
                parts.append((role, current))
                current = []
            current.extend(rows)
        if current:
            parts.append((role, current))
    return parts


def write_uploads(entries: list[Entry], out: Path) -> list[tuple[Path, int]]:
    from openpyxl import Workbook

    parts = upload_parts(entries)
    per_role = Counter(role.person_type for role, _ in parts)
    seen = Counter()
    written = []
    for role, rows in parts:
        seen[role.person_type] += 1
        suffix = f"_{seen[role.person_type]}" if per_role[role.person_type] > 1 else ""
        path = out.with_name(f"{out.stem}_{role.person_type}{suffix}{out.suffix}")
        formats = ["General"] * len(UPLOAD_HEADERS)
        formats[UPLOAD_HEADERS.index("phone_number")] = "@"
        wb = Workbook()
        wb.active.title = UPLOAD_SHEET
        write_sheet(wb.active, UPLOAD_HEADERS,
                    [([None, None, e.name, e.phone, e.role.person_type, e.state_id], formats) for e in rows])
        path.parent.mkdir(parents=True, exist_ok=True)
        wb.save(path)
        written.append((path, len(rows)))
    return written


def main(argv: Optional[list[str]] = None) -> int:
    from openpyxl import Workbook

    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--register", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--upload-out", type=Path,
                    help="stem of the upload files, one per role (e.g. ../output/punjab_user_upload_ludhiana.xlsx)")
    args = ap.parse_args(argv)

    problems: list[str] = []
    entries = read_entries(args.register)
    live_ids = {e.state_id for e in entries if not e.highlighted}
    entries = expand_splits(entries, problems)
    for e in entries:
        check_entry(e)
    resolve_names(entries, live_ids, problems)
    assign_status(entries, live_ids)
    if problems:
        print("Not written:\n  " + "\n  ".join(problems), file=sys.stderr)
        return 1

    rows = []
    for e in entries:
        values = [e.state_id, e.role.person_type, e.name, e.phone, e.status, "\n".join(e.issues) or None,
                  "\n".join(e.corrections) or None, e.register_name, e.register_mobile, *e.context, e.sheet, e.row,
                  "Yes" if e.highlighted else "No"]
        formats = ["General"] * len(values)
        formats[HEADERS.index("phone_number")] = "@"
        rows.append((values, formats))
    wb = Workbook()
    wb.active.title = SHEET
    write_sheet(wb.active, HEADERS, rows)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    wb.save(args.out)

    print(f"{len(entries)} rows → {args.out}")
    print(f"{'':24}" + "".join(f"{s:>15}" for s in STATUSES))
    for role in ROLES:
        c = Counter(e.status for e in entries if e.role is role)
        ready = {e.phone for e in entries if e.role is role and e.status == READY}
        print(f"{role.person_type:24}" + "".join(f"{c[s]:>15}" for s in STATUSES) + f"   {len(ready)} ready users")
    print(f"corrections on {sum(1 for e in entries if e.corrections)} row(s)")

    if args.upload_out:
        open_issues = [e.ref for e in entries if e.status == ISSUE]
        if open_issues:
            print(f"Upload files not written: {len(open_issues)} row(s) still ISSUE, e.g. {open_issues[0]}",
                  file=sys.stderr)
            return 1
        for path, n in write_uploads(entries, args.upload_out):
            print(f"upload: {n} rows → {path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
