# Country-scoped guide artwork

A country prefix alone does not identify a league. If the title has a structured country heading and explicitly says association football (or the EPG category does), a separate artwork-only matcher may use exact aliases in already cached domestic soccer directories. Both teams must have a unique numeric ESPN identity and a crest; competing IDs, including crestless entries and other providers, block a match. Women's, youth, reserve and explicit non-football listings are excluded. This path does not fetch directories, use an arbitrary league, change EPG titles, link scores, or alter fixture matching. The marker `soccer/unknown` is internal to GuideArtwork and is not an EPG league ID. Existing cards are re-evaluated when the directory snapshot changes.

Diagnostics now include full build Git revision, build type, tracked working-tree state, and MATCHED_COUNTRY_ARTWORK. A missing Git checkout is reported as unknown, and the tracked state intentionally does not certify untracked files. Country artwork is conservative: country-only headings need explicit football category evidence and both teams need cached crests. It cannot cover leagues whose directories are not available.

Ambiguous matches now optionally include a bounded list of conflicting public team names and provider IDs, for diagnosis only. This does not change matching or merging decisions.
