"""Imports CPU coolers from CPUCoolerData.csv into partware.db (category CPU_COOLER).

Run from the PartWare folder:
    py tools/import_coolers.py tools/CPUCoolerData.csv --dry-run
    py tools/import_coolers.py tools/CPUCoolerData.csv
    py tools/import_coolers.py tools/CPUCoolerData.csv --replace     # import again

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

BRANDS = {
    "arctic": "Arctic", "arctic cooling": "Arctic", "scythe": "Scythe", "phanteks": "Phanteks",
    "phanteks company": "Phanteks", "zalman tech co., ltd": "Zalman", "evercool thermal corp. ltd": "Evercool",
    "titan technology limited": "Titan", "thermalright": "Thermalright", "deepcool": "DeepCool",
    "raijintek": "Raijintek", "sapphire": "Sapphire", "silverstone": "SilverStone", "masscool": "Masscool",
}

GERMAN = [
    (r"Komplett Wasserkühlung", "AIO Liquid Cooler"), (r"Wasserkühlung", "Liquid Cooler"),
    (r"Processor Kühler|Prozessor ?Kühler|Prozessorkühler", "CPU Cooler"), (r"Kühler", "Cooler"),
    (r"weiße", "white"), (r"grüne", "green"), (r"Multisockel", "Multi-Socket"),
    (r"\bmit Kugellager\b", "with ball bearing"), (r"\bmit\b", "with"), (r"\bfür\b", "for"),
    (r"\baktiv\b", "active"), (r"\bpassiv\b", "passive"), (r"\bSockel\b", "Socket"),
    (r"\bschwarz\b", "black"), (r"\bweiß\b|\bweiss\b", "white"), (r"´´", '"'),
]

# Socket names as the rest of the database writes them. Anything else in the column is junk
# left from badly split lists ("011", "115", "1"...) and is dropped.
SOCKET_FIXES = {
    "2011-v3": "2011-V3", "2011-3": "2011-V3", "2011-0": "2011-V3", "str4": "TR4", "tr4": "TR4",
    "strx4": "sTRX4", "trx40": "sTRX4", "swrx": "sWRX8", "swrx8": "sWRX8", "sockel a": "A",
    "sockel 370": "370", "am2(+)": "AM2, AM2+", "am3(+)": "AM3, AM3+", "fm2(+)": "FM2, FM2+",
    "115x": "1150, 1151, 1155, 1156",
}
VALID_SOCKETS = [  # display order: newest Intel, older Intel, then AMD
    "1851", "1700", "1200", "1151", "1150", "1155", "1156", "1366", "2066", "2011-V3", "2011",
    "1356", "1152", "1154", "3647", "4189", "4677", "775", "478", "370",
    "AM5", "AM4", "AM3+", "AM3", "AM2+", "AM2", "AM1", "FM2+", "FM2", "FM1",
    "TR4", "sTRX4", "sWRX8", "SP3", "G34", "C32", "940", "939", "754", "K8", "A",
]


def translate(text):
    for pattern, replacement in GERMAN:
        text = re.sub(pattern, replacement, text, flags=re.I)
    return text


def number(text):
    match = re.search(r"\d+(?:[.,]\d+)?", text or "")
    return float(match.group().replace(",", ".")) if match else None   # "163,5 mm" -> 163.5


def sockets(text):
    found = set()
    for token in re.split(r"\s*,\s*", text or ""):
        token = token.strip()
        for fixed in re.split(r",\s*", SOCKET_FIXES.get(token.lower(), token)):
            match = next((s for s in VALID_SOCKETS if s.lower() == fixed.lower()), None)
            if match:
                found.add(match)
    return [s for s in VALID_SOCKETS if s in found]


def model_name(name, brand, radiator=""):
    name = translate(name)
    name = re.sub(r"\bProcessor\b(?! cooler)", "", name, flags=re.I)   # "Liquid Freezer II Processor"
    name = re.sub(r"-\s+-", " -", name)                                  # "Low-Profile- - 140mm"
    name = re.sub(r"\s+,", ",", name)
    name = re.sub(r"\s{2,}", " ", name).strip(" ,-")
    if not name.lower().startswith(brand.lower()) and not name.lower().startswith(brand.split()[0].lower()):
        name = f"{brand} {name}"
    if radiator and radiator.split()[0] not in name:                    # "Arctic Liquid Freezer II" -> "... 280 mm"
        name = f"{name} {radiator}"
    return name


LIQUID = re.compile(r"liquid|\bloop\b|\baio\b|\blc\b|kraken|water|wasser|floe|cooling system|radiator"
                    r"|-\s*(240|280|360|420)\s?mm\b", re.I)                # "Cryorig A40 - 240 mm"
NOT_LIQUID = re.compile(r"prosiphon", re.I)                               # IceGiant: thermosiphon tower


def to_part(row):
    producer = row["Producer"].strip()
    brand = BRANDS.get(producer.lower(), producer)
    name = row["Name"].strip()
    height = number(row["Height"]) or 0
    fan_counts = {size: int(row[f"{size}mm Fans"] or 0) for size in ("80", "92", "120", "140", "200")}
    liquid = ((height == 0 and sum(fan_counts.values()) > 0) or bool(LIQUID.search(name))) \
             and not NOT_LIQUID.search(name)

    specs = {"MPN": row["MPN"].strip(), "Type": "Liquid (AIO)" if liquid else "Air"}
    supported = sockets(row["Supported Sockets"])
    if supported:
        specs["Supported Sockets"] = ", ".join(supported)
    if not liquid and height > 0:
        specs["Height"] = f"{height:g} mm"
    if liquid:
        # An AIO's radiator is as long as its fans side by side: 2× 120 mm -> 240 mm.
        for size in ("120", "140"):
            if fan_counts[size]:
                specs["Radiator Size"] = f"{fan_counts[size] * int(size)} mm"
                break
        match = re.search(r"\b(120|140|240|280|360|420)\s?mm\b", name)
        if "Radiator Size" not in specs and match:                  # "Cryorig A40 - 240 mm"
            specs["Radiator Size"] = f"{match.group(1)} mm"
    fans = [f"{count}× {size} mm" for size, count in fan_counts.items() if count]
    if fans:
        specs["Fans"] = ", ".join(fans)
    if number(row["TDP"]):
        specs["Max TDP"] = f"{number(row['TDP']):g} W"
    if row["Additional Fan Support"].strip().upper() == "TRUE":
        specs["Extra Fan Support"] = "Yes"
    # EAN/UPC skipped: stored as 4.71068E+12 (Excel rounded them), so they're wrong.
    return brand, model_name(name, brand, specs.get("Radiator Size", "")), specs


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("csv", type=Path)
    parser.add_argument("--db", type=Path, default=DEFAULT_DB)
    parser.add_argument("--replace", action="store_true", help="delete existing coolers first")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    with open(args.csv, encoding="utf-8-sig", newline="") as file:
        rows = [row for row in csv.DictReader(file) if (row.get("Name") or "").strip()]

    seen, parts = set(), []
    for row in rows:
        brand, model, specs = to_part(row)
        key = specs["MPN"].upper() or model.lower()
        if key in seen:                   # same cooler listed twice (e.g. Noctua NH-L9i)
            continue
        seen.add(key)
        parts.append({"id": f"cpu_cooler-{len(parts) + 1}", "category": "CPU_COOLER", "brand": brand,
                      "model": model, "priceCents": None, "mpn": specs["MPN"] or None,
                      "socket": None, "memoryType": None, "specs": specs})

    names = {}
    for part in parts:
        names.setdefault(part["model"].lower(), []).append(part)
    for same in names.values():
        if len(same) > 1:
            for part in same:
                part["model"] += f" ({part['mpn'] or part['id']})"
    for part in parts:
        part["specificationsJson"] = json.dumps(part.pop("specs"), ensure_ascii=False)

    types = {}
    for part in parts:
        kind = json.loads(part["specificationsJson"])["Type"]
        types[kind] = types.get(kind, 0) + 1
    print(f"{len(rows)} rows -> {len(parts)} coolers {types}")
    if args.dry_run:
        for part in parts[:2]:
            print(json.dumps(part, indent=2, ensure_ascii=False))
        return

    connection = sqlite3.connect(args.db)
    existing = connection.execute("SELECT COUNT(*) FROM catalog_parts WHERE category = 'CPU_COOLER'").fetchone()[0]
    connection.close()
    if existing and not args.replace:
        sys.exit(f"The database already has {existing} coolers. Use --replace to import them again.")

    backup = Path(__file__).resolve().parent / "partware.db.bak"  # not in assets, or it ships in the app
    shutil.copyfile(args.db, backup)
    print(f"Backup saved: {backup.name}")

    connection = sqlite3.connect(args.db)
    with connection:  # one transaction: all rows or none
        connection.execute("DELETE FROM catalog_parts WHERE category = 'CPU_COOLER'")
        connection.executemany(
            "INSERT INTO catalog_parts (id, category, brand, model, priceCents, mpn, socket, memoryType, specificationsJson) "
            "VALUES (:id, :category, :brand, :model, :priceCents, :mpn, :socket, :memoryType, :specificationsJson)",
            parts,
        )
    connection.close()
    print(f"Imported {len(parts)} coolers. Next: py tools/upload_to_firestore.py")


if __name__ == "__main__":
    main()