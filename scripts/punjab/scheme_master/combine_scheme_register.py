"""Split the register into one sheet of the rows to ingest and a workbook of the rows highlighted in yellow.

A row is highlighted when any of its cells has a solid yellow fill: the field team marks rows to skip that way
(each tab's colour filter on the scheme id column shows them).

``--out`` gets every other non-blank row, from every tab, in tab and row order, under the union of the tabs' headers
(matched without whitespace or case; the first spelling wins), followed by the row's source tab and row number and
any correction from ``CORRECTIONS``. It has a single sheet, so ``check_scheme_register.py --register`` and the
loader read it as they read the register.

``--skipped-out`` gets the highlighted rows, one tab per register tab under that tab's own headers, followed by the
source row number; ranges merged across highlighted rows stay merged.

Values are written, not formulas. Stops without writing when a merged range spans a kept row (its value would sit
in one row only) or a correction doesn't match its row.

Usage (needs openpyxl), from this directory:
    python combine_scheme_register.py --register "../data/Jal Soochak Sheet 25.11.2026-1.xlsx" \
        --out ../output/punjab_scheme_register_combined_ludhiana.xlsx \
        --skipped-out ../output/punjab_scheme_register_skipped_ludhiana.xlsx
"""

from __future__ import annotations

import argparse
import re
import sys
from collections import Counter
from pathlib import Path
from typing import Any, NamedTuple, Optional

SHEET = "Combined"
SOURCE_SHEET, SOURCE_ROW, CORRECTION = "Source Sheet", "Source Row", "Correction"
STATE_ID_HEADER = "Punjab State Scheme Id"
YELLOW = "FFFFFF00"
FONT = "Arial"


class Correction(NamedTuple):
    sheet: str
    row: int
    state_id: str
    header: str
    register_value: Any
    value: Any
    reason: str


# Fixes the user decided, applied to kept rows. Each names the row's state scheme id and the register's value, so an
# edited or re-sorted register stops the run instead of changing another row.
CORRECTIONS = [
    Correction("Final Div 1 Ludhiana", 119, "TW1106", "Village LGD Code", 33755, 33719,
               "33755 is no LGD village; mapped to ingested 33719 Akalgarh (user, 2026-11-26)"),
    Correction("Final Div 1 Ludhiana", 132, "TW21295", "Village LGD Code", 33755, 33719,
               "33755 is no LGD village; mapped to ingested 33719 Akalgarh (user, 2026-11-26)"),
]


def header_key(raw: Any) -> str:
    return re.sub(r"\s+", "", str(raw or "")).casefold()


def is_blank(raw: Any) -> bool:
    return raw is None or (isinstance(raw, str) and not raw.strip())


def same_value(a: Any, b: Any) -> bool:
    return str(a).strip().casefold() == str(b).strip().casefold()


def fill_rgb(cell) -> Optional[str]:
    f = cell.fill
    if f is None or f.fill_type != "solid" or f.fgColor is None or f.fgColor.type != "rgb":
        return None
    return str(f.fgColor.rgb).upper()


def merged_headers(sheets) -> list[str]:
    """Union of the tabs' headers, each new one placed after the header it follows in its tab."""
    order: list[str] = []
    label: dict[str, str] = {}
    for ws in sheets:
        prev = None
        for c in ws[1]:
            key = header_key(c.value)
            if not key:
                continue
            if key not in label:
                label[key] = c.value
                order.insert(order.index(prev) + 1 if prev else 0, key)
            prev = key
    return [label[k] for k in order]


def write_sheet(ws, headers: list[Any], rows: list[tuple[list[Any], list[str]]]) -> None:
    from openpyxl.styles import Alignment, Font

    ws.append(headers)
    for cell in ws[1]:
        cell.font = Font(name=FONT, bold=True)
        cell.alignment = Alignment(wrap_text=True, vertical="top")
    for values, formats in rows:
        ws.append(values)
        for cell, fmt in zip(ws[ws.max_row], formats):
            cell.font = Font(name=FONT)
            cell.number_format = fmt
    ws.freeze_panes = "A2"
    ws.auto_filter.ref = ws.dimensions
    for column in ws.columns:
        width = max((len(str(c.value)) for c in column[1:] if c.value is not None), default=0)
        ws.column_dimensions[column[0].column_letter].width = min(max(width + 2, 10), 40)


