# Privacy

Tiviate has no accounts, no ads and no tracking. Your playlists, logins and settings stay on your device.

Tiviate only connects to the servers you add (your playlists and TV guides), to GitHub to check for updates, and to the
services you turn on yourself (film details, subtitles, sports scores).

Experimental sports leagues in this branch are opt-in. RPL uses the existing ESPN scoreboard route; KHL requests
the current stage and date-bounded game metadata from `khl.api.webcaster.pro`. The latter sees the IP address and
requested dates. No playlist, channel, account, device identifier, video access or betting information is sent to it.
These integrations are for evaluation only; public availability is not a license to redistribute the provider's data.

When internet sports scores are enabled, the Sports screen may load team emblems from HTTPS image URLs supplied by
the selected sports service. Those image hosts see the IP address and requested image; playlist details are not sent.
Sports artwork is loaded for visible cards only, with memory caching and disk image caching disabled.
For club crests on TV guide cards, the app may also request a bounded club directory from ESPN or (if the experimental
KHL league is enabled) the KHL mobile service. Only competition/stage identifiers are sent; team matching is local.
Directories are held in memory. An EPG repeat is not treated as a live score event.

## Reports to the developer

To help fix bugs, you can send a report from **Settings → About → Send a report to the developer**, or after Tiviate
closed unexpectedly. Nothing is sent unless you choose to, or you turned on **Send crash and problem reports
automatically** (off until you turn it on).

With that turned on, Tiviate also sends a report by itself when it notices a problem that is its own to fix, such as a
stream it can't decode or a broken search index, at most one such report a day. Problems on the provider's side (a
channel that is down, an account that is busy) are not sent.

A report holds:

- what you typed in the "What happened?" box;
- the Tiviate version, the Android version and the device's maker and model;
- Tiviate's own recent events: which channel or programme played, the archive links it tried (file names and times
  only), the answers servers gave (such as "HTTP 403"), playlist and guide updates, and errors;
- the end of the system log for Tiviate's process;
- if Tiviate crashed, the error that closed it.

Before anything leaves your device, logins and passwords are taken out, links are cut down to their server name (or,
for archive links, to their file name and times), and `password=`, `token=`, `key=` and `mac=` values are masked.

Reports go through a small relay whose code is public in this repository
([report-relay/](report-relay/src/index.js)). It files each report in the developer's private reports repository on
GitHub, where only the developer can read it, and keeps nothing itself. The relay runs on Cloudflare Workers, which
sees the address the report comes from, like any web server.

**Send logs** (Settings → About) works without the relay: it opens Android's share sheet, and you choose where the log
goes.

To have a report deleted, open an issue or write to the developer with its report number.

Sports artwork can be enabled independently of internet scores. For recognized competitions in the TV guide, it may
request recent scoreboards (up to seven days) for club identity and artwork only. EPG titles are matched locally;
historical scores are not displayed on guide cards. Logcat's TiviateSports tag records counts, competition identifiers,
HTTP statuses and error classes, not channel names, URLs, credentials or programme titles.

The foreground app prepares a local sports guide catalogue after guide/playlist changes. Its private index contains only
database row IDs, recognized competition identifiers and an invalidation fingerprint, not stream URLs. It retains up to seven days of available archive
programmes and upcoming guide entries. Public sports metadata is cached on disk for up to seven days, with a 32 MiB
budget, and visible/near-term crests use the existing bounded image cache. Optional public-data requests are made
while the app is in the foreground even when the Sports page is closed, only with the corresponding sports opt-ins.
The archive uses the existing playlist and player, never a sports-data provider's video links.

An optional experimental Match TV / Sportbox source (off by default) requests only Moscow-calendar dates from its public match centre. Its parsed match data, Russian team names and public CDN artwork share the bounded seven-day sports cache. No video or betting links, TV guide names, channel data, or playlist credentials are requested or saved. The viewer can disable this source separately. ESPN and KHL remain fallbacks for shared competitions; Match TV-only leagues are never requested from ESPN.

The extended ESPN competition catalogue uses a bundled offline seed of public per-sport league identifiers
and refreshes the public catalogue in small batches when sports internet data is enabled. In all-leagues mode,
aggregate scoreboards are used only for events with a confirmed league identifier. Remaining league/date requests
are bounded and prioritized by local guide relevance. Only public IDs and dates are sent. Parsed results are stored
in the existing bounded sports cache; the guide remains local. This option is off by default and existing
individual league choices are preserved.
