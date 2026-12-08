package app.tiviate.data

import app.tiviate.core.match.SportsDetector
import app.tiviate.core.xmltv.XmltvProgramme
import app.tiviate.data.db.ChannelEntity
import app.tiviate.data.db.ProgrammeEntity
import app.tiviate.data.db.TiviateDatabase
import app.tiviate.data.db.chunkedIn
import androidx.sqlite.db.SimpleSQLiteQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** A game (or other sport) in the guide and the channels showing it: favourites first, then list order, one per guide channel. */
data class SportsGame(val programme: ProgrammeEntity, val channels: List<ChannelEntity>, val leagueId: String? = null) {
    // Only catalogue-admitted non-match rows are stored as shows; no provider league assigned.
    val isShow: Boolean by lazy { SportsDetector.isNonMatchProgramme(programme.title) }
}

/** Games on now and in the next 12 hours, each by start (a real matchup first among those starting together). */
data class SportsNow(val onNow: List<SportsGame>, val later: List<SportsGame>, val archive: List<SportsGame> = emptyList())

/**
 * Sports from the viewer's own guide (no account, key or online service), on the playlist's visible channels.
 * Kept for five minutes, or until a guide refresh swaps in new programmes.
 */
internal class SportsFinder(private val db: TiviateDatabase, private val clock: () -> Long, private val guideVersion: suspend () -> Long) {

    private class Found(val playlistId: Long, val version: Long, val atMs: Long, val games: List<SportsGame>)

    @Volatile private var cache: Found? = null

    // Callers are screens: the reading and sorting below would hold up the main thread on big lists.
    suspend fun find(playlistId: Long, onPartial: (suspend (SportsNow) -> Unit)? = null): SportsNow = withContext(Dispatchers.Default) {
        val now = clock()
        val version = guideVersion()
        val cached = cache?.takeIf { it.playlistId == playlistId && it.version == version && now - it.atMs < KEEP_MS }?.games
        val started = android.os.SystemClock.elapsedRealtime()
        val games = cached ?: if (onPartial == null) load(playlistId, now, now - WINDOW_MS, now + WINDOW_MS)
        else {
            val current = quickOnAir(playlistId, now)
            SportsDiagnostics.info("guide fastOnAir=${current.size} elapsedMs=${android.os.SystemClock.elapsedRealtime() - started}")
            if (current.isNotEmpty()) onPartial(SportsNow(current, emptyList()))
            // One complete category discovery for the entire window, not two scans of all channels.
            load(playlistId, now, now - WINDOW_MS, now + WINDOW_MS)
        }
        if (cached == null && guideVersion() == version) cache = Found(playlistId, version, now, games)
        SportsDiagnostics.info("guide total=${games.size} cached=${cached != null} elapsedMs=${android.os.SystemClock.elapsedRealtime() - started}")
        SportsNow(
            onNow = games.filter { it.programme.startMs <= now && it.programme.stopMs > now },
            later = games.filter { it.programme.startMs > now && it.programme.startMs < now + WINDOW_MS },
        )
    }

