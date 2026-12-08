# External sports metadata (phase 1)

Wikidata P13590 (https://www.wikidata.org/wiki/Property:P13590) is an explicit ESPN soccer team identifier. Structured Wikidata data is CC0 (https://www.wikidata.org/wiki/Wikidata:Licensing). The starter JSON contains the four examples from the property documentation, with curated Russian/English display labels and Wikidata QIDs; no inferred IDs.

The UI prefers the existing curated labels, then the generated ESPN-ID label, then the original provider label. Only soccer with a matching bare ESPN ID is eligible; prefixed provider IDs and Match TV-only leagues are excluded. This does not change match identity, scores, artwork, source selection, or the user's EPG. No requests from Android.

Run `python3 tools/sports-metadata/build_espn_names.py --check` to verify the committed seed. To build a review candidate off-device:
```sh
python3 tools/sports-metadata/build_espn_names.py --fetch --output candidate/GeneratedEspnTeamNames.kt --snapshot candidate/espn-names.json
```
The dedicated workflow tests the seed, then publishes the candidate and normalized JSON as an artifact. Duplicate/ambiguous ESPN IDs, conflicting QIDs, missing languages and invalid labels are rejected. The generator does not automatically replace committed data, push commits, or publish an APK. Review coverage, sample mappings, and changed labels before promoting a new snapshot. For a promoted full snapshot, replace espn-seed.json and regenerate the Kotlin file without --fetch so CI can reproduce it.

Other candidates: OpenFootball clubs (CC0, names and aliases; not sufficient alone for ESPN ID joins), Reep Register (CC0, cross-provider bridges and separate Wikidata overlays). Reep's current release schema differs from legacy teams.csv; do not assume old IDs or schema are still valid. No third-party artwork or scores included.
