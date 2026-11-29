"""Imports HDDs and SSDs from HDDData.csv and SSDData.csv into partware.db (category STORAGE).

Run from the PartWare folder:
    py tools/import_storage.py tools/HDDData.csv tools/SSDData.csv --dry-run
    py tools/import_storage.py tools/HDDData.csv tools/SSDData.csv
    py tools/import_storage.py tools/HDDData.csv tools/SSDData.csv --replace   # import again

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

# One spelling per brand.
BRANDS = {
    "samsung": "Samsung", "hitachi hgst": "HGST", "hgst": "HGST", "western digital": "Western Digital",
    "team group": "Team Group", "mach xtreme technology": "Mach Xtreme", "kioxia": "Kioxia",
}

# German words left over from the source.
GERMAN = [
    (re.compile(r"\s+mit\s+8\s+Kanälen", re.I), ", 8 channels"),       # "PS5012-E12 mit 8 Kanälen"
    (re.compile(r"8\s+Kanäle(n)?", re.I), "8 channels"),                  # "(8 Kanäle)", ", 8 Kanäle"
    (re.compile(r"(\d),(\d)\s*Zoll", re.I), r'\1.\2"'),          # "2,5 Zoll" -> 2.5"
    (re.compile(r"\bSerie\b"), "Series"),
]
UNKNOWN = {"", "k.a.", "k.a", "n/a", "-"}


def clean(text):
    text = (text or "").replace("/li>", "").strip()
    for pattern, replacement in GERMAN:
        text = pattern.sub(replacement, text)
    text = text.strip(" ,")
    return "" if text.lower() in UNKNOWN else text


def capacity_gb(text):
    """'3 TB' -> 3000, '512 GB' -> 512, '0 GB' or '' -> None."""
    match = re.search(r"(\d+(?:\.\d+)?)\s*(TB|GB)", text or "", re.I)
    if not match:
        return None
    gb = float(match.group(1)) * (1000 if match.group(2).upper() == "TB" else 1)
    return gb or None


def capacity_label(gb):
    """1000 -> '1 TB', 1920 -> '1.92 TB', 512 -> '512 GB'."""
    if gb >= 1000:
        return f"{gb / 1000:g} TB"
    return f"{gb:g} GB"


def model_name(name, brand, label):
    """Removes messy size mentions ('- 1 TB 1000 GB') and appends one clean capacity."""
    name = name.replace("Solid State DriveNow", "SSDNow")         # broken find/replace in the source
    name = re.sub(r"^Western Blue", "Western Digital Blue", name)
    name = re.sub(r"\b\d+(?:\.\d+)?\s?(GB|TB)\b", "", name, flags=re.I)
    name = re.sub(r"\s+-(\s+-)*\s*$", "", name)                    # trailing " -"
    name = re.sub(r"\s+-\s+", " ", name)
    name = re.sub(r"\s{2,}", " ", name).strip(" ,-")
    if not name.lower().startswith(brand.lower()) and not name.lower().startswith(brand.split()[0].lower()):
        name = f"{brand} {name}"
    return f"{name} {label}" if label else name


def ean(text):
    """Keeps real 12/13-digit codes; drops Excel-mangled ones like 4.71933E+12 and 0000000000000."""
    digits = (text or "").strip()
    return digits if re.fullmatch(r"\d{12,14}", digits) and set(digits) != {"0"} else None


def hdd_part(row):
    brand = BRANDS.get(clean(row["Producer"]).lower(), clean(row["Producer"]))
    gb = capacity_gb(row["Size"])
    label = capacity_label(gb) if gb else ""
    name = clean(row["Name"])

    rpm = row["RPM"].strip()
    if rpm:
        value = float(rpm)
        rpm = f"{round(value * 1000 if value < 100 else value)} RPM"   # "7.2" means 7200
    cache = row["Cache"].strip()
    cache = f"{cache} MB" if cache and float(cache) >= 8 else ""        # "6" is not a real cache size

    form = clean(row["Form Factor"])
    if not form and re.search(r"Mobile|Travelstar|2\.5\"", name, re.I):
        form = '2.5"'

    specs = {"MPN": clean(row["MPN"])}
    code = ean(row["EAN"])
    if code:
        specs["EAN"] = code
    specs["Type"] = "HDD"
    specs["Capacity"] = label
    specs["Interface"] = "SAS" if re.search(r"\bSAS\b", name) else "SATA"
    if form:
        specs["Form Factor"] = form
    if rpm:
        specs["RPM"] = rpm
    if cache:
        specs["Cache"] = cache
    return brand, model_name(name, brand, label), specs


def ssd_part(row):
    brand = BRANDS.get(clean(row["Producer"]).lower(), clean(row["Producer"]))
    gb = capacity_gb(row["Size"])                                     # "0 GB" -> unknown
    label = capacity_label(gb) if gb else ""
    nvme = row["Protocol"].strip().upper().startswith("NVM")

    specs = {"MPN": clean(row["MPN"])}
    code = ean(row["EAN"])
    if code:
        specs["EAN"] = code
    specs["Type"] = "SSD (NVMe)" if nvme else "SSD (SATA)"
    if label:
        specs["Capacity"] = label
    specs["Interface"] = "NVMe" if nvme else "SATA"
    specs["Form Factor"] = "M.2" if row["Form Factor"].strip() == "M.2" else '2.5"'
    if clean(row["NAND"]):
        specs["NAND"] = clean(row["NAND"])
    if clean(row["Controller"]):
        specs["Controller"] = clean(row["Controller"])
    return brand, model_name(clean(row["Name"]), brand, label), specs


def read_rows(path):
    with open(path, encoding="utf-8-sig", newline="") as file:
        return [row for row in csv.DictReader(file) if (row.get("Name") or "").strip()]


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("hdd_csv", type=Path)
    parser.add_argument("ssd_csv", type=Path)
    parser.add_argument("--db", type=Path, default=DEFAULT_DB)
    parser.add_argument("--replace", action="store_true", help="delete existing storage first")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    converted = [hdd_part(r) for r in read_rows(args.hdd_csv)] + [ssd_part(r) for r in read_rows(args.ssd_csv)]

    seen, parts = set(), []
    for brand, model, specs in converted:
        mpn = specs["MPN"].upper()
        if mpn and mpn in seen:          # same drive in both files -> keep the first
            continue
        seen.add(mpn)
        parts.append({
            "id": f"storage-{len(parts) + 1}",
            "category": "STORAGE",
            "brand": brand,
            "model": model,
            "priceCents": None,
            "mpn": specs["MPN"] or None,
            "socket": None,
            "memoryType": None,
            "specificationsJson": json.dumps(specs, ensure_ascii=False),
        })

    # Same name twice (e.g. "Gigabyte 1 TB" as SATA and NVMe): add the interface, or the MPN, to tell them apart.
    names = {}
    for part in parts:
        names.setdefault(part["model"].lower(), []).append(part)
    for same in names.values():
        if len(same) > 1:
            for part in same:
                specs = json.loads(part["specificationsJson"])
                interfaces = {json.loads(p["specificationsJson"])["Interface"] for p in same}
                part["model"] += f" ({specs['Interface']})" if len(interfaces) == len(same) else f" ({specs['MPN']})"

    types = {}
    for part in parts:
        kind = json.loads(part["specificationsJson"])["Type"]
        types[kind] = types.get(kind, 0) + 1
    print(f"{len(parts)} storage parts: {types}")
    if args.dry_run:
        for part in parts[:2] + parts[-2:]:
            print(json.dumps(part, indent=2, ensure_ascii=False))
        return

    connection = sqlite3.connect(args.db)
    existing = connection.execute("SELECT COUNT(*) FROM catalog_parts WHERE category = 'STORAGE'").fetchone()[0]
    connection.close()
    if existing and not args.replace:
        sys.exit(f"The database already has {existing} storage parts. Use --replace to import them again.")

    backup = Path(__file__).resolve().parent / "partware.db.bak"  # not in assets, or it ships in the app
    shutil.copyfile(args.db, backup)
    print(f"Backup saved: {backup.name}")

    connection = sqlite3.connect(args.db)
    with connection:  # one transaction: all rows or none
        connection.execute("DELETE FROM catalog_parts WHERE category = 'STORAGE'")
        connection.executemany(
            "INSERT INTO catalog_parts (id, category, brand, model, priceCents, mpn, socket, memoryType, specificationsJson) "
            "VALUES (:id, :category, :brand, :model, :priceCents, :mpn, :socket, :memoryType, :specificationsJson)",
            parts,
        )
    connection.close()
    print(f"Imported {len(parts)} storage parts. Next: py tools/upload_to_firestore.py")


if __name__ == "__main__":
    main()