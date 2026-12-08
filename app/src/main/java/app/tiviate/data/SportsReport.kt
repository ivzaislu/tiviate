package app.tiviate.data

import app.tiviate.core.match.Seen
import app.tiviate.core.match.SportsDetector
import app.tiviate.core.sports.Game
import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Side
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class GuideMatchDiagnostic(val reason: String, val art: GuideArtwork?, val conflicts: List<String> = emptyList(), val missingCrests: List<String> = emptyList())
internal data class ExcludedSportsProgramme(val title: String, val startMs: Long, val channelIds: List<Long>)

/** Compact evidence from existing pages; no channel names, IDs or URLs in exported text. */
internal class SportsReportEvidence {
    val pages = linkedSetOf<String>()
    val pending = linkedSetOf<String>()
    val linked = HashMap<Long, Int>()
    val visibleArtwork = HashMap<Long, Int>()
    val fixtures = LinkedHashMap<String, Game>()
    fun add(page: String, data: PreparedSportsPage) {
        pages += page
        if (data.pending || data.failed) pending += page
        for (e in data.events) {
            e.guide?.let { g ->
                val logos = e.displayTeams.count { it.logoUrl != null }
                visibleArtwork[g.programme.id] = maxOf(visibleArtwork[g.programme.id] ?: 0, logos)
            }
            e.board?.let { b ->
                if (fixtures.size < 14000) fixtures[b.game.league + ":" + b.game.id] = b.game
                val logos = e.displayTeams.count { it.logoUrl != null }
                b.channels.filter { it.seen == Seen.SURE }.mapNotNull { it.programme?.id }.forEach { id ->
                    linked[id] = maxOf(linked[id] ?: 0, logos)
                }
            }
        }
    }
}

internal object SportsReport {
    private val url = Regex("""(?i)(?:[a-z][a-z0-9+.-]*://|www\.)[^\s"'<>]+""")
    private val email = Regex("""(?i)[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}""")
    private val secret = Regex("""(?i)\b(?:user(?:name)?|pass(?:word)?|mac|token|key|authorization|cookie)\s*[:=]\s*[^\s,;]+""")
    private val control = Regex("""[\p{Cc}\p{Cf}]+""")
    fun clean(value: String): String = Logs.clean(value).replace(url, "[URL]").replace(email, "[EMAIL]")
        .replace(secret, "[SECRET]").replace(control, " ").take(512)

