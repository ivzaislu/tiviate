#!/usr/bin/env python3
"""Build a compact, reviewable Kotlin dictionary from Wikidata's ESPN team IDs.
Run off-device only. No user/EPG data, credentials, logos or score data.
"""
import argparse
import collections
import json
import pathlib
import re
import sys
import time
import unicodedata
import urllib.parse
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[2]
SEED = pathlib.Path(__file__).with_name("espn-seed.json")
TARGET = ROOT / "app/src/main/java/app/tiviate/ui/GeneratedEspnTeamNames.kt"
QUERY = """
SELECT ?team ?id ?en ?ru WHERE {
  ?team wdt:P13590 ?id .
  OPTIONAL { ?team rdfs:label ?en . FILTER(LANG(?en) = "en") }
  OPTIONAL { ?team rdfs:label ?ru . FILTER(LANG(?ru) = "ru") }
}
"""
MAX_BYTES = 16 * 1024 * 1024
MAX_ROWS = 15000

def valid_label(value):
    return (isinstance(value, str) and 1 <= len(value) <= 120
            and value == value.strip()
            and not any(unicodedata.category(c).startswith("C") for c in value))

def clean(rows):
    # Reject every ID or QID with multiple possible identities, even if some
    # candidates lack a label. Do not merge on names or country strings.
    by_id = collections.defaultdict(set)
    by_qid = collections.defaultdict(set)
    labels = collections.defaultdict(set)
    for row in rows:
        id_, qid, en, ru = row
        if not isinstance(id_, str) or not re.fullmatch(r"[1-9][0-9]{0,11}", id_):
            continue
        if not isinstance(qid, str) or not re.fullmatch(r"Q[1-9][0-9]{0,15}", qid):
            continue
        by_id[id_].add(qid)
        by_qid[qid].add(id_)
        if valid_label(en) and valid_label(ru):
            labels[(id_, qid)].add((en, ru))
    out = []
    for id_, qids in by_id.items():
        if len(qids) != 1:
            continue
        qid = next(iter(qids))
        names = labels[(id_, qid)]
        if len(by_qid[qid]) != 1 or len(names) != 1:
            continue
        en, ru = next(iter(names))
        out.append([id_, qid, en, ru])
    if len(out) > MAX_ROWS:
        raise ValueError("dictionary exceeds safety limit; review before raising it")
    return sorted(out, key=lambda row: int(row[0]))

def fetch():
    url = "https://query.wikidata.org/sparql?" + urllib.parse.urlencode({"query": QUERY, "format": "json"})
    request = urllib.request.Request(url, headers={
        "Accept": "application/sparql-results+json",
        "User-Agent": "Tiviate-sports-metadata/1.0 (https://github.com/ivzaislu/tiviate)",
    })
    for attempt in range(3):
        try:
            with urllib.request.urlopen(request, timeout=90) as response:
                data = response.read(MAX_BYTES + 1)
            if len(data) > MAX_BYTES:
                raise ValueError("upstream response exceeds limit")
            raw = json.loads(data)["results"]["bindings"]
            rows = []
            for item in raw:
                def value(k):
                    return item.get(k, {}).get("value", "")
                entity = value("team")
                if not entity.startswith("http://www.wikidata.org/entity/"):
                    continue
                rows.append([value("id"), entity.rsplit("/", 1)[-1], value("en"), value("ru")])
            return rows
        except (OSError, ValueError, KeyError) as error:
            if attempt == 2:
                raise
            print(f"Wikidata attempt {attempt + 1}: {error}", file=sys.stderr)
            time.sleep(15 * (attempt + 1))
    raise RuntimeError("unreachable")

def kotlin_string(value):
    return json.dumps(value, ensure_ascii=False).replace("$", "\\$")

def render(rows, source):
    chunks = [rows[i:i+100] for i in range(0, len(rows), 100)]
    calls = "\n".join(f"            add{i}()" for i in range(len(chunks)))
    methods = []
    for i, chunk in enumerate(chunks):
        body = "\n".join(
            "        put(%s, Names(%s, %s, %s))" % tuple(map(kotlin_string, row))
            for row in chunk)
        methods.append(f"    private fun MutableMap<String, Names>.add{i}() {{\n{body}\n    }}")
    return (
        "package app.tiviate.ui\n\n"
        f"// Generated from {source}. Do not edit by hand.\n"
        "// Wikidata structured data: CC0. P13590 maps football team IDs to ESPN.\n"
        "internal object GeneratedEspnTeamNames {\n"
        "    data class Names(val qid: String, val en: String, val ru: String)\n\n"
        "    private val byId: Map<String, Names> by lazy {\n"
        "        buildMap {\n" + calls + "\n        }\n    }\n\n"
        + "\n\n".join(methods) + "\n\n"
        "    fun find(league: String, id: String?): Names? {\n"
        "        // Bare numeric IDs are ESPN in Tiviate. Other sources carry prefixes.\n"
        '        if (!league.startsWith("soccer/") || league.startsWith("soccer/matchtv.") || id == null) return null\n'
        "        return byId[id]\n    }\n}\n"
    )

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fetch", action="store_true", help="request Wikidata; output a review candidate")
    parser.add_argument("--output", type=pathlib.Path)
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--snapshot", type=pathlib.Path, help="save normalized rows for provenance and review")
    args = parser.parse_args()
    if args.fetch and not args.output:
        parser.error("--fetch needs an explicit --output (never overwrites the bundled seed implicitly)")
    if args.fetch and args.check:
        parser.error("--check uses the committed seed, not the network")
    rows = clean(fetch() if args.fetch else json.loads(SEED.read_text(encoding="utf-8")))
    if len(rows) < 4:
        raise ValueError("incomplete upstream response or seed; refusing to publish")
    source = "Wikidata P13590 (reviewed snapshot)" if args.fetch else "tools/sports-metadata/espn-seed.json"
    output = args.output or TARGET
    content = render(rows, source)
    if args.check:
        if output.read_text(encoding="utf-8") != content:
            raise SystemExit("Generated file differs from committed seed")
    else:
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(content, encoding="utf-8")
    if args.snapshot:
        args.snapshot.parent.mkdir(parents=True, exist_ok=True)
        args.snapshot.write_text(json.dumps(rows, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"{len(rows)} unambiguous ESPN football IDs with English and Russian names")

if __name__ == "__main__":
    main()
