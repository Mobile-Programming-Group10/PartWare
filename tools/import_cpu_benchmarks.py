"""Adds Blender Open Data CPU benchmark scores to the CPUs in partware.db.

Source: https://opendata.blender.org (Search Data page, device type CPU, exported as CSV with the
columns "Device Name", "Median Score", "Number of Benchmarks"). Blender publishes these results
as public domain data, so they can be used freely in the app.

The score is Blender's Benchmark Score: how fast the CPU renders 3D scenes (samples per minute,
summed over the test scenes). Higher is better. It measures multi-core rendering, not gaming.

Run from the PartWare folder:
    py tools/import_cpu_benchmarks.py tools/blender_cpu_benchmarks.csv --dry-run   # show matches, change nothing
    py tools/import_cpu_benchmarks.py tools/blender_cpu_benchmarks.csv             # write the scores
    py tools/import_cpu_benchmarks.py tools/blender_cpu_benchmarks.csv --min-results 3   # stricter: only CPUs with 3+ runs

Each matched CPU gets two specs: "Benchmark Score" (e.g. "484.1") and "Benchmark Results"
(how many benchmark runs the median is based on). Running it again replaces the old values, so
it's safe to re-run after importing new CPUs or downloading a newer CSV.

A backup (tools/partware.db.bak) is made before anything is written.
Afterwards run tools/upload_to_firestore.py so the app gets the new scores.
"""

import argparse
import csv
import json
import re
import shutil
import sqlite3
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_DB = ROOT / "app" / "src" / "main" / "assets" / "database" / "partware.db"

SCORE_KEY = "Benchmark Score"
RESULTS_KEY = "Benchmark Results"


def normalize(name):
    """Reduces CPU names from both sources to the same key.

    Blender reports what the operating system calls the CPU, e.g.
        "13th Gen Intel(R) Core(TM) i9-13900K"         -> "intel core i9-13900k"
        "Intel Core i5-9500 CPU @ 3.00GHz"              -> "intel core i5-9500"
        "AMD Ryzen 5 2600 Six-Core Processor"           -> "amd ryzen 5 2600"
        "AMD FX(tm)-8350 Eight-Core Processor"          -> "amd fx-8350"
        "AMD Athlon 3000G with Radeon Vega Graphics"    -> "amd athlon 3000g"
        "AMD A10-7860K Radeon R7, 12 Compute Cores 4C+8G" -> "amd a10-7860k"
    while our models are already short ("Intel Core i5-9500", "Intel Xeon E5-2609 V4").
    """
    name = re.sub(r"\((r|tm)\)|®|™", "", name, flags=re.I)
    name = re.sub(r"^\d+(st|nd|rd|th) Gen\s+", "", name, flags=re.I)
    name = re.split(r"\s@\s", name)[0]                       # "... @ 3.00GHz"
    name = re.sub(r"\s+(with|w/)\s.*$", "", name, flags=re.I)  # "... with Radeon Graphics"
    name = re.sub(r",.*$", "", name)                         # "..., 12 Compute Cores 4C+8G"
    name = re.sub(r"\s+(APU|Radeon)\b.*$", "", name, flags=re.I)
    name = re.sub(r"\b(\d+|Dual|Triple|Quad|Six|Eight|Ten|Twelve|Sixteen)[- ]Cores?( Processor)?\b",
                  "", name, flags=re.I)
    name = re.sub(r"\b(CPU|Processor)\b", "", name, flags=re.I)
    return re.sub(r"\s+", " ", name).strip().lower()


def read_benchmarks(csv_path, min_results):
    """{normalized name: (score, results, original name)}; skips multi-socket "2X ..." systems."""
    with open(csv_path, encoding="utf-8-sig", newline="") as file:
        rows = list(csv.DictReader(file))
    missing = {"Device Name", "Median Score", "Number of Benchmarks"} - set(rows[0] if rows else [])
    if missing:
        sys.exit(f"{csv_path.name} is missing column(s): {', '.join(sorted(missing))}")

    benchmarks = {}
    for row in rows:
        name = row["Device Name"].strip()
        if re.match(r"^\d+X\s", name):                       # "2X AMD EPYC ..." = two CPUs
            continue
        try:
            score, results = float(row["Median Score"]), int(row["Number of Benchmarks"])
        except ValueError:
            continue
        if results < min_results:
            continue
        key = normalize(name)
        # Two spellings can reduce to the same key: keep the one with more runs.
        if key not in benchmarks or results > benchmarks[key][1]:
            benchmarks[key] = (score, results, name)
    return benchmarks


def find(model, benchmarks):
    """Benchmark for a model, or None. Returns (benchmark, note)."""
    key = normalize(model)
    if key in benchmarks:
        return benchmarks[key], None
    # Intel "F" chips are the same CPU without integrated graphics: i5-10400F performs like i5-10400.
    # (K/KF vs non-K are NOT the same: different clocks, so no fallback there.)
    if re.search(r"intel .*\d(k?)f$", key):
        base = key[:-1]
        if base in benchmarks:
            return benchmarks[base], "same CPU without the 'F'"
    return None, None


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("csv", type=Path)
    parser.add_argument("--db", type=Path, default=DEFAULT_DB)
    parser.add_argument("--min-results", type=int, default=2,
                        help="ignore CPUs with fewer benchmark runs than this (default 2; single runs are often way off)")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    benchmarks = read_benchmarks(args.csv, args.min_results)
    connection = sqlite3.connect(args.db)
    cpus = connection.execute(
        "SELECT id, model, specificationsJson FROM catalog_parts WHERE category = 'CPU' ORDER BY model"
    ).fetchall()
    connection.close()

    updates, matched, unmatched = [], [], []
    for part_id, model, specs_json in cpus:
        specs = json.loads(specs_json)
        specs.pop(SCORE_KEY, None)                           # re-running replaces old values
        specs.pop(RESULTS_KEY, None)
        benchmark, note = find(model, benchmarks)
        if benchmark:
            score, results, source_name = benchmark
            specs[SCORE_KEY] = f"{score:.1f}"
            specs[RESULTS_KEY] = str(results)
            matched.append((model, score, results, source_name, note))
        else:
            unmatched.append(model)
        updates.append((json.dumps(specs), part_id))

    print(f"{len(benchmarks)} CPUs in {args.csv.name} (min {args.min_results} run(s)); "
          f"matched {len(matched)} of {len(cpus)} CPUs in the database")
    single = sum(1 for m in matched if m[2] == 1)
    if single:
        print(f"  {single} of the matches are based on a single run (less reliable)")
    if args.dry_run:
        print("\nMatches:")
        for model, score, results, source_name, note in matched:
            extra = f"  [{note}]" if note else ""
            print(f"  {model:<42} {score:>8.1f}  ({results} runs)  <- {source_name}{extra}")
        print(f"\nNo benchmark found ({len(unmatched)}):")
        for model in unmatched:
            print(f"  {model}")
        return

    backup = Path(__file__).resolve().parent / "partware.db.bak"  # not in assets, or it ships in the app
    shutil.copyfile(args.db, backup)
    print(f"Backup saved: {backup.name}")

    connection = sqlite3.connect(args.db)
    with connection:  # one transaction: all rows or none
        connection.executemany("UPDATE catalog_parts SET specificationsJson = ? WHERE id = ?", updates)
    connection.close()
    print(f"Added scores to {len(matched)} CPUs. Next: py tools/upload_to_firestore.py")


if __name__ == "__main__":
    main()
