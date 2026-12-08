import json
import pathlib
import sqlite3
import tempfile
import unittest

from build_catalogue import build, parse


class CatalogueTest(unittest.TestCase):
    def test_reserve_and_historical_aliases_are_separate(self):
        rows = list(parse("""= Spain
Real Madrid, Madrid
  | Real Madrid CF
  | Old name # old name
ii) Real Madrid B
  | Castilla
  Address 123
Barcelona, Barcelona
  | FC Barcelona [en]
""", "europe/spain/es.clubs.txt"))
        self.assertEqual(len(rows), 3)
        self.assertNotIn(("Castilla", ""), rows[0]["aliases"])
        self.assertNotIn(("Old name", ""), rows[0]["aliases"])
        self.assertEqual(rows[1]["category"], "secondary")
        self.assertIn(("Castilla", ""), rows[1]["aliases"])
        self.assertIn(("FC Barcelona", "en"), rows[2]["aliases"])

    def test_sqlite_preserves_conflicting_candidates_without_merging(self):
        with tempfile.TemporaryDirectory() as work:
            root = pathlib.Path(work)
            source = root / "source"
            for country in ("a", "b"):
                path = source / country / (country + ".clubs.txt")
                path.parent.mkdir(parents=True)
                path.write_text("United FC, City\n  | United\n", encoding="utf-8")
            seed = root / "seed.json"
            seed.write_text(json.dumps([["1", "Q1", "United FC", "Юнайтед"]]), encoding="utf-8")
            out = root / "catalogue.db"
            stats = build(source, out, "a" * 40, seed)
            self.assertEqual(stats["club_source_rows"], 2)
            self.assertEqual(stats["review_pairs"], 2)
            self.assertEqual(stats["ambiguous_ids"], 1)
            with sqlite3.connect(out) as db:
                self.assertEqual(db.execute("SELECT COUNT(*) FROM espn_names").fetchone()[0], 1)
                self.assertEqual(db.execute("PRAGMA integrity_check").fetchone()[0], "ok")


if __name__ == "__main__":
    unittest.main()
