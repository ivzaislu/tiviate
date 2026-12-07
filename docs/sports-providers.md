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
