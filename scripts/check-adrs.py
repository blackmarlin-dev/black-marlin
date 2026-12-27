#!/usr/bin/env python3
"""Checks the ADRs' statuses: each one's Status line uses a known status, and docs/adr/README.md
lists every ADR with the same status. Run from anywhere: python3 scripts/check-adrs.py"""

import re
import sys
from pathlib import Path

ADR_DIR = Path(__file__).resolve().parent.parent / "docs" / "adr"

STATUSES = (
    "Principle: a rule with nothing to build",
    "Proposed, before launch / Proposed, after launch: written, not yet agreed",
    "Accepted: agreed, nothing built yet",
    "In progress: phase N of M built",
    "Built: done; the ADR says what was built",
    "Declined",
    "Superseded by NNNN",
)
VALID = re.compile(
    r"Principle|Proposed, (before|after) launch|Accepted|In progress: phase \d+ of \d+ built|Built|Declined"
    r"|Superseded by (\d{4})"
)
STATUS_LINE = re.compile(r"^\*\*Status:\*\* (.+?)(?: · |$)")
ROW = re.compile(r"^\| \[(\d{4})\]\(([^)]+)\) \| (.+) \| ([^|]+?) \|$")


def main() -> int:
    errors = []
    files = {p.name[:4]: p for p in sorted(ADR_DIR.glob("[0-9][0-9][0-9][0-9]-*.md"))}

    statuses = {}
    for number, path in files.items():
        lines = path.read_text(encoding="utf-8").splitlines()
        match = next((STATUS_LINE.match(l) for l in lines[:6] if STATUS_LINE.match(l)), None)
        if not match:
            errors.append(f"{path.name}: no '**Status:** ...' line near the top. Add one after the title.")
            continue
        status = match.group(1)
        valid = VALID.fullmatch(status)
        if not valid:
            errors.append(f"{path.name}: status '{status}' isn't one of the statuses below. Use one of them.")
        elif valid.group(2) and valid.group(2) not in files:
            errors.append(f"{path.name}: superseded by ADR {valid.group(2)}, which doesn't exist.")
        statuses[number] = status

    listed = {}
    for i, line in enumerate((ADR_DIR / "README.md").read_text(encoding="utf-8").splitlines(), 1):
        if not line.startswith("| ["):
            continue
        row = ROW.match(line)
        if not row:
            errors.append(f"README.md:{i}: a row that doesn't read as | [NNNN](file) | decision | status |.")
            continue
        number, target, decision, status = row.groups()
        if re.search(r"(?<!\\)\|", decision):
            errors.append(f"README.md:{i}: ADR {number}'s decision has a '|' that splits the row. Write it as '\\|'.")
        if number in listed:
            errors.append(f"README.md:{i}: ADR {number} is listed twice.")
        listed[number] = status
        if number not in files:
            errors.append(f"README.md:{i}: ADR {number} has no file. Write it or take the row out.")
        elif target != files[number].name:
            errors.append(f"README.md:{i}: ADR {number} links to {target}, but the file is {files[number].name}.")
        elif number in statuses and status != statuses[number]:
            errors.append(f"README.md:{i}: ADR {number} is '{status}' here but '{statuses[number]}' in its file."
                          " Make them the same.")

    for number, path in files.items():
        if number not in listed:
            errors.append(f"README.md: {path.name} isn't listed. Add a row for it.")

    if errors:
        print("\n".join(errors))
        print("\nStatuses:\n" + "\n".join(f"  {s}" for s in STATUSES))
        return 1
    print(f"{len(files)} ADRs, each with a known status that the index agrees with.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
