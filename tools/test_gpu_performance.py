"""Offline checks for conservative GPU matching and the imported cutoff decisions."""

import json
import sqlite3
import tempfile
import unittest
from pathlib import Path

from import_gpu_performance import (
    BASELINE, ROOT, family, find_reference, prepare, product_key, read_references,
)


class GpuPerformanceImportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.references, cls.baseline, _ = read_references(ROOT / "tools/gpu_performance_index.csv")

    def test_baseline_is_explicitly_the_8gb_rx580(self):
        self.assertEqual(BASELINE, self.baseline["name"])
        self.assertEqual(8, self.baseline["memoryGB"])
        reference = find_reference("Sapphire Radeon RX 580 Nitro+", "8 GB", self.references)
        self.assertEqual(self.baseline, reference)
        self.assertIsNone(find_reference("Sapphire Radeon RX 580 Nitro+", "4 GB", self.references))

    def test_suffixes_and_memory_variants_remain_distinct(self):
        self.assertEqual("GTX 1660 TI", family("ASUS GTX1660TI OC"))
        self.assertEqual("RTX 4070 TI SUPER", family("MSI RTX 4070 Ti SUPER Gaming"))
        self.assertEqual("RX 7900 XTX", family("Sapphire RX 7900 XTX Nitro+"))
        self.assertEqual("ARC A770", family("ASRock Arc A770 Phantom Gaming"))
        six = find_reference("ASUS RTX 3050 Dual", "6 GB", self.references)
        eight = find_reference("ASUS RTX 3050 Dual", "8 GB", self.references)
        self.assertNotEqual(six["slug"], eight["slug"])
        self.assertNotEqual(six["score"], eight["score"])
        self.assertIsNone(find_reference("ASUS RTX 3050 Dual", "", self.references))

    def test_unsupported_variants_do_not_inherit_a_standard_score(self):
        for name in ("RX 580 2048SP", "RX 580 OEM", "RTX 3060 Mobile", "GTX 1660 Ti Max-Q",
                     "RX 580X", "RX 5800", "RTX 3060M", "Quadro P6000"):
            self.assertIsNone(find_reference(name, "8 GB", self.references), name)

    def test_import_preview_is_read_only_and_clears_stale_scores(self):
        with tempfile.TemporaryDirectory(dir=ROOT / "tools") as folder:
            path = Path(folder) / "test.db"
            with sqlite3.connect(path) as db:
                db.execute("CREATE TABLE catalog_parts (id TEXT, category TEXT, model TEXT, specificationsJson TEXT)")
                rows = [
                    ("1", "GPU", "Sapphire RX 580", {"VRAM": "8 GB"}),
                    ("2", "GPU", "ASUS GTX 1050 Ti", {"VRAM": "4 GB"}),
                    ("3", "GPU", "Unknown graphics card", {"VRAM": "8 GB", "GPU Performance Index": "9999"}),
                    ("cpu", "CPU", "Example CPU", {"Benchmark Score": "123"}),
                ]
                db.executemany("INSERT INTO catalog_parts VALUES (?, ?, ?, ?)",
                               [(i, c, m, json.dumps(s)) for i, c, m, s in rows])
            db.close()
            before = path.read_bytes()
            updates, products, report = prepare(path, self.references, self.baseline)
            self.assertEqual(before, path.read_bytes())
            self.assertEqual(["included", "below minimum", "below minimum"],
                             [r["decision"] for r in sorted(report, key=lambda r: r["id"])])
            self.assertEqual("No matching index; excluded by policy",
                             next(r["reason"] for r in report if r["id"] == "3"))
            self.assertEqual(3, len(updates))
            unmatched = next(json.loads(s) for s, i in updates if i == "3")
            self.assertNotIn("GPU Performance Index", unmatched)
            self.assertIn(product_key("Sapphire RX 580", "8 GB"), products)


if __name__ == "__main__":
    unittest.main()
