"""Import gear.casa's CC BY 4.0 gaming index and match it to catalog products.

This is a derived 1080p raster-performance estimate (RTX 4060 = 100), not
PassMark, measured FPS, or the CPU Blender benchmark. RX 580 8GB is the floor.
Run with --dry-run to preview. Without it, writes a backed-up SQLite update,
a bundled lookup used with BOTH cloud/local catalogs, and a match report.
Does not upload anything to Firebase or call price APIs.
"""

import argparse
import csv
import hashlib
import io
import json
import math
import re
import sqlite3
from contextlib import closing
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCE = "gear.casa"
SOURCE_URL = "https://gear.casa/gpu/performance"
LICENSE_URL = "https://creativecommons.org/licenses/by/4.0/"
METRIC = "Derived 1080p raster index (RTX 4060 = 100)"
BASELINE = "RX 580 8GB"
LABELS = {
    "GPU Performance Index", "GPU Performance Model", "GPU Performance Metric",
    "GPU Performance Source", "GPU Performance URL", "GPU Performance License",
    "GPU Minimum Performance Index",
}


def product_key(model, vram):
    """Fingerprint the name and VRAM; never rely on a potentially reused part ID."""
    clean = lambda value: re.sub(r"[^a-z0-9]", "", value.lower())
    return clean(model) + "|" + clean(vram)


def family(name):
    """Extract silicon family while preserving performance-changing suffixes."""
    text = name.upper().replace("-", " ")
    if re.search(r"\b(MOBILE|LAPTOP|MAX\s*Q)\b|\b\d{3,4}M\b", text):
        return None
    # 2048SP and OEM cards must not inherit the standard RX 580 reference.
    if re.search(r"\b(2048\s*SP|OEM)\b", text):
        return None
    patterns = [
        r"\b(RTX|GTX|GT)\s*(\d{3,4})(?!\d)(?:\s*(TI\s*SUPER\b|SUPER\b|TI\b|D\b))?",
        r"\b(RX)\s*(\d{3,4})(?!\d)(?:\s*(XTX\b|XT\b|GRE\b))?",
        r"\b(ARC)\s*([AB]\d{3})\b",
    ]
    found = []
    for pattern in patterns:
        for match in re.finditer(pattern, text):
            # Don't turn an unrecognized suffix (580X, 3060M, etc.) into the base GPU.
            if match.end() < len(text) and text[match.end()].isalpha():
                continue
            found.append(" ".join(" ".join(x for x in match.groups() if x).split()))
    return found[0] if len(set(found)) == 1 else None


def memory_gb(text):
    """Read explicit memory capacity only; missing values are not guessed."""
    match = re.search(r"(\d+(?:\.\d+)?)\s*G(?:B|O)?\b", text, re.I)
    return float(match[1]) if match else None


def read_references(path):
    """Read the publisher's CSV, validating scores and distinguishing VRAM variants."""
    raw = path.read_bytes()
    lines = [line for line in raw.decode("utf-8-sig").splitlines()
             if line.strip() and not line.startswith("#")]
    reader = csv.DictReader(io.StringIO("\n".join(lines)))
    required = {"card", "slug", "score1080p", "page", "sources"}
    if not required.issubset(reader.fieldnames or []):
        raise ValueError("Expected gear.casa performance.csv columns")
    references = []
    for row in reader:
        score = float(row["score1080p"])
        if not math.isfinite(score) or score <= 0:
            raise ValueError(f"Invalid score for {row['card']}")
        references.append({
            "name": row["card"], "slug": row["slug"], "score": score,
            "family": family(row["card"]), "memoryGB": memory_gb(row["card"]),
            "page": row["page"], "reviewSources": row["sources"].split(),
            "confidence": row.get("confidence", ""),
        })
    baselines = [r for r in references if r["name"] == BASELINE]
    if len(baselines) != 1 or baselines[0]["memoryGB"] != 8:
        raise ValueError("Exactly one RX 580 8GB baseline is required")
    return references, baselines[0], hashlib.sha256(raw).hexdigest()


def find_reference(model, vram, references):
    """Use exact family and capacity; uncertain matches never receive a guessed score."""
    name = family(model)
    if name is None:
        return None
    candidates = [r for r in references if r["family"] == name]
    capacity = memory_gb(vram)
    candidates = [r for r in candidates if r["memoryGB"] is None
                  or (capacity is not None and r["memoryGB"] == capacity)]
    return candidates[0] if len(candidates) == 1 else None


