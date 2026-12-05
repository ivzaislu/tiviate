# Stalker VOD / Series integration (work in progress)

This branch adds an isolated Stalker VOD protocol foundation. It does not yet enable
the Movies & Series UI for Stalker playlists.

Protocol reference: [Tuneline StalkerClient](https://github.com/nishankk18/tuneline/blob/main/app/src/main/java/io/github/nishankk18/tuneline/provider/stalker/StalkerClient.kt)
(GPL-3.0, original Tuneline contributors). Tiviate remains GPL-3.0.

Implemented in this stage:
- typed category and paginated VOD/series response parsing, opaque string IDs;
- old-portal numbered episode lists and separate season/episode fields;
- authenticated category/page requests and fresh VOD create_link resolution;
- JVM parser tests with synthetic responses.

Remaining:
- provider-neutral library data model with Room migrations and stable progress keys;
- sync and paging integration for Stalker including old VOD-hosted series, seasons and episodes;
- fresh link resolution on playback/retry/download and correct metadata/artwork;
- enable library UI and settings for Stalker without regressing Xtream/M3U;
- transport and integration tests, device tests with an authorised portal.

No real portal or Android build has been tested at this stage. Do not treat this branch as a release.
