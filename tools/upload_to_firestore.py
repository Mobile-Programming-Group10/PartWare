"""Uploads the PartWare catalog (SQLite) to Cloud Firestore, a few large documents per category.

Firestore layout
    catalog/{CATEGORY}-{n}   e.g. catalog/CPU-1, catalog/MOTHERBOARD-1, catalog/MOTHERBOARD-2
        category, index, count,
        parts: JSON text -> [{"id", "brand", "model", "priceCents", "mpn", "socket", "memoryType", "specs": {...}}]
    meta/catalog             {version, count, updatedAt}

Why: one document per part meant ~8,000 reads every time a phone downloaded the catalog
(free limit: 50,000 reads/day). Packed like this, a full download is ~15 reads and an upload ~15 writes.
Each document stays under Firestore's 1 MB limit (chunks of at most ~700 KB).

Run from the PartWare folder:
    py tools/upload_to_firestore.py --dry-run          # show the chunks, upload nothing
    py tools/upload_to_firestore.py                    # upload / update
    py tools/upload_to_firestore.py --delete-old-parts # also remove the old one-document-per-part "parts" collection
"""

import argparse
import json
import sqlite3
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_DB = ROOT / "app" / "src" / "main" / "assets" / "database" / "partware.db"
DEFAULT_KEY = ROOT / "tools" / "serviceAccountKey.json"
MAX_CHUNK_BYTES = 700_000     # Firestore's limit is 1 MiB per document; leave room


def read_catalog(db_path):
    """{category: [part, ...]} with the specs kept in display order."""
    connection = sqlite3.connect(db_path)
    connection.row_factory = sqlite3.Row
    rows = connection.execute("SELECT * FROM catalog_parts ORDER BY category, id").fetchall()
    connection.close()

    catalog = {}
    for row in rows:
        catalog.setdefault(row["category"], []).append({
            "id": row["id"],
            "brand": row["brand"],
            "model": row["model"],
            "priceCents": row["priceCents"],
            "mpn": row["mpn"],
            "socket": row["socket"],
            "memoryType": row["memoryType"],
            "specs": json.loads(row["specificationsJson"]),
        })
    return catalog


def chunk(parts):
    """Splits a category into lists whose JSON text stays under MAX_CHUNK_BYTES."""
    chunks, current, size = [], [], 2
    for part in parts:
        part_size = len(json.dumps(part, ensure_ascii=False).encode("utf-8")) + 1
        if current and size + part_size > MAX_CHUNK_BYTES:
            chunks.append(current)
            current, size = [], 2
        current.append(part)
        size += part_size
    if current:
        chunks.append(current)
    return chunks


def build_documents(catalog):
    documents = {}
    for category, parts in catalog.items():
        for index, piece in enumerate(chunk(parts), start=1):
            documents[f"{category}-{index}"] = {
                "category": category,
                "index": index,
                "count": len(piece),
                "parts": json.dumps(piece, ensure_ascii=False, separators=(",", ":")),
            }
    return documents


def upload(documents, total, key_path, delete_old_parts):
    import firebase_admin
    from firebase_admin import credentials, firestore

    if not key_path.exists():
        sys.exit(f"Service account key not found: {key_path}")

    firebase_admin.initialize_app(credentials.Certificate(str(key_path)))
    db = firestore.client()
    collection = db.collection("catalog")

    for doc_id, data in documents.items():           # one write per document
        collection.document(doc_id).set(data)
        print(f"  uploaded {doc_id} ({data['count']} parts)")

    # Remove chunks left over from an earlier, bigger upload (e.g. MOTHERBOARD-3 that is no longer needed).
    stale = [doc.reference for doc in collection.select([]).stream() if doc.id not in documents]
    for ref in stale:
        ref.delete()
    if stale:
        print(f"  removed {len(stale)} old chunk(s)")

    if delete_old_parts:
        old = db.collection("parts")
        deleted = 0
        while True:
            refs = [doc.reference for doc in old.select([]).limit(400).stream()]
            if not refs:
                break
            batch = db.batch()
            for ref in refs:
                batch.delete(ref)
            batch.commit()
            deleted += len(refs)
        print(f"  deleted {deleted} documents from the old 'parts' collection")

    # Written last, so apps only refresh after every chunk is in place.
    db.document("meta/catalog").set({
        "version": int(time.time()),
        "count": total,
        "updatedAt": firestore.SERVER_TIMESTAMP,
    })
    print("Done. meta/catalog version bumped; apps will refresh on next launch.")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--db", type=Path, default=DEFAULT_DB)
    parser.add_argument("--key", type=Path, default=DEFAULT_KEY)
    parser.add_argument("--delete-old-parts", action="store_true", help="delete the old 'parts' collection")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    catalog = read_catalog(args.db)
    documents = build_documents(catalog)
    total = sum(len(parts) for parts in catalog.values())
    print(f"{total} parts -> {len(documents)} Firestore documents")
    for doc_id, data in documents.items():
        print(f"  {doc_id}: {data['count']} parts, {len(data['parts'].encode('utf-8')) // 1024} KB")

    if not args.dry_run:
        upload(documents, total, args.key, args.delete_old_parts)


if __name__ == "__main__":
    main()