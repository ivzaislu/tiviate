#!/usr/bin/env python3
"""Build/check the reviewed runtime subset; never promote review_match automatically."""
import argparse
import contextlib
import json
import pathlib
import re
import sqlite3

from build_espn_names import ROOT, SEED, clean, valid_label

APPROVED = pathlib.Path(__file__).with_name("approved-openfootball-aliases.json")
ASSET = ROOT / "app/src/main/assets/sports-metadata.db"


def records(source=None):
    names = clean(json.loads(SEED.read_text(encoding="utf-8")))
    approved = json.loads(APPROVED.read_text(encoding="utf-8"))
    revision = approved["revision"]
    assert re.fullmatch(r"[a-f0-9]{40}", revision)
    ids = {row[0] for row in names}
    aliases = []
    countries = {}
    for id_, country, path, line, values in approved["clubs"]:
        assert id_ in ids and re.fullmatch(r"[a-z]{3}", country)
        assert id_ not in countries
        countries[id_] = country
        assert line > 0 and not pathlib.PurePosixPath(path).is_absolute() and ".." not in pathlib.PurePosixPath(path).parts
        if source is not None:
            lines = (source / path).read_text(encoding="utf-8-sig").splitlines()
            title = lines[line - 1].split("#", 1)[0].split(",", 1)[0].strip()
            available = {title}
            for raw in lines[line:]:
                if not raw.strip() or raw.lstrip().startswith("#"):
                    continue
                if not raw[0].isspace():
                    break
                content = raw.split("#", 1)[0].strip()
                if content.startswith("|"):
                    available.update(re.sub(r"\s+\[[a-z]{2,3}\]$", "", part.strip()) for part in content.split("|")[1:])
            assert set(values) <= available, (path, line, set(values) - available)
        for value in values:
            assert valid_label(value) and len(value) >= 5
            aliases.append((id_, country, value))
    assert len(aliases) == len(set(aliases))
    meta = [("schema", "1"), ("kind", "tiviate-runtime"), ("openfootball_revision", revision)]
    return sorted(meta), sorted(map(tuple, names)), sorted(aliases)


def build(output, rows):
    output.parent.mkdir(parents=True, exist_ok=True)
    temp = output.with_name(output.name + ".tmp")
    temp.unlink(missing_ok=True)
    try:
        with contextlib.closing(sqlite3.connect(temp)) as db:
            db.executescript("""
                PRAGMA page_size=4096;
                PRAGMA user_version=1;
                CREATE TABLE metadata(key TEXT PRIMARY KEY,value TEXT NOT NULL) WITHOUT ROWID;
                CREATE TABLE espn_names(espn_id TEXT PRIMARY KEY,qid TEXT NOT NULL,en TEXT NOT NULL,ru TEXT NOT NULL) WITHOUT ROWID;
                CREATE TABLE approved_alias(espn_id TEXT NOT NULL,country TEXT NOT NULL,alias TEXT NOT NULL,PRIMARY KEY(espn_id,country,alias)) WITHOUT ROWID;
            """)
            for table, records_ in zip(("metadata", "espn_names", "approved_alias"), rows):
                if records_:
                    db.executemany("INSERT INTO " + table + " VALUES (" + ",".join("?" for _ in records_[0]) + ")", records_)
            db.commit()
        verify(temp, rows)
        temp.replace(output)
    finally:
        temp.unlink(missing_ok=True)


def verify(path, rows):
    assert 512 <= path.stat().st_size <= 2 * 1024 * 1024
    with contextlib.closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        assert db.execute("PRAGMA integrity_check").fetchone()[0] == "ok"
        assert db.execute("PRAGMA user_version").fetchone()[0] == 1
        tables = {r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        assert tables == {"metadata", "espn_names", "approved_alias"}
        for table, expected in zip(("metadata", "espn_names", "approved_alias"), rows):
            assert sorted(db.execute("SELECT * FROM " + table)) == expected, table


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--source", type=pathlib.Path)
    parser.add_argument("--output", type=pathlib.Path, default=ASSET)
    args = parser.parse_args()
    rows = records(args.source)
    if args.check:
        verify(args.output, rows)
    else:
        build(args.output, rows)
    print(f"{len(rows[1])} approved ESPN labels, {len(rows[2])} approved aliases; {args.output.stat().st_size} bytes")


if __name__ == "__main__":
    main()
