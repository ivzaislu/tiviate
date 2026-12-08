# Bundled runtime sports metadata

The APK includes a 16 KiB SQLite asset, app/src/main/assets/sports-metadata.db, containing only the reviewed 54 ESPN/Wikidata display names and 19 explicitly selected OpenFootball aliases for six clubs. The full 3,475-row review catalogue is not bundled or queried by Android. The alias approvals file records source paths and row numbers at pinned OpenFootball revision ae3800227c449447b3a337fc0aac79a8f02f4c8b. The listed club identities were checked against source names and existing Wikidata labels, not independently verified against every ESPN endpoint.

The sports worker reads the asset once, using a size-bounded temporary copy and read-only SQLite access. It closes the database and removes the temporary file, keeping only immutable name/alias maps. UI label lookup and artwork matching never query SQLite or the network. The existing curated names and generated Kotlin fallback remain; invalid/missing assets leave the fallback active. Aliases require numeric ESPN ID, agreeing primary name and country-specific domestic or explicit UEFA scope. They only supplement artwork lookup, not score matching, provider merges or team identities. Diagnostics identify the loaded revision and counts.

Regenerate after editing the reviewed seed or approvals:
`python3 tools/sports-metadata/build_runtime.py`
Validate with `python3 tools/sports-metadata/build_runtime.py --check`. The pinned OpenFootball checkout additionally verifies that the approved aliases occur in the recorded source rows. Normal Android builds do not need Python, GitHub Actions or a network download to include the checked-in asset. No automatic remote updates or inferred review matches are enabled.
