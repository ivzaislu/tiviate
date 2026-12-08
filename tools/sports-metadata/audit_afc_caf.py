#!/usr/bin/env python3
"""Review-only crest audit for fixed public AFC/CAF clubs; never read EPG or playlist data."""
import argparse
import json
import pathlib
import re
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request

BASE = "https://site.api.espn.com/apis/site/v2/sports/"
MAX_BYTES = 2 * 1024 * 1024
MAX_DETAIL_REQUESTS = 12
GROUPS = {
    "soccer/afc.champions": [
        ("Pakhtakor", ("Pakhtakor", "Pakhtakor Tashkent", "Pakhtakor Tashkent FK")),
        ("Tractor (Iran)", ("Tractor", "Tractor FC", "Tractor Tabriz", "Tractor Sazi")),
        ("Al Qadsiah (Saudi Arabia)", ("Al Qadsiah", "Al Qadsiah FC", "Al Qadisiya", "Al Qadisiya FC")),
        ("Al Shamal (Qatar)", ("Al Shamal", "Al Shamal SC")),
        ("Al Ahli (Saudi Arabia)", ("Al Ahli Saudi", "Al Ahli Saudi FC", "Al Ahli Jeddah")),
        ("Shabab Al Ahli (UAE)", ("Shabab Al Ahli", "Shabab Al Ahli Dubai", "Shabab Al Ahli Dubai FC")),
        ("Esteghlal (Iran)", ("Esteghlal", "Esteghlal FC", "Esteghlal Tehran")),
        ("Neftchi Fergana", ("Neftchi Fergana", "Neftchi Fargona", "Neftchi Fergana FK")),
        ("Al Sadd", ("Al Sadd", "Al Sadd SC")),
        ("Air Force Club (Iraq)", ("Air Force Club", "Al Quwa Al Jawiya", "Al Quwa Al Jawiya Club")),
    ],
    "soccer/caf.champions": [
        ("MC Alger", ("MC Alger", "MC Algiers", "Mouloudia Club d Alger")),
        ("Zamalek", ("Zamalek", "Zamalek SC")),
        ("MAS de Fes", ("MAS de Fes", "MAS Fes", "Maghreb de Fes")),
        ("Al Hilal (Sudan)", ("Al Hilal Omdurman", "Al Hilal Sudan", "Al Hilal Club Omdurman")),
    ],
    "soccer/caf.confed": [
        ("Durban City", ("Durban City", "Durban City FC")),
        ("Azam", ("Azam", "Azam FC")),
        ("Black Bulls", ("Black Bulls", "Associacao Black Bulls")),
        ("USM Alger", ("USM Alger", "USM Algiers", "Union Sportive de la Medina d Alger")),
    ],
}


def fold(text):
    text = unicodedata.normalize("NFD", str(text).casefold())
    text = "".join(c for c in text if not unicodedata.category(c).startswith("M"))
    return " ".join("".join(c if c.isalnum() else " " for c in text).split())


def names(team):
    # Do not use abbreviations alone to establish the audit candidate.
    return {fold(team[k]) for k in ("displayName", "name", "shortDisplayName")
            if isinstance(team.get(k), str) and team[k]}


def valid_logo(url):
    if not isinstance(url, str):
        return False
    try:
        p = urllib.parse.urlsplit(url)
        return (p.scheme == "https" and p.hostname in {"a.espncdn.com", "a1.espncdn.com", "a2.espncdn.com", "secure.espncdn.com"}
                and p.username is None and p.password is None and not p.query and not p.fragment
                and p.port in (None, 443) and p.path.startswith("/i/teamlogos/"))
    except ValueError:
        return False


def logos(team):
    candidates = [x.get("href") for x in team.get("logos", []) if isinstance(x, dict)]
    candidates += [team.get("logo")]
    return sorted(set(x for x in candidates if valid_logo(x)))


def directory(payload):
    rows = payload["sports"][0]["leagues"][0]["teams"]
    if not 1 <= len(rows) <= 500:
        raise ValueError("unexpected team count")
    return [r["team"] for r in rows if isinstance(r.get("team"), dict)]


def candidates(teams, aliases):
    expected = {fold(n) for n in aliases}
    return [t for t in teams if re.fullmatch(r"[1-9][0-9]{0,11}", str(t.get("id", ""))) and names(t) & expected]


def audit_match(teams, label, aliases):
    matches = candidates(teams, aliases)
    out = {"club": label, "candidate_count": len(matches)}
    if len(matches) != 1:
        out["status"] = "ambiguous" if matches else "not-in-directory"
        out["candidate_ids"] = sorted({str(t["id"]) for t in matches})
        return out
    t = matches[0]
    out.update(espn_id=str(t["id"]), provider_name=t.get("displayName") or t.get("name") or "",
               directory_logos=logos(t), status="directory-logo" if logos(t) else "missing-directory-logo")
    return out


class Fetcher:
    def __init__(self):
        self.requests = 0
        self.blocked = False

    def get(self, suffix):
        if self.blocked:
            raise RuntimeError("source paused after 403/429")
        if self.requests >= len(GROUPS) + MAX_DETAIL_REQUESTS:
            raise RuntimeError("request budget exhausted")
        if self.requests:
            time.sleep(2)
        self.requests += 1
        req = urllib.request.Request(BASE + suffix, headers={
            "Accept": "application/json",
            "User-Agent": "Tiviate-sports-metadata-audit/1.0 (https://github.com/ivzaislu/tiviate)",
        })
        try:
            with urllib.request.urlopen(req, timeout=20) as response:
                raw = response.read(MAX_BYTES + 1)
            if len(raw) > MAX_BYTES:
                raise ValueError("response exceeds limit")
            return json.loads(raw)
        except urllib.error.HTTPError as error:
            if error.code in (403, 429):
                self.blocked = True
            raise


def audit(fetcher):
    output = {"source": BASE, "purpose": "review only; no verified image download or redistribution rights", "leagues": []}
    details = 0
    for league, clubs in GROUPS.items():
        group = {"league": league, "clubs": []}
        output["leagues"].append(group)
        try:
            teams = directory(fetcher.get(league + "/teams?limit=500"))
            group["directory_count"] = len(teams)
        except Exception as error:
            group["error"] = str(error)[:250]
            continue
        for label, aliases in clubs:
            row = audit_match(teams, label, aliases)
            group["clubs"].append(row)
            if row["status"] != "missing-directory-logo" or details >= MAX_DETAIL_REQUESTS or fetcher.blocked:
                continue
            details += 1
            try:
                payload = fetcher.get(league + "/teams/" + row["espn_id"])
                team = payload["team"]
                if str(team.get("id")) != row["espn_id"] or not names(team) & {fold(n) for n in aliases}:
                    row["status"] = "detail-identity-mismatch"
                else:
                    row["detail_logos"] = logos(team)
                    row["status"] = "detail-logo-candidate" if row["detail_logos"] else "no-logo-in-detail"
            except Exception as error:
                row["detail_error"] = str(error)[:250]
    output["requests"] = fetcher.requests
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    args = parser.parse_args()
    output = audit(Fetcher())
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(output, ensure_ascii=False, indent=2))
    if not any("directory_count" in g for g in output["leagues"]):
        raise SystemExit("No public directory could be retrieved; see audit artifact")


if __name__ == "__main__":
    main()
