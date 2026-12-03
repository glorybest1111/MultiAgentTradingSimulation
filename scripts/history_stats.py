"""Count archived fills and decisions and measure their UTF-8 files on disk."""

import argparse
import csv
from pathlib import Path


def count_rows(path):
    with path.open(encoding="utf-8-sig", newline="") as stream:
        reader = csv.reader(stream, strict=True)
        header = next(reader)
        if header[:3] != ["experiment", "tick", "time"]:
            raise ValueError(f"{path}: unexpected header")
        count = 0
        for row in reader:
            # Some imported logs contain a second header after their first record.
            if not row or row == header:
                continue
            if len(row) != len(header) or not row[1].isdigit():
                raise ValueError(f"{path}:{reader.line_num}: invalid record")
            count += 1
        return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, nargs="?", default=Path("data"))
    parser.add_argument("--exclude-runs", action="store_true", help="measure historical samples only")
    args = parser.parse_args()
    if not args.directory.is_dir():
        parser.error(f"missing directory: {args.directory}")
    totals = {"trades": [0, 0, 0], "decisions": [0, 0, 0]}
    for path in sorted(args.directory.rglob("*.csv")):
        if args.exclude_runs and "runs" in path.relative_to(args.directory).parts:
            continue
        if path.name == "trades.csv" or path.name.endswith("_trade_log.csv"):
            kind = "trades"
        elif path.name == "decisions.csv" or path.name.endswith("_decision_log.csv"):
            kind = "decisions"
        else:
            continue
        try:
            records = count_rows(path)
        except (OSError, UnicodeError, csv.Error, ValueError, StopIteration) as exc:
            parser.exit(1, f"Cannot read {path}: {exc}\n")
        totals[kind][0] += 1
        totals[kind][1] += records
        totals[kind][2] += path.stat().st_size

    for kind, (files, records, size) in totals.items():
        print(f"{kind:9} {files:3} files  {records:8,} records  {size:12,} B")
    size = sum(entry[2] for entry in totals.values())
    print(f"total CSV size: {size:,} B ({size / 1024**2:.2f} MiB)")


if __name__ == "__main__":
    main()
