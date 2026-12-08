#!/usr/bin/env python3
"""Build a review-only SQLite catalogue from a pinned OpenFootball checkout.

OpenFootball has names, not ESPN IDs. Similar names are review candidates ONLY.
No user data, scores, crests, or inferred provider identity links.
"""
import argparse
import collections
import json
import pathlib
import re
import sqlite3
import subprocess
import unicodedata

from build_espn_names import SEED, clean, valid_label

MAX_FILES = 300
MAX_CLUBS = 100000
MAX_FILE_BYTES = 2 * 1024 * 1024
LANG = re.compile(r"\s+\[([a-z]{2,3}(?:-[A-Za-z0-9]+)?)\]\s*$")
SECONDARY = re.compile(r"^(?:i{2,5}|[b-z])\)\s+", re.IGNORECASE)


def fold(value):
    s = unicodedata.normalize("NFD", value.casefold().replace("ł", "l"))
    s = "".join(c for c in s if not unicodedata.category(c).startswith("M"))
    return " ".join("".join(c if c.isalnum() else " " for c in s).split())


def parse(text, source):
    """Preserve distinct source rows. Never attach a reserve row's aliases to its parent."""
    current = None
    for line_no, original in enumerate(text.splitlines(), 1):
        data, _, comment = original.partition("#")
        value = data.strip()
        if not value:
            continue
        if value.startswith("="):
            current = None
            continue
        if value.startswith("|"):
            if current is None or re.search(r"\b(?:old name|former name|todo|check)\b|\?", comment, re.I):
                continue
            for alias in value.split("|")[1:]:
                alias = alias.strip()
                tag = LANG.search(alias)
                language = tag.group(1).lower() if tag else ""
                if tag:
                    alias = alias[:tag.start()].strip()
                if valid_label(alias) and len(fold(alias)) >= 3:
                    current["aliases"].add((alias, language))
            continue
        if original[0].isspace():
            # Address or unrecognized indented metadata, not a club declaration.
            continue
        current = None
        secondary = bool(SECONDARY.match(value))
        if secondary:
            value = SECONDARY.sub("", value, count=1)
        if value.startswith(("-", "*", "?", "@")) or not value[0].isalnum():
            continue
        name = value.split(",", 1)[0].strip()
        if not valid_label(name) or len(fold(name)) < 3 or " // " in name:
            continue
        current = {
            "key": f"{source}:{line_no}",
            "region": pathlib.PurePosixPath(source).parent.as_posix(),
            "name": name,
            "category": "secondary" if secondary else "source-row",
            "source": source,
            "line": line_no,
            "aliases": {(name, "")},
        }
        yield current


