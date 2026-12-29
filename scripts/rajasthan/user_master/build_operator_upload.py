"""Build user-service's pump operator upload file from Rajasthan's scheme sheet.

Each sheet row gives one row: its valve operator, mapped to the scheme ``load_scheme_sheet.py`` loaded for that row
(``--ids``, the workbook it writes). By the user's rules (2026-12-29):
    - a row without a valid 10-digit mobile is skipped, so its scheme gets no operator;
    - a mobile given with several names takes the most frequent one, as typed. Between equally frequent names that
      differ only in case, the one with more capitals; any other tie stops the run.

Upload it with ``POST /api/v1/state-admin/pump-operators/upload``. An upload replaces all scheme mappings of every user
in it, so a corrected file must list all of a user's schemes, not only the changed ones.

Usage (needs openpyxl), from this directory:
    python build_operator_upload.py --sheet "../data/Rajasthan Scheme Master Data Acquisition - Parbatsar.xlsx" \
        --ids ../output/rajasthan_scheme_ids_parbatsar.xlsx \
        --out ../output/rajasthan_user_upload_parbatsar_pump_operator.xlsx
"""

from __future__ import annotations

import argparse
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Optional

from openpyxl import Workbook, load_workbook

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "punjab" / "user_master"))
from combine_user_register import (  # noqa: E402
    UPLOAD_HEADERS, UPLOAD_MAX_ROWS, UPLOAD_SHEET, cell_text, clean_text, parse_mobile, write_sheet,
)

PERSON_TYPE = "pump_operator"
VTC_NAME, VILLAGE_CODE = "VTC Name", "village LGD Code"
OPERATOR_NAME, OPERATOR_MOBILE = "Valve Operator Name", "Valve Operator Mobile"
SHEET_HEADERS = (VTC_NAME, VILLAGE_CODE, OPERATOR_NAME, OPERATOR_MOBILE)
ID_HEADERS = ("sheet_row", "state_scheme_id", "scheme_name", "village_lgd_code")


class BuildError(Exception):
    """The inputs can't give a correct upload file."""


@dataclass
class Operator:
    row: int
    village: str
    state_scheme_id: str
    sheet_name: str
    phone: str
    name: str = ""


def read_rows(path: Path, headers: tuple[str, ...]) -> list[tuple[int, dict[str, Any]]]:
    """The first sheet's rows that aren't blank, each with its row number."""
    rows = load_workbook(path, data_only=True).worksheets[0].iter_rows(values_only=True)
    column = {clean_text(header): i for i, header in enumerate(next(rows))}
    missing = [h for h in headers if h not in column]
    if missing:
        raise BuildError(f"{path.name} has no column {', '.join(missing)}")
    return [(number, {h: values[column[h]] for h in headers}) for number, values in enumerate(rows, start=2)
            if any(v is not None for v in values)]


def read_operators(sheet: Path, ids: Path) -> tuple[list[Operator], list[str]]:
    """The operators with a valid mobile, and a line per skipped row."""
    schemes = {cell["sheet_row"]: cell for _, cell in read_rows(ids, ID_HEADERS)}
    operators, skipped, problems = [], [], []
    for row, cell in read_rows(sheet, SHEET_HEADERS):
        village, scheme = clean_text(cell[VTC_NAME]), schemes.pop(row, None)
        if scheme is None or (village.casefold(), cell_text(cell[VILLAGE_CODE])) != (
                clean_text(scheme["scheme_name"]).casefold(), cell_text(scheme["village_lgd_code"])):
            problems.append(f"row {row} {village!r} is not the row its scheme id was given to")
            continue
        name = clean_text(cell[OPERATOR_NAME])
        phone, why = parse_mobile(cell_text(cell[OPERATOR_MOBILE] or ""))
        if phone is None:
            skipped.append(f"row {row} {village} ({scheme['state_scheme_id']}), {name}: {why}")
        elif not name:
            problems.append(f"row {row} {village!r} has a mobile but no operator name")
        else:
            operators.append(Operator(row, village, scheme["state_scheme_id"], name, phone))
    problems += [f"row {row} has a scheme id but is not in the sheet" for row in schemes]
    if problems:
        raise BuildError("\n  ".join(["the sheet and the scheme ids don't fit:", *problems[:20]]))
    return operators, skipped


def set_names(operators: list[Operator]) -> list[str]:
    """Gives each phone one name, and returns a line per phone the sheet gives several."""
    by_phone: dict[str, list[Operator]] = defaultdict(list)
    for o in operators:
        by_phone[o.phone].append(o)
    notes = []
    for group in by_phone.values():
        count = Counter(o.sheet_name for o in group)
        top = [name for name, n in count.items() if n == max(count.values())]
        if len({name.casefold() for name in top}) > 1:
            raise BuildError(f"rows {', '.join(str(o.row) for o in group)} share a mobile and no name is the most "
                             f"frequent: {', '.join(top)}")
        name = max(top, key=lambda n: sum(c.isupper() for c in n))
        for o in group:
            o.name = name
        if len(count) > 1:
            notes.append(f"{name!r} from " + ", ".join(f"{k!r} ×{n}" for k, n in count.most_common())
                         + f" (rows {', '.join(str(o.row) for o in group)})")
    return notes


def write_upload(path: Path, operators: list[Operator]) -> None:
    if len(operators) > UPLOAD_MAX_ROWS:
        raise BuildError(f"{len(operators)} rows; one upload holds {UPLOAD_MAX_ROWS}")
    formats = ["@" if header == "phone_number" else "General" for header in UPLOAD_HEADERS]
    wb = Workbook()
    wb.active.title = UPLOAD_SHEET
    write_sheet(wb.active, UPLOAD_HEADERS,
                [([None, None, o.name, o.phone, PERSON_TYPE, o.state_scheme_id], formats) for o in operators])
    path.parent.mkdir(parents=True, exist_ok=True)
    wb.save(path)


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--sheet", type=Path, required=True)
    parser.add_argument("--ids", type=Path, required=True, help="workbook of state scheme ids per sheet row")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        operators, skipped = read_operators(args.sheet, args.ids)
        notes = set_names(operators)
        write_upload(args.out, operators)
    except BuildError as e:
        print(f"Not written: {e}", file=sys.stderr)
        return 1
    print(f"{len(operators)} rows, {len({o.phone for o in operators})} operators → {args.out}")
    print("\n  ".join([f"Skipped {len(skipped)}:", *skipped]))
    print("\n  ".join([f"Mobiles given with several names {len(notes)}:", *notes]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
