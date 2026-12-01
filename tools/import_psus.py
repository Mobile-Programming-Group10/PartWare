"""Imports power supplies from PSUData.csv into partware.db (category PSU).

Run from the PartWare folder:
    py tools/import_psus.py tools/PSUData.csv --dry-run
    py tools/import_psus.py tools/PSUData.csv
    py tools/import_psus.py tools/PSUData.csv --replace     # import again

Skips parts that don't go inside a normal PC (external adapters, DC-DC boards,
redundant server units). A backup (tools/partware.db.bak) is made before writing.
Afterwards run tools/upload_to_firestore.py so the app gets the new parts.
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

BRANDS = {"in win": "InWin", "inwin": "InWin", "phanteks": "Phanteks", "silverstone": "SilverStone"}

# Not a PC power supply you'd put in a build.
SKIP_SIZES = {"", "external", "extern, sonstige"}
SKIP_NAMES = re.compile(r"adapter|wandlerplatine|externes|redundant|2x\s*\d+\s*watt|\b2HE\b|ST-NANO", re.I)

FORM_FACTORS = {
    "ATX": "ATX", "ATX PS/2": "ATX", "SFX": "SFX", "SFX-L": "SFX-L", "TFX": "TFX",
    "ITX": "ITX", "Flex-ATX": "Flex-ATX",
    "ATX, SFX": "SFX", "ATX, SFX-L": "SFX-L",          # small units that ship with an ATX bracket
    "redundant": "ATX",                                 # a few normal ATX units are mislabeled "redundant"
}


def efficiency(text):
    """'80 Plus Gold' / '80 PLUS Gold' -> '80 PLUS Gold'; '80 Plus' -> '80 PLUS'."""
    match = re.search(r"80\s*plus\s*(white|bronze|silver|gold|platinum|titanium)?", text or "", re.I)
    if not match:
        return ""
    level = (match.group(1) or "").capitalize()
    return f"80 PLUS {level}".strip()


def modular(name):
    if re.search(r"semi[- ]?modular|teilmodular", name, re.I):
        return "Semi-modular"
    if re.search(r"full[y]?[- ]?modular|vollmodular", name, re.I):
        return "Fully modular"
    if re.search(r"\bnon[- ]?modular\b", name, re.I):
        return "Non-modular"
    if re.search(r"\bmodular\b", name, re.I):
        return "Modular"
    return ""


def model_name(name, brand, watts):
    """'Seasonic Core GM 80 Plus Gold, semi-modular' -> 'Seasonic Core GM 650 W'."""
    name = re.sub(r"^InWin\b", "InWin", name, flags=re.I)
    name = re.sub(r"\b80\s*plus(\s*(white|bronze|silver|gold|platinum|titanium))?\b", "", name, flags=re.I)
    name = re.sub(r"\b(semi|full[y]?|non)?[- ]?modular\b|\b(voll|teil)modular\b", "", name, flags=re.I)
    name = re.sub(r"\bnetzteil\b", "", name, flags=re.I)                 # German for "power supply"
    name = re.sub(r"&?\s*Cybenetics\s+\w+", "", name, flags=re.I)
    name = re.sub(r"\b(\d\.)?\d{2,4}\s?(W|Watt)\b", "", name, flags=re.I)  # "750W", "1.100 Watt" (German 1,100)
    name = re.sub(r"\s*[,-]\s*(?=[,-]|$)", "", name)                     # leftover separators
    name = re.sub(r"\s+,", ",", name)
    name = re.sub(r"\s{2,}", " ", name).strip(" ,-")
    if not name.lower().startswith(brand.lower()):
        name = f"{brand} {name}"
    return f"{name} {watts} W"


def to_part(row):
    brand = BRANDS.get(row["Producer"].strip().lower(), row["Producer"].strip())
    watts = int(float(re.sub(r"[^\d.]", "", row["Watt"])))
    size = row["Size"].strip()
    name = row["Name"].strip()

    specs = {"MPN": row["MPN"].strip(), "Wattage": f"{watts} W"}
    if size not in ("sonstige", "misc"):                # "other" in the source -> unknown, leave it out
        specs["Form Factor"] = FORM_FACTORS.get(size, size)
    if size in ("ATX, SFX", "ATX, SFX-L"):
        specs["ATX Bracket"] = "Included"
    rating = efficiency(row["Efficiency Rating"]) or efficiency(name)
    if rating:
        specs["Efficiency"] = rating
    kind = modular(name)
    if kind:
        specs["Modular"] = kind
    # EAN/UPC skipped: stored as 4.71117E+12 (Excel rounded them), so they're wrong.
    return brand, model_name(name, brand, watts), specs


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("csv", type=Path)
    parser.add_argument("--db", type=Path, default=DEFAULT_DB)
    parser.add_argument("--replace", action="store_true", help="delete existing PSUs first")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    with open(args.csv, encoding="utf-8-sig", newline="") as file:
        rows = [row for row in csv.DictReader(file) if (row.get("Name") or "").strip()]

    skipped, seen, parts = [], set(), []
    for row in rows:
        if row["Size"].strip().lower() in SKIP_SIZES or SKIP_NAMES.search(row["Name"]):
            skipped.append(row["Name"].strip())
            continue
        brand, model, specs = to_part(row)
        if specs["MPN"].upper() in seen:
            continue
        seen.add(specs["MPN"].upper())
        parts.append({
            "id": f"psu-{len(parts) + 1}", "category": "PSU", "brand": brand, "model": model,
            "priceCents": None, "mpn": specs["MPN"] or None, "socket": None, "memoryType": None,
            "specs": specs,
        })

    # Same name twice (e.g. two "Super Flower Leadex 650 W" versions): add the MPN.
    names = {}
    for part in parts:
        names.setdefault(part["model"].lower(), []).append(part)
    for same in names.values():
        if len(same) > 1:
            for part in same:
                part["model"] += f" ({part['specs']['MPN']})"
    for part in parts:
        part["specificationsJson"] = json.dumps(part.pop("specs"), ensure_ascii=False)

    print(f"{len(rows)} rows -> {len(parts)} PSUs ({len(skipped)} skipped: external/redundant/adapters)")
    if args.dry_run:
        for part in parts[:3]:
            print(json.dumps(part, indent=2, ensure_ascii=False))
        print("Skipped:", "; ".join(skipped))
        return

    connection = sqlite3.connect(args.db)
    existing = connection.execute("SELECT COUNT(*) FROM catalog_parts WHERE category = 'PSU'").fetchone()[0]
    connection.close()
    if existing and not args.replace:
        sys.exit(f"The database already has {existing} PSUs. Use --replace to import them again.")

    backup = Path(__file__).resolve().parent / "partware.db.bak"  # not in assets, or it ships in the app
    shutil.copyfile(args.db, backup)
    print(f"Backup saved: {backup.name}")

    connection = sqlite3.connect(args.db)
    with connection:  # one transaction: all rows or none
        connection.execute("DELETE FROM catalog_parts WHERE category = 'PSU'")
        connection.executemany(
            "INSERT INTO catalog_parts (id, category, brand, model, priceCents, mpn, socket, memoryType, specificationsJson) "
            "VALUES (:id, :category, :brand, :model, :priceCents, :mpn, :socket, :memoryType, :specificationsJson)",
            parts,
        )
    connection.close()
    print(f"Imported {len(parts)} PSUs. Next: py tools/upload_to_firestore.py")


if __name__ == "__main__":
    main()