    /** Application-scoped catalogue: narrow reference batches, current sports channels first.
     * Category discovery for ordinary channels uses the existing EPG index, not the whole database.
     */
    suspend fun catalogue(playlistId: Long, now: Long, stamps: List<app.tiviate.data.db.SportsChannelStamp>,
        idle: suspend () -> Unit, publish: suspend (List<SportsGame>) -> Unit,
        pastDays: Int = 7, futureDays: Int = 7,
        onExcluded: ((ProgrammeEntity, List<Long>) -> Unit)? = null): List<SportsGame> = withContext(Dispatchers.Default) {
        val first = quickOnAir(playlistId, now, includeShows = true)
        if (first.isNotEmpty()) publish(first.filterNot { it.isShow }.take(12_000) + first.filter { it.isShow }.take(2_000))
        val floor = SportsCalendar.start(now, -pastDays.coerceIn(1, 14))
        val ceiling = SportsCalendar.start(now, futureDays.coerceIn(1, 14) + 1)
        val byRef = stamps.filter { it.epgRef != null }.groupBy { requireNotNull(it.epgRef) }
        val sportsRefs = byRef.filterValues { rows -> rows.any { SportsDetector.isSportsChannel(it.name, it.groupName) } }.keys
        val ordinaryRefs = byRef.keys - sportsRefs
        val out = LinkedHashMap<Triple<String, Long, Long>, SportsGame>()
        val shows = LinkedHashMap<Triple<String, Long, Long>, SportsGame>()
        fun combined() = out.values.toList() + shows.values
        val categories = HashMap<String, Boolean>()
        suspend fun scan(refs: Collection<String>, sports: Boolean, from: Long, to: Long) {
            for (chunk in refs.chunked(32)) {
                idle()
                val cats = if (sports) emptyList() else db.epg().sportsCategoriesForRefs(chunk, from, to, floor)
                    .filter { categories.getOrPut(it) { SportsDetector.isSportCategory(it.split(SEP)) } }
                if (!sports && cats.isEmpty()) continue
                val rows = (if (sports) listOf(emptyList()) else cats.chunked(800)).flatMap { c ->
                    val categoryClause = if (sports) "" else " AND p.category IN (${c.joinToString { "?" }})"
                    db.epg().programmesRaw(SimpleSQLiteQuery(
                        """SELECT p.id, p.sourceId, p.epgRef, p.startMs, p.stopMs, p.title, p.subtitle,
                           NULL AS description, p.category, NULL AS iconUrl, NULL AS episode, p.generation
                           FROM programme p INDEXED BY index_programme_epgRef_startMs
                           JOIN epg_source s ON s.id = p.sourceId AND p.generation = s.activeGeneration
                           WHERE p.epgRef IN (${chunk.joinToString { "?" }}) AND p.startMs >= ?
                           AND p.startMs < ? AND p.stopMs > ?$categoryClause""",
                        (chunk + listOf<Any>(from, to, floor) + c).toTypedArray()
                    ))
                }.distinctBy { it.id }
                val hits = rows.filter { p ->
                    val category = p.category
                    val isSport = category != null && categories.getOrPut(category) { SportsDetector.isSportCategory(category.split(SEP)) }
                    if (!sports && !isSport) false else {
                        val verdict = SportsDetector.verdict(p.title, category?.split(SEP).orEmpty())
                        val show = verdict == SportsDetector.Verdict.NO &&
                            SportsDetector.isSportsShow(p.title, category?.split(SEP).orEmpty(), sports)
                        if (!show && verdict == SportsDetector.Verdict.NO && onExcluded != null && SportsDetector.isNonMatchProgramme(p.title))
                            onExcluded(p, byRef[p.epgRef].orEmpty().map { it.id }.take(64))
                        show || verdict != SportsDetector.Verdict.NO
                    }
                }
                if (hits.isNotEmpty()) {
                    val ids = hits.map { it.epgRef }.distinct().flatMap { byRef[it].orEmpty() }.map { it.id }.distinct()
                    val channels = ids.chunked(800).flatMap { db.channels().sportsChannels(playlistId, it) }.groupBy { it.epgRef }
                    val games = classify(playlistId, hits, channels, keepSources = true, includeShows = true)
                    for (g in games) {
                        val p = g.programme
                        val k = Triple(SportsDetector.gameKey(p.title), p.startMs, p.stopMs)
                        val target = if (g.isShow) shows else out
                        val old = target[k]
                        if (old != null) target[k] = old.copy(channels = (old.channels + g.channels).distinctBy { it.id }.take(64))
                        else if (target.size < (if (g.isShow) 2_000 else 12_000)) target[k] = g.copy(channels = g.channels.take(64))
                    }
                }
                kotlinx.coroutines.delay(50)
            }
        }
        val nearFrom = maxOf(floor, now - WINDOW_MS)
        val nearTo = minOf(ceiling, now + WINDOW_MS)
        scan(sportsRefs, true, nearFrom, nearTo)
        publish(combined())
        // Current ordinary-channel sports matter more than distant sports-channel history.
        // The category filter and recognition rules are unchanged.
        scan(ordinaryRefs, false, nearFrom, nearTo)
        publish(combined())
        scan(sportsRefs, true, floor, nearFrom)
        scan(sportsRefs, true, nearTo, ceiling)
        publish(combined())
        scan(ordinaryRefs, false, floor, nearFrom)
        scan(ordinaryRefs, false, nearTo, ceiling)
        combined()
    }

