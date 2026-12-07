# Sports data providers

The local EPG is the authority for playable IPTV sources. The public-data providers must not receive playlist URLs, channel lists, EPG titles, credentials or profile data. Ready cards are materialized by SportsCardsRepository.

## NHL experimental adapter

* Disabled by default. Enable only for authorized use; no third-party redistribution license is implied.
* NHL website JSON endpoints: /v1/score/YYYY-MM-DD and /v1/standings/now.
* A structurally valid requested day, including an empty day, is authoritative. Failed, malformed or stale responses fall back to existing providers. One provider per league/date.
* Date keys follow US Eastern calendar days; UTC start times are used for the viewer's local calendar. Up to two date requests per board pass, one per background warm/history pass; active games 60 seconds with sports open, five minutes in background. Other days 30 minutes or six hours for historical days.
* Team standings and game teams share NHL abbreviation identifiers; game IDs are namespaced. Normalized metadata is stored in the existing bounded public cache, and the prepared cards cache.
* No full standings table, player rosters, boxscore, play-by-play or video is fetched in this stage. These need separate on-demand models and verified authorization.
* NHL terms: https://www.nhl.com/info/terms-of-service . Obtain appropriate permission before public or commercial distribution. Limits and service guarantees are unknown.

## Championat (experimental, off by default)

Website match-centre JSON `https://www.championat.com/stat/data/YYYY-MM-DD` was tested from a VPS for past, current and future dates. This is not a licensed or stable public API; enable only where authorized. Requests contain a calendar date, not guide titles or playlist data. The adapter checks neighbouring-day navigation, Moscow start date/time, exact competition names, team identity and real status/score fields. It maps selected two-team competitions only; individual events and unknown competitions are not guessed. NHL native remains first when enabled; otherwise nonempty fresh Championat league/day data precedes Match TV and ESPN, with existing fallback for missing dates. VHL/MHL/VTB/Ekstraklasa can be selected with Championat alone. The shared bounded public cache stores only parsed events and approved image URLs, never odds, tracking data or broadcast URLs. One HTTP request per pass, at least five seconds apart; 403/429 pauses the entire source for at least one hour. All coverage, rate limits and authorization remain subject to provider terms. EPG recognition, visible channels and Catch-up rules are unchanged.

At the Moscow date boundary, unfinished previous-day events retain the active refresh interval. Board refreshes prefer the requested device day; both overlapping Moscow dates are still required. Diagnostics distinguish downloaded events (`Championat day=`), selected board events (`Championat board`) and materialized cards (`Championat cards`).

During an active playlist/EPG sync the early card producer may use already downloaded Championat fixtures and one bounded refresh while Sports is visible. It matches only the prepared in-memory guide, does not require adjacent dates to be loaded, and does not request ESPN history. Early artwork polling is reduced to 30 seconds while open. Full provider coverage resumes with the normal idle rotation.
