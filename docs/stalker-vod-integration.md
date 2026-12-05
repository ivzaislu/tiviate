# Stalker VOD / Series integration (experimental)

Protocol reference: [Tuneline StalkerClient](https://github.com/nishankk18/tuneline/blob/main/app/src/main/java/io/github/nishankk18/tuneline/provider/stalker/StalkerClient.kt)
(GPL-3.0, original Tuneline contributors). Tiviate remains GPL-3.0.

Implemented:
- Stalker categories, paginated films and series, opaque portal IDs and commands;
- Room v8 → v9 migration (nullable metadata columns, existing Xtream keys unchanged);
- local numeric keys derived from SHA-256 of provider type and string ID, scoped by playlist;
- independent VOD and series imports, legacy numbered episodes inside VOD, separate seasons and episodes;
- library details, playback references, next episode and progress through the existing library UI;
- fresh VOD link resolution through the existing Stalker data source, and initial download resolution;
- the playlist's What to load controls are also available for Stalker.

Limitations / verification still needed:
- This branch has not been built or tested on Android or against a real portal. Generate and commit Room's v9 exported schema from KSP and run migration/integration tests before release.
- Some old portals reject the separate series endpoint; their VOD-hosted series can load but the independent endpoint may still report a sync error.
- Unknown stream types (e.g. HLS only revealed after create_link), session renewal, nonstandard pagination/metadata, artwork, recording retries and real provider compatibility require device tests.
- Stalker VOD censorship flags are parsed but no new parental VOD UI or filtering is introduced; do not assume children's profile compatibility.
- Device identity extensions, native portal EPG and catch-up are not included in this stage.
- The VOD adapter now saves individual pages and prunes stale rows only after a complete import. Partial imports can update received rows while retaining unseen old ones.

## Diagnostic follow-up

Existing empty Stalker libraries request a refresh when opened. The empty screen shows queued/running library loads, and Stalker VOD logs record category counts, received titles, skipped commands and errors without printing portal responses or credentials. If the wildcard catalogue is empty or fails, known categories are loaded individually. Fixed scalar episode number parsing. These changes remain untested on a real provider.

## Progressive import and navigation fix

The TV guide exposes Movies & Series for Stalker playlists with VOD enabled even when the database is empty. Multiple categories load directly by category; each page is written immediately. Movies and series imports can proceed independently, with synchronized session renewal and a per-request VOD timeout. Logs show page requests, responses, saved counts and failures. The new tests cover visibility of saved pages before import completion and preservation of unseen titles on failure. Tests still need to be run.