def main(argv: Optional[list[str]] = None) -> int:
    from openpyxl import Workbook, load_workbook

    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--register", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--skipped-out", type=Path, required=True)
    args = ap.parse_args(argv)

    styled = load_workbook(args.register)
    values = load_workbook(args.register, data_only=True)
    headers = merged_headers(styled.worksheets)
    position = {header_key(h): i for i, h in enumerate(headers)}
    corrections: dict[tuple[str, int], list[Correction]] = {}
    for c in CORRECTIONS:
        corrections.setdefault((c.sheet, c.row), []).append(c)
    applied: list[Correction] = []

    kept: list[tuple[list[Any], list[str]]] = []
    skipped_tabs: list[tuple[str, list[Any], list[tuple[list[Any], list[str]]], list[tuple[int, int, int, int]]]] = []
    skipped_refs: list[str] = []
    counts: dict[str, Counter] = {}
    other_fills: Counter = Counter()
    problems: list[str] = []
    for ws in styled.worksheets:
        wv = values[ws.title]
        tab_headers = [c.value for c in ws[1]]
        columns = {header_key(h): col for col, h in enumerate(tab_headers, start=1) if header_key(h)}
        yellow_rows, seen = set(), counts.setdefault(ws.title, Counter())
        for row in ws.iter_rows(min_row=2):
            for c in row:
                rgb = fill_rgb(c)
                if rgb == YELLOW:
                    yellow_rows.add(c.row)
                elif rgb:
                    other_fills[(ws.title, rgb)] += 1
        for m in ws.merged_cells.ranges:
            spanned = set(range(m.min_row, m.max_row + 1))
            if m.min_row > 1 and spanned - yellow_rows:
                problems.append(f"{ws.title} {m.coord} is merged across kept row(s) {sorted(spanned - yellow_rows)}")

        skipped_rows: list[tuple[list[Any], list[str]]] = []
        out_row: dict[int, int] = {}
        for r in range(2, ws.max_row + 1):
            if all(is_blank(wv.cell(r, col).value) for col in columns.values()):
                continue
            if r in yellow_rows:
                seen["highlighted"] += 1
                skipped_refs.append(f"{ws.title} r{r}")
                out_row[r] = len(skipped_rows) + 2
                skipped_rows.append((
                    [wv.cell(r, col).value for col in range(1, len(tab_headers) + 1)] + [r],
                    [ws.cell(r, col).number_format for col in range(1, len(tab_headers) + 1)] + ["General"]))
                continue
            seen["kept"] += 1
            out = [None] * len(headers)
            formats = ["General"] * len(headers)
            for key, col in columns.items():
                out[position[key]] = wv.cell(r, col).value
                formats[position[key]] = ws.cell(r, col).number_format
            notes = []
            for fix in corrections.get((ws.title, r), []):
                state_id = wv.cell(r, columns[header_key(STATE_ID_HEADER)]).value
                current = out[position[header_key(fix.header)]]
                if not same_value(state_id, fix.state_id) or not same_value(current, fix.register_value):
                    problems.append(f"correction for {ws.title} r{r} expects {fix.state_id} with {fix.header} "
                                    f"{fix.register_value!r}; the row has {state_id} with {current!r}")
                out[position[header_key(fix.header)]] = fix.value
                notes.append(f"{fix.header}: {fix.register_value} → {fix.value} ({fix.reason})")
                applied.append(fix)
            kept.append((out + [ws.title, r, "\n".join(notes) or None], formats + ["General"] * 3))

        merges = []
        for m in ws.merged_cells.ranges:
            rows = [out_row.get(r) for r in range(m.min_row, m.max_row + 1)]
            if m.min_row > 1 and None not in rows and rows == list(range(rows[0], rows[0] + len(rows))):
                merges.append((rows[0], m.min_col, rows[-1], m.max_col))
        skipped_tabs.append((ws.title, tab_headers + [SOURCE_ROW], skipped_rows, merges))

    for fix in CORRECTIONS:
        if fix not in applied:
            problems.append(f"correction for {fix.sheet} r{fix.row} ({fix.header}) matched no kept row")
    if problems:
        print("Not written:\n  " + "\n  ".join(problems), file=sys.stderr)
        return 1

    combined = Workbook()
    combined.active.title = SHEET
    write_sheet(combined.active, headers + [SOURCE_SHEET, SOURCE_ROW, CORRECTION], kept)
    skipped = Workbook()
    skipped.remove(skipped.active)
    for title, tab_headers, rows, merges in skipped_tabs:
        ws = skipped.create_sheet(title)
        write_sheet(ws, tab_headers, rows)
        for min_row, min_col, max_row, max_col in merges:
            ws.merge_cells(start_row=min_row, start_column=min_col, end_row=max_row, end_column=max_col)
    for path, wb in ((args.out, combined), (args.skipped_out, skipped)):
        path.parent.mkdir(parents=True, exist_ok=True)
        wb.save(path)

    for title, c in counts.items():
        print(f"{title}: {c['kept'] + c['highlighted']} rows, {c['highlighted']} highlighted, {c['kept']} kept")
    print(f"total: {len(kept)} kept → {args.out}")
    print(f"       {len(skipped_refs)} highlighted → {args.skipped_out}")
    print(f"corrections applied: {len(applied)}")
    for (title, rgb), n in sorted(other_fills.items()):
        print(f"note: {title} has {n} cell(s) filled {rgb} (not yellow; kept)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