    fun build(snapshot: SportsCatalogSnapshot, scope: SportsCardsState, rows: List<SportsGame>,
        excluded: List<ExcludedSportsProgramme>, directory: Map<String, LeagueArtwork>,
        history: Map<String, List<Game>>, evidence: SportsReportEvidence, leagueCount: Int, now: Long, shows: Int = 0): String {
        val zone = TimeZone.getTimeZone(scope.key.zone)
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm Z", Locale.ROOT).apply { timeZone = zone }
        val matchers = HashMap<String, (String) -> GuideMatchDiagnostic>()
        val pool = SportsArtwork.reusableFootballTeams(directory)
        val countryArtwork by lazy { SportsCountryArtwork(directory) }
        val fixtures = (evidence.fixtures.values + history.values.flatten()).distinctBy { it.id }.groupBy { it.league }
        val aliases = HashMap<Pair<String, Side>, Set<String>>()
        fun names(side: Side, league: String) = aliases.getOrPut(league to side) { SportsArtwork.aliasKeys(side, league) }
        fun sameSide(a: Side, b: Side, league: String): Boolean = names(a, league).any { it in names(b, league) }
        val counts = sortedMapOf<String, Int>()
        val details = ArrayList<String>()
        val limit = 1500
        fun add(code: String, detail: String? = null) {
            counts[code] = (counts[code] ?: 0) + 1
            if (detail != null && details.size < limit) details += "$code | $detail"
        }
        val sorted = rows.sortedWith(compareBy<SportsGame>(
            { if (it.programme.startMs <= now && it.programme.stopMs > now) 0 else if (it.programme.startMs >= now) 1 else 2 },
            { kotlin.math.abs(it.programme.startMs - now) }))
        for (g in sorted) {
            val p = g.programme
            val league = g.leagueId
            val rendered = evidence.linked[p.id] ?: evidence.visibleArtwork[p.id]
            val day = SportsCalendar.date(p.startMs, zone)
            val note = "${format.format(Date(p.startMs))} | ${clean(league ?: "unknown")} | page=${day in evidence.pages} | shownLogos=${rendered ?: "-"} | ${clean(p.title)}"
            if (SportsDetector.isNonMatchProgramme(p.title)) { add("NON_MATCH", note); continue }
            if (p.id in evidence.linked) {
                if (scope.key.artwork && (rendered ?: 0) < 2) add("MATCHED_EVENT_MISSING_LOGO", note)
                else add("MATCHED_EVENT")
                continue
            }
            if (!scope.key.artwork) { add("ARTWORK_DISABLED"); continue }
            if (league == null) {
                val country = countryArtwork.match(p.title, p.subtitle, p.category)
                val guideCompetition = SportsGuideCompetitions.find(p.title, p.subtitle, p.category)
                val reason = when {
                    country != null && (rendered ?: 0) >= 2 -> "MATCHED_COUNTRY_ARTWORK"
                    country != null && rendered == null -> "NO_CARD_EVIDENCE"
                    country != null && (!snapshot.complete || day in evidence.pending) -> "ARTWORK_PENDING"
                    country != null -> "ARTWORK_NOT_APPLIED"
                    guideCompetition != null -> "GUIDE_COMPETITION_ONLY"
                    SportsArtwork.individualOrOtherSport(p.title) -> "NON_CLUB_DISCIPLINE"
                    else -> "NO_LEAGUE"
                }
                add(reason, if (guideCompetition == null) note else note + " | guide competition: " + guideCompetition.key)
                continue
            }
            val matcher = matchers.getOrPut(league) {
                val local = SportsArtwork.combinedTeams(directory[league]?.teams.orEmpty(), history[league].orEmpty(), league)
                SportsArtwork.diagnosticMatcher(league, SportsArtwork.footballFallback(league, local, pool[league].orEmpty()))
            }
            val title = matcher(p.title)
            val subtitle = p.subtitle?.let(matcher)
            val first = title.art
            val second = subtitle?.art
            if (first != null && second != null &&
                setOf(first.first.id, first.second.id) != setOf(second.first.id, second.second.id)) {
                val sides = listOf(first.first, first.second, second.first, second.second).distinctBy { it.id }
                val candidates = sides.joinToString("; ") { "${it.name.take(80)} [${it.id?.take(64) ?: "no-id"}]" }
                add("AMBIGUOUS", note + " | conflicting public team candidates: " + clean(candidates)); continue
            }
            val art = first ?: second
            if (art == null) {
                if ((rendered ?: 0) >= 2) { add("MATCHED_ARTWORK"); continue }
                val reason = if (title.reason == "AMBIGUOUS" || subtitle?.reason == "AMBIGUOUS") "AMBIGUOUS"
                    else if (SportsArtwork.genericListing(p.title) && p.subtitle.isNullOrBlank()) "GENERIC_LISTING"
                    else title.reason
                val conflicts = (title.conflicts + subtitle?.conflicts.orEmpty()).distinct().take(6)
                val missing = (title.missingCrests + subtitle?.missingCrests.orEmpty()).distinct().take(4)
                val detail = when {
                    reason == "AMBIGUOUS" && conflicts.isNotEmpty() -> note + " | conflicting public team candidates: " + clean(conflicts.joinToString("; "))
                    reason == "NO_LOGO" && missing.isNotEmpty() -> note + " | missing public crests: " + clean(missing.joinToString("; "))
                    else -> note
                }
                add(reason, detail)
                continue
            }
            if (art.first.logoUrl == null || art.second.logoUrl == null) {
                val missing = listOf(art.first, art.second).filter { it.logoUrl == null }
                    .joinToString("; ") { "${it.name.take(80)} [${it.id?.take(64) ?: "no-id"}]" }
                add("NO_LOGO", note + " | missing public crests: " + clean(missing)); continue
            }
            if (rendered != null && rendered < 2) {
                add(if (!snapshot.complete || day in evidence.pending) "ARTWORK_PENDING" else "ARTWORK_NOT_APPLIED", note)
                continue
            }
            if (rendered == null) { add("NO_CARD_EVIDENCE", note); continue }
            if (!scope.key.scores || p.stopMs <= now) { add("MATCHED_ARTWORK"); continue }
            if (SportsArtwork.datedReplay(p.title, p.startMs) || SportsArtwork.replay(p.title, p.subtitle)) {
                add("REPLAY_ARTWORK"); continue
            }
            val pair = fixtures[league].orEmpty().filter { game ->
                val home = game.home ?: return@filter false
                val away = game.away ?: return@filter false
                game.timeValid && ((sameSide(art.first, home, league) && sameSide(art.second, away, league)) ||
                    (sameSide(art.first, away, league) && sameSide(art.second, home, league)))
            }
            val late = (Leagues.byId(league)?.lateMin ?: 30) * 60_000L
            val near = pair.any { p.startMs in (it.startMs - 120 * 60_000L)..(it.startMs + late) && p.stopMs > it.startMs + 20 * 60_000L }
            when {
                pair.isEmpty() -> add("NO_EVENT_IN_CACHE", note)
                !near -> add("TIME_MISMATCH", note)
                else -> add("NO_CONFIRMED_LINK", note)
            }
        }
        for (e in excluded) add("NON_MATCH")
        return buildString {
            appendLine("Tiviate sports matching diagnostics v1")
            appendLine("App version: " + app.tiviate.BuildConfig.VERSION_NAME)
            appendLine("Sports metadata: " + SportsRuntimeMetadata.status)
            appendLine("Reviewed artwork ID pairs: " + SportsArtworkIdentity.reviewedCount)
            appendLine("Build commit: " + app.tiviate.BuildConfig.GIT_REVISION)
            appendLine("Build type: " + app.tiviate.BuildConfig.BUILD_TYPE + "; tracked working tree: " + app.tiviate.BuildConfig.GIT_TRACKED_STATE)
            appendLine("Created: ${format.format(Date(now))}")
            appendLine("Catalogue complete: ${snapshot.complete}; visible indexed rows: ${rows.size}")
            appendLine("Sports shows: $shows (separate playable EPG category; not included in match diagnostics)")
            appendLine("Scores: ${scope.key.scores}; artwork: ${scope.key.artwork}; KHL source allowed: ${scope.key.khl}; NHL: ${scope.key.nhl}; Match TV: ${scope.key.matchTv}; Championat: ${scope.key.championat}")
            appendLine("Window: -${scope.key.pastDays} / +${scope.key.futureDays} days; zone: ${scope.key.zone}")
            appendLine("Available pages: ${evidence.pages.joinToString()}; pending/failed: ${evidence.pending.joinToString()}")
            appendLine("League directories: ${directory.size}/$leagueCount (max 96); history: ${history.size} (max 64)")
            appendLine("Excluded shows: ${if (snapshot.excludedObserved) "sample from current scan, up to 500" else "not sampled on disk restore; no extra EPG scan"}")
            appendLine("GUIDE_COMPETITION_ONLY means the EPG identifies a competition but no confirmed metadata mapping is assigned; not a score or crest match.")
            appendLine("MATCHED_COUNTRY_ARTWORK means an exact country-scoped team pair has two crest references; competition and fixture remain unknown.")
            appendLine("ARTWORK_PENDING means matching crests exist in cache, but the guide or day page is still pending. It is not a confirmed rendering defect.")
            appendLine("GENERIC_LISTING is a broadcast title without team identities; it remains playable. NON_MATCH includes only a bounded sample of excluded shows.")
            appendLine("Reasons describe cached evidence, not proof of provider coverage. TIME_MISMATCH means same pair exists in cache but no compatible start time; may be a different fixture. NO_TEAM includes unsupported title formats. shownLogos counts stored image references, not successful image downloads.")
            appendLine("AMBIGUOUS may include up to six conflicting public provider team names/IDs; these are not channel or playlist IDs.")
            appendLine("No stream URLs, credentials, channel names, playlist IDs, scores or EPG descriptions are intentionally exported. Review titles before sharing.")
            appendLine()
            counts.forEach { (k, n) -> appendLine("$k=$n") }
            appendLine()
            appendLine("Details (first $limit, on-air and upcoming first):")
            details.forEach { appendLine(it) }
            appendLine()
            appendLine("Excluded programme sample (separate from detail limit):")
            excluded.forEach { appendLine("NON_MATCH | " + format.format(Date(it.startMs)) + " | " + clean(it.title)) }
        }
    }
}