def prepare(db_path, references, baseline):
    """Produce atomic database updates and an auditable decision for every GPU."""
    with closing(sqlite3.connect(db_path.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        rows = db.execute("SELECT id, model, specificationsJson FROM catalog_parts "
                          "WHERE category = 'GPU' ORDER BY model").fetchall()
    updates, products, report = [], {}, []
    for part_id, model, raw in rows:
        specs = json.loads(raw)
        vram = str(specs.get("VRAM", ""))
        reference = find_reference(model, vram, references)
        for key in LABELS:
            specs.pop(key, None)
        # Policy: no matching score is treated as below minimum, not as proven slow.
        decision = "below minimum"
        reason = "No matching index; excluded by policy"
        if reference:
            score = reference["score"]
            specs.update({
                "GPU Performance Index": str(score),
                "GPU Performance Model": reference["name"],
                "GPU Performance Metric": METRIC,
                "GPU Performance Source": SOURCE,
                "GPU Performance URL": SOURCE_URL,
                "GPU Performance License": "CC BY 4.0",
                "GPU Minimum Performance Index": str(baseline["score"]),
            })
            key = product_key(model, vram)
            if key in products and products[key] != reference["slug"]:
                raise ValueError(f"Conflicting mapping: {model} / {vram}")
            products[key] = reference["slug"]
            decision = "included" if score >= baseline["score"] else "below minimum"
            reason = "Index meets minimum" if decision == "included" else "Index below minimum"
        updates.append((json.dumps(specs, ensure_ascii=False), part_id))
        report.append({"id": part_id, "model": model, "vram": vram,
                       "reference": reference["name"] if reference else "",
                       "score": reference["score"] if reference else "", "decision": decision,
                       "reason": reason})
    return updates, products, report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv", type=Path, nargs="?", default=ROOT / "tools/gpu_performance_index.csv")
    parser.add_argument("--db", type=Path, default=ROOT / "app/src/main/assets/database/partware.db")
    parser.add_argument("--asset", type=Path, default=ROOT / "app/src/main/assets/catalog/gpu_performance.json")
    parser.add_argument("--report", type=Path, default=ROOT / "tools/gpu_performance_matches.csv")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--report-only", action="store_true",
                        help="refresh the decision report without changing the database or bundled lookup")
    args = parser.parse_args()
    references, baseline, digest = read_references(args.csv)
    updates, products, report = prepare(args.db, references, baseline)
    counts = {status: sum(r["decision"] == status for r in report)
              for status in ("included", "below minimum")}
    print(f"Baseline: {BASELINE}, {baseline['score']:g}. Products: {len(report)}. {counts}")
    if args.dry_run:
        return
    if args.report_only:
        with args.report.open("w", newline="", encoding="utf-8") as file:
            writer = csv.DictWriter(file, fieldnames=list(report[0]))
            writer.writeheader()
            writer.writerows(report)
        print("Updated report only; database, lookup and Firebase were not changed.")
        return
    # SQLite's backup API also captures a consistent snapshot if a WAL is present.
    backup = ROOT / "tools/partware.before-gpu-performance.db.bak"
    with closing(sqlite3.connect(args.db)) as db, closing(sqlite3.connect(backup)) as saved:
        db.backup(saved)
    with closing(sqlite3.connect(args.db)) as db:
        with db:
            db.executemany("UPDATE catalog_parts SET specificationsJson = ? WHERE id = ?", updates)
    payload = {
        "schemaVersion": 1, "source": SOURCE, "sourceUrl": SOURCE_URL,
        "license": "CC BY 4.0", "licenseUrl": LICENSE_URL,
        "metric": METRIC, "sourceSha256": digest,
        "baseline": {"name": BASELINE, "score": baseline["score"]},
        "references": {r["slug"]: r for r in references}, "products": products,
    }
    args.asset.parent.mkdir(parents=True, exist_ok=True)
    args.asset.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    with args.report.open("w", newline="", encoding="utf-8") as file:
        writer = csv.DictWriter(file, fieldnames=list(report[0]))
        writer.writeheader()
        writer.writerows(report)
    print("Updated local DB, bundled lookup and match report. Firebase was not changed.")


if __name__ == "__main__":
    main()
