#!/usr/bin/env python3
"""Development-only review of TheSportsDB candidates for audited ESPN club IDs."""
import argparse
import json
import pathlib
import re
import time
import urllib.error
import urllib.parse
import urllib.request

from audit_afc_caf import fold

# ESPN ID and primary name observed in run 47977580609, country and full club name
# are curated search constraints. The returned TheSportsDB IDs are NOT approved links.
TARGETS = [
    ("7123", "Pakhtakor", "Uzbekistan", "Pakhtakor Tashkent", ["Pakhtakor", "Pakhtakor Tashkent", "Pakhtakor Tashkent FK", "Paxtakor"]),
    ("15107", "Tractor", "Iran", "Tractor", ["Tractor", "Tractor FC", "Tractor SC", "Tractor Sazi", "Tractor Tabriz"]),
    ("21575", "Al-Shamal", "Qatar", "Al Shamal", ["Al Shamal", "Al Shamal SC"]),
    ("790", "Shabab Al Ahli", "United Arab Emirates", "Shabab Al Ahli", ["Shabab Al Ahli", "Shabab Al Ahli Dubai", "Shabab Al Ahli Dubai FC"]),
    ("7525", "Esteghlal FC", "Iran", "Esteghlal", ["Esteghlal", "Esteghlal FC", "Esteghlal Tehran"]),
    ("7530", "Neftchi Fergana", "Uzbekistan", "Neftchi Fergana", ["Neftchi Fergana", "Neftchi Fargona", "Neftchi Fergana FK"]),
    ("20912", "Al-Quwa Al-Jawiya", "Iraq", "Al Quwa Al Jawiya", ["Al Quwa Al Jawiya", "Air Force Club", "Al Quwa Al Jawiya Club"]),
    ("7501", "MC Alger", "Algeria", "MC Alger", ["MC Alger", "MC Algiers", "Mouloudia Club d Alger"]),
    ("8392", "Zamalek", "Egypt", "Zamalek", ["Zamalek", "Zamalek SC"]),
    ("18832", "Al Hilal Omdurman", "Sudan", "Al Hilal Omdurman", ["Al Hilal Omdurman", "Al Hilal Sudan", "Al Hilal Club Omdurman"]),
    ("131551", "Azam FC", "Tanzania", "Azam", ["Azam", "Azam FC"]),
    ("22425", "Associação Black Bulls", "Mozambique", "Black Bulls", ["Black Bulls", "Associacao Black Bulls"]),
    ("7517", "USM Alger", "Algeria", "USM Alger", ["USM Alger", "USM Algiers", "Union Sportive de la Medina d Alger"]),
]
BASE = "https://www.thesportsdb.com/api/v1/json/123/searchteams.php"
MAX_BYTES = 2 * 1024 * 1024
ID = re.compile(r"[1-9][0-9]{0,11}")
COUNTRIES = {"uae": "united arab emirates", "iran islamic republic of": "iran"}


def country(value):
    name = fold(value or "")
    return COUNTRIES.get(name, name)


def badge_url(value):
    if not isinstance(value, str) or len(value) > 1024:
        return None
    try:
        p = urllib.parse.urlsplit(value)
        if (p.scheme == "https" and p.hostname in {"www.thesportsdb.com", "thesportsdb.com", "r2.thesportsdb.com"}
                and p.username is None and p.password is None and p.port in (None, 443)
                and not p.query and not p.fragment and p.path.startswith("/images/media/team/")):
            return value
    except ValueError:
        pass
    return None


def review(target, payload):
    espn, primary, nation, _, aliases = target
    expected = {fold(n) for n in aliases}
    result = {"espn_id": espn, "espn_name": primary, "country": nation, "candidates": [],
              "status": "not-found", "approved": False}
    rows = payload.get("teams")
    if rows is None:
        return result
    if not isinstance(rows, list) or len(rows) > 100:
        raise ValueError("unexpected teams response")
    found = {}
    for row in rows:
        if not isinstance(row, dict):
            continue
        id_ = str(row.get("idTeam", ""))
        name = row.get("strTeam")
        if not ID.fullmatch(id_) or not isinstance(name, str) or fold(name) not in expected:
            continue
        if fold(row.get("strSport") or "") != "soccer" or country(row.get("strCountry")) != country(nation):
            continue
        # A conflicting explicit ESPN link is a veto, not a hint to overwrite identity.
        linked = str(row.get("idESPN") or "").strip()
        if linked and linked != espn:
            continue
        item = {"sportsdb_id": id_, "name": name[:120], "country": nation,
                "espn_link": linked or None,
                "badge": badge_url(row.get("strBadge") or row.get("strTeamBadge")),
                "creative_commons_status": str(row.get("strCreativeCommons") or "Unknown")[:40],
                "source_record": "https://www.thesportsdb.com/team/" + id_}
        if id_ in found and found[id_] != item:
            raise ValueError("conflicting duplicate provider ID")
        found[id_] = item
    result["candidates"] = list(found.values())
    if len(found) > 1:
        result["status"] = "ambiguous"
    elif len(found) == 1:
        item = next(iter(found.values()))
        result["status"] = "badge-candidate" if item["badge"] else "no-badge"
    return result


def audit(fetch):
    out = {"source": "TheSportsDB official development API", "purpose": "review only",
           "terms": "https://www.thesportsdb.com/docs_terms_of_use.php",
           "rows": [], "requests": 0}
    for target in TARGETS:
        if out["requests"]:
            time.sleep(3)
        out["requests"] += 1
        try:
            out["rows"].append(review(target, fetch(target[3])))
        except urllib.error.HTTPError as error:
            out["rows"].append({"espn_id": target[0], "status": "http-error", "http": error.code, "approved": False})
            if error.code in (401, 403, 429):
                out["paused"] = True
                break
        except (OSError, ValueError, TypeError) as error:
            out["rows"].append({"espn_id": target[0], "status": "request-error", "error": type(error).__name__, "approved": False})
    return out


def fetch(name):
    url = BASE + "?" + urllib.parse.urlencode({"t": name})
    req = urllib.request.Request(url, headers={"Accept": "application/json",
        "User-Agent": "Tiviate-metadata-development/1.0 (https://github.com/ivzaislu/tiviate)"})
    with urllib.request.urlopen(req, timeout=20) as response:
        raw = response.read(MAX_BYTES + 1)
    if len(raw) > MAX_BYTES:
        raise ValueError("response exceeds bound")
    payload = json.loads(raw)
    if not isinstance(payload, dict):
        raise ValueError("unexpected response")
    return payload


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    args = parser.parse_args()
    out = audit(fetch)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(out, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(out, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
