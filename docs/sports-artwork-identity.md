# Report-backed artwork identity pairs

Source: Tiviate diagnostic report 2026-12-08 04:01, build 79f90ce, modified working tree. Ten detailed AMBIGUOUS rows showed these three ESPN/Match TV pairs:

| Club | ESPN | Match TV UUID |
|---|---|---|
| Lyon | 167 | 6386722c-cef6-556b-add5-03671ccdea92 |
| Atalanta | 105 | ef38b7ee-6c93-5d45-bcf8-f9bef9694c4c |
| Lillestrom | 987 | 7f1ffb54-7579-511d-ac26-573f270c3c63 |

These are narrowly reviewed artwork equivalences from the report, not independently validated cross-provider IDs. Both IDs and their primary names must occur together in the same supported senior domestic league or explicit UEFA competition. Unrelated IDs stay distinct. The final artwork matcher collapses only these pairs, preferring the ESPN identity and crest if available. The country artwork index also uses this rule within each domestic directory. No change to score matching, fixture IDs, provider routing, persistence, subscriptions or SQLite schema. A future general provider mapping table should require independently verified evidence. No new network requests. Actual improvement must be measured on a fresh diagnostic report.