    /** A cold start needs only the current programmes of likely sports channels, not a scan of all guide categories. */
    private suspend fun quickOnAir(playlistId: Long, now: Long, includeShows: Boolean = false): List<SportsGame> {
        val started = android.os.SystemClock.elapsedRealtime()
        val channels = db.channels().listRaw(SimpleSQLiteQuery(
            """SELECT c.* FROM channel c WHERE c.playlistId = ? AND c.epgRef IS NOT NULL AND ${ChannelQuery.VISIBLE}
               AND (${CHANNEL_LIKE.joinToString(" OR ") { "c.name LIKE ? OR c.groupName LIKE ?" }})""",
            (listOf<Any>(playlistId) + CHANNEL_LIKE.flatMap { listOf("%$it%", "%$it%") }).toTypedArray()
        ))
        val refs = channels.mapNotNull { it.epgRef }.distinct()
        val selected = android.os.SystemClock.elapsedRealtime()
        val rows = chunkedIn(refs, 800) { chunk ->
            db.epg().programmesRaw(SimpleSQLiteQuery(
                """SELECT p.* FROM programme p INDEXED BY index_programme_epgRef_startMs
                   JOIN epg_source s ON s.id = p.sourceId AND p.generation = s.activeGeneration
                   WHERE p.epgRef IN (${chunk.joinToString { "?" }}) AND p.startMs >= ?
                     AND p.startMs <= ? AND p.stopMs > ?""",
                (chunk + listOf<Any>(now - WINDOW_MS, now, now)).toTypedArray()
            ))
        }.distinctBy { it.id }
        val read = android.os.SystemClock.elapsedRealtime()
        val byRef = channels.groupBy { it.epgRef }
        val result = classify(playlistId, rows, byRef, includeShows = includeShows)
        SportsDiagnostics.info("guide fast refs=${refs.size} rows=${rows.size} channelsMs=${selected - started} programmesMs=${read - selected} classifyMs=${android.os.SystemClock.elapsedRealtime() - read}")
        return result
    }

    private suspend fun load(playlistId: Long, now: Long, from: Long, to: Long): List<SportsGame> {
        val started = android.os.SystemClock.elapsedRealtime()
        // Categories are told apart here: SQL can't fold accents ("Fútbol") or split a programme's several categories.
        val sportCategories = db.epg().categoriesBetween(playlistId, from, to, now).filter { SportsDetector.isSportCategory(it.split(SEP)) }
        val categoriesAt = android.os.SystemClock.elapsedRealtime()
        // 800 categories leave room for the expanded multilingual query under SQLite's 999 (Fire OS 7).
        val rows = sportCategories.chunked(800).ifEmpty { listOf(emptyList()) }
            .flatMap { db.epg().programmesRaw(candidates(playlistId, it, from, to, now)) }
            .distinctBy { it.id }
        val rowsAt = android.os.SystemClock.elapsedRealtime()
        val byRef = chunkedIn(rows.map { it.epgRef }.distinct()) { db.channels().byEpgRefs(playlistId, it) }.groupBy { it.epgRef }
        val channelsAt = android.os.SystemClock.elapsedRealtime()
        val result = classify(playlistId, rows, byRef)
        SportsDiagnostics.info("guide full categories=${sportCategories.size} rows=${rows.size} categoriesMs=${categoriesAt - started} programmesMs=${rowsAt - categoriesAt} channelsMs=${channelsAt - rowsAt} classifyMs=${android.os.SystemClock.elapsedRealtime() - channelsAt}")
        return result
    }

