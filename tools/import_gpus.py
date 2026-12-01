"""Imports GPUs from GPUData.csv into partware.db (table catalog_parts).

Run from the PartWare folder:
    py tools/import_gpus.py tools/GPUData.csv --dry-run    # show what would be imported
    py tools/import_gpus.py tools/GPUData.csv              # import (only if no GPUs yet)
    py tools/import_gpus.py tools/GPUData.csv --replace    # delete existing GPUs, import again

A backup of the database (tools/partware.db.bak) is made before anything is written.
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

# One spelling per brand (the CSV has e.g. both "SAPPHIRE" and "Sapphire").
BRANDS = {
    "asus": "ASUS", "gigabyte": "Gigabyte", "msi": "MSI", "evga": "EVGA", "inno3d": "INNO3D",
    "zotac": "ZOTAC", "sapphire": "Sapphire", "palit": "Palit", "pny": "PNY", "gainward": "Gainward",
    "xfx": "XFX", "powercolor": "PowerColor", "asrock": "ASRock", "kfa2": "KFA2", "club 3d": "Club 3D",
    "intel": "Intel", "galax": "Galax", "his": "HIS", "sparkle": "Sparkle",
}


def number(text):
    """'2044 MHz' -> 2044.0, 'MHz' or '' -> None."""
    match = re.search(r"\d+(?:\.\d+)?", text or "")
    return float(match.group()) if match else None


def clean(text):
    return (text or "").strip()


def price_cents(text):
    """'$499.61 USD' -> 49961, '' -> None."""
    match = re.search(r"\$\s*([\d,]+(?:\.\d{1,2})?)", text or "")
    return round(float(match.group(1).replace(",", "")) * 100) if match else None


def to_part(row, index):
    brand = BRANDS.get(clean(row["Producer"]).lower(), clean(row["Producer"]))
    name = clean(row["Name"])
    # The app's models include the brand ("AMD Ryzen 5 5600X"), so do the same here.
    model = name if name.lower().startswith(brand.lower()) else f"{brand} {name}"
    mpn = clean(row["MPN"])

    specs = {"MPN": mpn}
    specs["VRAM"] = clean(row["Vram"])
    if number(row["Boost Clock"]):                      # 170 rows say just "MHz"
        specs["Boost Clock"] = clean(row["Boost Clock"])
    memory_clock = number(row["Memory Clock"])
    if memory_clock and memory_clock >= 100:            # drop empty and bogus "4 MHz"
        specs["Memory Clock"] = clean(row["Memory Clock"])
    specs["Length"] = clean(row["Length"])
    if clean(row["Slots"]):
        specs["Slots"] = clean(row["Slots"])
    specs["TDP"] = clean(row["TDP"])
    specs["8-Pin Connectors"] = clean(row["8-Pin Connectors"])
    specs["6-Pin Connectors"] = clean(row["6-Pin Connectors"])

    # Video outputs: when every port is 0 the source simply didn't know -> leave them out.
    vga = clean(row["VGA"])
    ports = {
        "HDMI": clean(row["HDMI"]),
        "DisplayPort": clean(row["DisplayPort"]),
        "DVI": clean(row["DVI"]),
        "VGA": vga if vga.isdigit() else "",            # 177 rows have "MPN" here
    }
    if any(v not in ("", "0") for v in ports.values()):
        specs.update({k: v for k, v in ports.items() if v != ""})

    # EAN/UPC are skipped: the CSV stores them as 4.71933E+12 (Excel rounded them), so they're wrong.
    return {
        "id": f"gpu-{index}",
        "category": "GPU",
        "brand": brand,
        "model": model,
        "priceCents": price_cents(row["Price"]),
        "mpn": mpn or None,
        "socket": None,
        "memoryType": None,
        "specificationsJson": json.dumps(specs),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("csv", type=Path)
    parser.add_argument("--db", type=Path, default=DEFAULT_DB)
    parser.add_argument("--replace", action="store_true", help="delete existing GPUs first")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    with open(args.csv, encoding="utf-8-sig", newline="") as file:
        rows = list(csv.DictReader(file))

    # Same MPN twice = same card; keep the first one.
    seen, parts = set(), []
    for row in rows:
        mpn = clean(row["MPN"]).upper()
        if mpn and mpn in seen:
            continue
        seen.add(mpn)
        parts.append(to_part(row, len(parts) + 1))

    print(f"{len(rows)} rows in {args.csv.name} -> {len(parts)} GPUs "
          f"({sum(p['priceCents'] is not None for p in parts)} with a price)")
    if args.dry_run:
        for part in parts[:3]:
            print(json.dumps(part, indent=2))
        return

    connection = sqlite3.connect(args.db)
    existing = connection.execute("SELECT COUNT(*) FROM catalog_parts WHERE category = 'GPU'").fetchone()[0]
    if existing and not args.replace:
        sys.exit(f"The database already has {existing} GPUs. Use --replace to import them again.")

    backup = Path(__file__).resolve().parent / "partware.db.bak"  # not in assets, or it ships in the app
    connection.close()
    shutil.copyfile(args.db, backup)
    print(f"Backup saved: {backup.name}")

    connection = sqlite3.connect(args.db)
    with connection:  # one transaction: all rows or none
        connection.execute("DELETE FROM catalog_parts WHERE category = 'GPU'")
        connection.executemany(
            "INSERT INTO catalog_parts (id, category, brand, model, priceCents, mpn, socket, memoryType, specificationsJson) "
            "VALUES (:id, :category, :brand, :model, :priceCents, :mpn, :socket, :memoryType, :specificationsJson)",
            parts,
        )
    connection.close()
    print(f"Imported {len(parts)} GPUs. Next: py tools/upload_to_firestore.py")


if __name__ == "__main__":
    main()