"""Imports PC cases from CaseData.csv into partware.db (category CASE).

Run from the PartWare folder:
    py tools/import_cases.py tools/CaseData.csv --dry-run
    py tools/import_cases.py tools/CaseData.csv
    py tools/import_cases.py tools/CaseData.csv --replace     # import again

A backup (tools/partware.db.bak) is made before anything is written.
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

BRANDS = {"phanteks": "Phanteks", "raijintek": "Raijintek", "in win": "InWin", "inwin": "InWin",
          "silverstone": "SilverStone", "be quiet!": "be quiet!"}

BOARDS = ["E-ATX", "ATX", "Micro-ATX", "Mini-ITX"]          # biggest first
MONTHS = {m: i for i, m in enumerate(["Jan", "Feb", "Mar", "Apr", "May", "Jun",
                                      "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"], start=1)}

# German left in names (applied in order).
GERMAN = [
    (r"mattschwarz", "matte black"), (r"mattweiß|mattweiss", "matte white"), (r"schwarz", "black"),
    (r"weiß|weiss", "white"), (r"grüne", "green"), (r"grün", "green"), (r"getöntes", "tinted"),
    (r"\bGlas\b", "Glass"), (r"\bSerie\b", "Series"), (r"\bmit\b", "with"), (r"\binkl\.", "incl."),
    (r"\bohne\b", "without"), (r"Netzteil", "PSU"), (r"schallgedämmt", "sound-dampened"),
    (r"Acrylglas", "acrylic glass"),
]


def number(text):
    match = re.search(r"\d+(?:\.\d+)?", text or "")
    return float(match.group()) if match else None


def fans(text):
    """Fan columns were turned into dates by Excel: '6-Feb' was '2/6', 'Jan-00' was '1/0'.
    Returns (included, max)."""
    text = (text or "").strip()
    if re.fullmatch(r"\d+/\d+", text):
        included, most = (int(x) for x in text.split("/"))
    elif re.fullmatch(r"\d+-[A-Z][a-z]{2}", text):            # "6-Feb" -> 2 of 6
        day, month = text.split("-")
        included, most = MONTHS[month], int(day)
    elif re.fullmatch(r"[A-Z][a-z]{2}-\d+", text):            # "Jan-00" -> 1 of 0
        month, year = text.split("-")
        included, most = MONTHS[month], int(year)
    else:
        return 0, 0
    return included, max(included, most)


def translate(text):
    for pattern, replacement in GERMAN:
        text = re.sub(pattern, replacement, text, flags=re.I)
    return text


def color(text):
    """'black-and-white' -> 'Black/White', 'green, black' -> 'Green/Black'."""
    words = [w for w in re.split(r"[\s,/]+|-and-", (text or "").lower()) if w and w != "and"]
    return "/".join(w.capitalize() for w in words)


def case_type(name):
    checks = [(r"big-?tower|full-?tower", "Full Tower"), (r"midi-?tower|mid-?tower|midi tower", "Mid Tower"),
              (r"mini-?tower|micro-?tower", "Mini Tower"), (r"\bcube\b", "Cube"),
              (r"\bhtpc\b|\bdesktop\b", "Desktop / HTPC"), (r"benchtable|test ?bench|open", "Open Frame")]
    for pattern, kind in checks:
        if re.search(pattern, name, re.I):
            return kind
    return ""


def model_name(name, brand):
    name = translate(name)
    name = name.replace("—", "-")
    name = re.sub(r"^Be quiet!", "be quiet!", name)
    name = re.sub(r"Midi-?Tower|Midi Tower|Mdi-Tower", "Mid-Tower", name, flags=re.I)
    name = re.sub(r"Big-?Tower", "Full-Tower", name, flags=re.I)
    # Included PSU goes into the specs: "incl. 350 Watt PSU", "with PSU 750 Watt", "incl. VX PLUS 500W PSU"
    name = re.sub(r",?\s*(incl\.|with)\s+([\w ]*?\d+\s?(W|Watt)\b( PSU)?|PSU\s+\d+\s?(W|Watt))", "", name, flags=re.I)
    name = re.sub(r",\s*\d{3,4}\s?(W|Watt)\s+PSU\b", "", name, flags=re.I)   # ", 450 Watt PSU"
    name = re.sub(r"(\S)- ", r"\1 - ", name)                                  # "Mini-ITX- black" -> "Mini-ITX - black"
    name = re.sub(r"\s+,", ",", name)
    name = re.sub(r"\s{2,}", " ", name).strip(" ,-")
    if not name.lower().startswith(brand.lower()):
        name = f"{brand} {name}"
    return name


def included_psu(name):
    match = (re.search(r"(incl\.|inkl\.|mit|with)[^-]*?(\d{3,4})\s?(W|Watt)\b", name, re.I)
             or re.search(r"()(\d{3,4})\s?(W|Watt)\s+PSU\b", name, re.I))
    return f"{match.group(2)} W" if match else ""


def psu_support(text):
    found = []
    for part in re.split(r",\s*", text or ""):
        part = part.strip()
        if part.upper().startswith("SYNCRO"):
            part = "Proprietary (included)"
        if part and part.lower() != "sonstige" and part not in found:
            found.append(part)
    order = ["ATX", "SFX", "SFX-L", "Proprietary (included)"]
    return ", ".join(sorted(found, key=lambda p: order.index(p) if p in order else 99))


def to_part(row):
    producer = row["Producer"].strip()
    brand = BRANDS.get(producer.lower(), producer)
    name = row["Name"].strip()
    mpn = row["MPN"].strip()
    if "E+" in mpn:                      # an EAN in scientific notation, not a real MPN
        mpn = ""

    biggest = row["Motherboard"].strip()
    supported = BOARDS[BOARDS.index(biggest):] if biggest in BOARDS else []

    specs = {}
    if mpn:
        specs["MPN"] = mpn
    kind = case_type(name)
    if kind:
        specs["Type"] = kind
    if biggest:
        specs["Max Motherboard"] = biggest
        specs["Motherboard Support"] = ", ".join(supported)
    if psu_support(row["Power Supply"]):
        specs["PSU Support"] = psu_support(row["Power Supply"])
    if included_psu(translate(name)):
        specs["PSU Included"] = included_psu(translate(name))
    specs["Max GPU Length"] = row["Supported GPU Length"].strip()
    specs["Max CPU Cooler Height"] = row["Supported CPU Cooler Height"].strip()

    radiators = []
    for size in ("360", "280", "240", "140", "120"):
        value = row[f"{size}mm Radiator Support"].strip()
        if value and value != "0":
            radiators.append(f"{size} mm")
    if radiators:
        specs["Radiator Support"] = ", ".join(radiators)
    elif all(not row[f"{s}mm Radiator Support"].strip() for s in ("360", "280", "240", "140", "120")):
        pass                              # unknown in the source -> leave out
    else:
        specs["Radiator Support"] = "None"

    included, supported_fans = [], []
    for size in ("120", "140", "200", "80"):
        have, most = fans(row[f"{size}mm Fans"])
        if have:
            included.append(f"{have}× {size} mm")
        if most:
            supported_fans.append(f"{most}× {size} mm")
    specs["Fans Included"] = ", ".join(included) or "None"
    if supported_fans:
        specs["Fan Support"] = ", ".join(supported_fans)

    specs['2.5" Bays'] = row['Disk 2.5"'].strip() or "0"
    specs['3.5" Bays'] = row['Disk 3.5"'].strip() or "0"
    if (number(row['Disk 2.5"/3.5"']) or 0) > 0:
        specs['2.5"/3.5" Bays'] = row['Disk 2.5"/3.5"'].strip()

    w, d, h = (number(row[k]) for k in ("Width", "Depth", "Height"))
    if w and d and h:
        specs["Dimensions (W×D×H)"] = f"{w:g} × {d:g} × {h:g} mm"
    if color(row["Primary Color(s)"]):
        specs["Color"] = color(row["Primary Color(s)"])
    for column, label in (("Window", "Window"), ("Dust Filter", "Dust Filter"),
                          ("Cable Management", "Cable Management"), ("Noise Isolation", "Noise Isolation")):
        specs[label] = "Yes" if row[column].strip().upper() == "TRUE" else "No"
    # EAN/UPC skipped: stored as 4.71847E+12 (Excel rounded them), so they're wrong.
    return brand, model_name(name, brand), mpn, specs


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("csv", type=Path)
    parser.add_argument("--db", type=Path, default=DEFAULT_DB)
    parser.add_argument("--replace", action="store_true", help="delete existing cases first")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    with open(args.csv, encoding="utf-8-sig", newline="") as file:
        rows = [row for row in csv.DictReader(file) if (row.get("Name") or "").strip()]

    seen, parts = set(), []
    for row in rows:
        brand, model, mpn, specs = to_part(row)
        key = mpn.upper() or model.lower()
        if key in seen:                   # e.g. InWin 925 is listed twice
            continue
        seen.add(key)
        parts.append({"id": f"case-{len(parts) + 1}", "category": "CASE", "brand": brand, "model": model,
                      "priceCents": None, "mpn": mpn or None, "socket": None, "memoryType": None, "specs": specs})

    names = {}
    for part in parts:
        names.setdefault(part["model"].lower(), []).append(part)
    for same in names.values():
        if len(same) > 1:
            for part in same:
                part["model"] += f" ({part['mpn'] or part['id']})"
    for part in parts:
        part["specificationsJson"] = json.dumps(part.pop("specs"), ensure_ascii=False)

    print(f"{len(rows)} rows -> {len(parts)} cases")
    if args.dry_run:
        for part in parts[:2]:
            print(json.dumps(part, indent=2, ensure_ascii=False))
        return

    connection = sqlite3.connect(args.db)
    existing = connection.execute("SELECT COUNT(*) FROM catalog_parts WHERE category = 'CASE'").fetchone()[0]
    connection.close()
    if existing and not args.replace:
        sys.exit(f"The database already has {existing} cases. Use --replace to import them again.")

    backup = Path(__file__).resolve().parent / "partware.db.bak"  # not in assets, or it ships in the app
    shutil.copyfile(args.db, backup)
    print(f"Backup saved: {backup.name}")

    connection = sqlite3.connect(args.db)
    with connection:  # one transaction: all rows or none
        connection.execute("DELETE FROM catalog_parts WHERE category = 'CASE'")
        connection.executemany(
            "INSERT INTO catalog_parts (id, category, brand, model, priceCents, mpn, socket, memoryType, specificationsJson) "
            "VALUES (:id, :category, :brand, :model, :priceCents, :mpn, :socket, :memoryType, :specificationsJson)",
            parts,
        )
    connection.close()
    print(f"Imported {len(parts)} cases. Next: py tools/upload_to_firestore.py")


if __name__ == "__main__":
    main()