    private suspend fun classify(playlistId: Long, rows: List<ProgrammeEntity>, byRef: Map<String?, List<ChannelEntity>>, keepSources: Boolean = false, includeShows: Boolean = false): List<SportsGame> {
        val favorites = db.favorites().observeKeys(playlistId).first().toSet()
        val order = compareBy<ChannelEntity>({ it.stableKey !in favorites }, { it.sortIndex })
        // A title alone counts on sports channels only: each programme is read once, each channel's name once.
        val sportsChannel = HashMap<Long, Boolean>()
        val hits = rows.mapNotNull { p ->
            val cats = p.category?.split(SEP).orEmpty()
            val verdict = SportsDetector.verdict(p.title, cats)
            if (verdict == SportsDetector.Verdict.NO && !includeShows) return@mapNotNull null
            byRef[p.epgRef].orEmpty()
                .filter {
                    val sportChannel = sportsChannel.getOrPut(it.id) { SportsDetector.isSportsChannel(it.name, it.groupName) }
                    if (verdict == SportsDetector.Verdict.NO) SportsDetector.isSportsShow(p.title, cats, sportChannel)
                    else verdict == SportsDetector.Verdict.YES || sportChannel
                }
                .sortedWith(order).takeIf { it.isNotEmpty() }?.let { p to it }
        }
        // The same game on several guide channels is one game; the best placed channel's programme stands for it.
        return hits.sortedWith(compareBy(order) { it.second.first() })
            .groupBy { (p, _) -> Triple(SportsDetector.gameKey(p.title), p.startMs, if (keepSources) p.stopMs else 0L) }.values
            .map { same -> SportsGame(same.first().first, same.flatMap { it.second }.sortedWith(order)
                .distinctBy { if (keepSources) it.id.toString() else it.epgRef }) }
            // By start; at the same start a real matchup ("A v B") comes before the rest.
            .map { it to SportsDetector.isMatchup(it.programme.title, sportsChannel = true) }
            .sortedWith(compareBy({ it.first.programme.startMs }, { !it.second }))
            .map { it.first }
    }

    /**
     * Step 2: what starts in [from, to) on the playlist's visible channels and runs past [now], with one of the sport
     * [categories], or with a title that may be a game or name a league on a channel that may be a sports one.
     * SportsDetector decides, channel by channel: these words only narrow the rows down.
     */
    private fun candidates(playlistId: Long, categories: List<String>, from: Long, to: Long, now: Long) = SimpleSQLiteQuery(
        """SELECT p.* FROM
           (SELECT DISTINCT c.epgRef FROM channel c WHERE c.playlistId = ? AND c.epgRef IS NOT NULL AND ${ChannelQuery.VISIBLE}) refs
           CROSS JOIN programme p INDEXED BY index_programme_epgRef_startMs
           JOIN epg_source s ON s.id = p.sourceId AND p.generation = s.activeGeneration
           WHERE p.epgRef = refs.epgRef AND p.startMs >= ? AND p.startMs < ? AND p.stopMs > ?
             AND (p.category IN (${categories.joinToString { "?" }}) OR (
               p.epgRef IN (SELECT c.epgRef FROM channel c WHERE c.playlistId = ? AND (${CHANNEL_LIKE.joinToString(" OR ") { "c.name LIKE ? OR c.groupName LIKE ?" }}))
               AND (${TITLE_LIKE.joinToString(" OR ") { "p.title LIKE ?" }})))
           ORDER BY p.startMs""",
        (listOf<Any>(playlistId, from, to, now) + categories + playlistId + CHANNEL_LIKE.flatMap { listOf("%$it%", "%$it%") } + TITLE_LIKE.map { "%$it%" })
            .toTypedArray(),
    )

    private companion object {
        const val WINDOW_MS = 12 * 3_600_000L
        const val KEEP_MS = 5 * 60_000L
        const val SEP = XmltvProgramme.CATEGORY_SEPARATOR
        /** In sports channels' names or groups ("Sky Sports", "ESPN2", "beIN"…). */
        val CHANNEL_LIKE = listOf("sport", "espn", "bein", "dazn", "tsn", "khl",
            "спорт", "Спорт", "СПОРТ", "матч", "Матч", "МАТЧ", "кхл", "КХЛ", "Кхл")
        /** In titles of games ("A v B", "A - B"…) or naming a league. */
        val TITLE_LIKE = listOf(
            " v ", " v. ", " vs ", " vs. ", " @ ", " at ", " x ", " - ", " – ", " — ", " / ", " против ", " Против ",
            "nfl", "nba", "nhl", "mlb", "ufc", "f1", "formula 1", "motogp", "darts", "premier league", "laliga", "la liga",
            "serie a", "bundesliga", "ligue 1", "champions league", "ipl", "khl", "КХЛ", "кхл", "Кхл", "РПЛ", "рпл", "Рпл",
        )
    }
}