def build(source, output, revision, seed=SEED):
    files = sorted(source.rglob("*.clubs.txt"))
    if not files or len(files) > MAX_FILES:
        raise ValueError(f"unexpected OpenFootball file count: {len(files)}")
    clubs = []
    for path in files:
        if path.is_symlink() or path.stat().st_size > MAX_FILE_BYTES:
            raise ValueError(f"unexpected source file: {path}")
        clubs.extend(parse(path.read_text(encoding="utf-8-sig"), path.relative_to(source).as_posix()))
    if not clubs or len(clubs) > MAX_CLUBS:
        raise ValueError("unexpected club count")
    source_rows = clean(json.loads(seed.read_text(encoding="utf-8")))
    if not source_rows:
        raise ValueError("empty ESPN seed")
    output.parent.mkdir(parents=True, exist_ok=True)
    # A new database is built separately; a failure cannot overwrite the previous output.
    temp = output.with_name(output.name + ".tmp")
    temp.unlink(missing_ok=True)
    try:
        db = sqlite3.connect(temp)
        try:
            db.executescript("""
                PRAGMA foreign_keys=ON;
                PRAGMA user_version=1;
                CREATE TABLE metadata(key TEXT PRIMARY KEY, value TEXT NOT NULL);
                CREATE TABLE espn_names(espn_id TEXT PRIMARY KEY, qid TEXT NOT NULL UNIQUE,
                    en TEXT NOT NULL, ru TEXT NOT NULL);
                CREATE TABLE club_source(club_key TEXT PRIMARY KEY, region TEXT NOT NULL,
                    name TEXT NOT NULL, category TEXT NOT NULL, source_path TEXT NOT NULL, source_line INTEGER NOT NULL);
                CREATE TABLE club_alias(club_key TEXT NOT NULL REFERENCES club_source,
                    alias TEXT NOT NULL, language TEXT NOT NULL, folded TEXT NOT NULL,
                    PRIMARY KEY(club_key, alias, language));
                CREATE INDEX club_alias_folded ON club_alias(folded);
                CREATE TABLE review_match(espn_id TEXT NOT NULL REFERENCES espn_names,
                    club_key TEXT NOT NULL REFERENCES club_source, evidence TEXT NOT NULL,
                    PRIMARY KEY(espn_id, club_key, evidence));
            """)
            db.executemany("INSERT INTO metadata VALUES (?,?)", [
                ("schema", "1"), ("openfootball_revision", revision),
                ("openfootball_source", "https://github.com/openfootball/clubs"),
                ("license", "CC0-1.0"), ("review_matches", "NOT VERIFIED; no provider identity links"),
            ])
            db.executemany("INSERT INTO espn_names VALUES (?,?,?,?)", source_rows)
            db.executemany("INSERT INTO club_source VALUES (?,?,?,?,?,?)", [
                (c["key"], c["region"], c["name"], c["category"], c["source"], c["line"]) for c in clubs
            ])
            db.executemany("INSERT INTO club_alias VALUES (?,?,?,?)", [
                (c["key"], name, lang, fold(name)) for c in clubs for name, lang in sorted(c["aliases"])
            ])
            for espn_id, qid, en, ru in source_rows:
                for label in sorted({fold(en), fold(ru)}):
                    if len(label) < 4:
                        continue
                    db.execute("""
                        INSERT OR IGNORE INTO review_match
                        SELECT ?, a.club_key, ? FROM club_alias a JOIN club_source c USING(club_key)
                        WHERE a.folded=? AND c.category='source-row'
                    """, (espn_id, label, label))
            db.commit()
            if db.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
                raise ValueError("SQLite integrity check failed")
            stats = {
                "openfootball_revision": revision,
                "files": len(files), "club_source_rows": len(clubs),
                "aliases": db.execute("SELECT COUNT(*) FROM club_alias").fetchone()[0],
                "espn_names": len(source_rows),
                "review_pairs": db.execute("SELECT COUNT(*) FROM (SELECT DISTINCT espn_id, club_key FROM review_match)").fetchone()[0],
                "ambiguous_ids": db.execute("SELECT COUNT(*) FROM (SELECT espn_id FROM review_match GROUP BY espn_id HAVING COUNT(DISTINCT club_key)>1)").fetchone()[0],
            }
        finally:
            db.close()
        temp.replace(output)
    finally:
        temp.unlink(missing_ok=True)
    stats["sqlite_bytes"] = output.stat().st_size
    return stats


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=pathlib.Path, required=True)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    parser.add_argument("--stats", type=pathlib.Path, required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"[a-f0-9]{40}", args.revision):
        parser.error("revision must be a full Git commit SHA")
    actual = subprocess.check_output(["git", "-C", str(args.source), "rev-parse", "HEAD"], text=True).strip()
    if actual != args.revision:
        raise ValueError("OpenFootball checkout differs from the pinned revision")
    stats = build(args.source, args.output, args.revision)
    args.stats.parent.mkdir(parents=True, exist_ok=True)
    args.stats.write_text(json.dumps(stats, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(stats, indent=2))


if __name__ == "__main__":
    main()
