# External sports metadata (phase 2)

Wikidata P13590 (https://www.wikidata.org/wiki/Property:P13590) explicitly maps football team IDs to ESPN. Wikidata structured data is CC0 (https://www.wikidata.org/wiki/Wikidata:Licensing). Run 47969554392 (artifact 16128020265) produced 54 distinct ID/QID pairs with English and Russian labels. The unmodified normalized snapshot is retained in `tools/sports-metadata/espn-wikidata-2026-12-08.json`. The promoted seed preserves every ID and QID; display labels were shortened or disambiguated by review, including explicit U21/U19 age labels. This is a review of the exported mappings and display text, not an independent ESPN-side verification of every ID.

The UI prefers the existing curated labels, then the generated ESPN-ID label, then the original provider label. Only soccer with a matching bare ESPN ID is eligible; prefixed provider IDs and Match TV-only leagues are excluded. This does not change match identity, scores, artwork, source selection, or the user's EPG. No requests from Android.

Run `python3 tools/sports-metadata/build_espn_names.py --check` to verify the committed seed. To build a review candidate off-device:
```sh
python3 tools/sports-metadata/build_espn_names.py --fetch --output candidate/GeneratedEspnTeamNames.kt --snapshot candidate/espn-names.json
```
The dedicated workflow tests the seed, then publishes the candidate and normalized JSON as an artifact. Duplicate/ambiguous ESPN IDs, conflicting QIDs, missing languages and invalid labels are rejected. The generator does not automatically replace committed data, push commits, or publish an APK. Review coverage, sample mappings, and changed labels before promoting a new snapshot.

## OpenFootball review catalogue

OpenFootball clubs (CC0-1.0, https://github.com/openfootball/clubs) contains country-organized names and variants, not ESPN IDs. The workflow checks out the pinned commit `ae3800227c449447b3a337fc0aac79a8f02f4c8b` and builds a SQLite review artifact plus coverage JSON using Python's standard library. The database includes separate source rows and aliases with provenance, the reviewed ESPN seed, and an exact-name candidate table. It retains multiple candidates rather than merging identities, and does not attach reserve aliases to parent rows. Source parsing is conservative but still needs review; source rows are not verified canonical teams. There is deliberately no runtime integration of this SQLite candidate and no new provider-ID bridge inferred from names. Only approved mappings can later become runtime data.

## Reep

Reep's release 2026-11-23.1 explicitly removed ESPN bridges (https://reep.football/updates/releases/2026-11-23.1/). Do not use the removed bridge from old releases to bypass this change. Reep remains a candidate for other explicitly published provider IDs and Wikidata overlays, but is not integrated in this phase. No third-party artwork or scores included.
