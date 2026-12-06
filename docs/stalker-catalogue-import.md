# Stalker catalogue reliability (experimental branch)

The catalogue importer fetches films/legacy series and modern series independently (at most one synchronous page request per type). Large catalogues still use category scans because wildcard support/performance varies by portal. The first page is saved immediately; later small pages are coalesced (200 rows or the next page after one second), with a final flush on success or non-cancellation failure.

- Temporary network, HTTP 408/429/5xx and invalid catalogue responses: up to two retries per page with backoff. Respect Retry-After up to 60 seconds; long rate limits and repeated authentication refusal stop the type.
- Failed categories are deferred without a three-category early exit. A second pass resumes the unread page. If a permanently unavailable page has a known, consistent page size and bounded total, the remaining pages are collected, but the scan stays incomplete.
- Unknown totals require an empty terminating catalogue page rather than stopping at the first page. Known totals use a high-water mark, repeated pages and malformed/missing-ID rows cannot silently certify completion. Legacy season/episode APIs without pagination metadata retain existing single-response compatibility.
- Partial results remain available and old titles are not pruned after an incomplete scan. Existing stable keys, playback link resolution and episode handling are unchanged. Invalid IDs/missing playable commands are reported; no credentials or URLs in new diagnostic messages.
- Tests cover three consecutive deferred categories, resume, unknown totals, a permanent gap, and malformed rows.

Limitations: no persistent checkpoints across process restarts; two sequential catalogue readers rather than aggressive parallel page requests; total counts are provider-reported and may be unreliable; no proof of full real-portal coverage until tested. A partially read wildcard followed by a successful category scan still reports incomplete when ungrouped titles cannot be ruled out. Large catalogue speed needs measurement on the actual portal. No APK built.
