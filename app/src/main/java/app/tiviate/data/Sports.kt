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
data class SportsGame(val programme: ProgrammeEntity, val channels: List<ChannelEntity>)

/** Games on now and in the next 12 hours, each by start (a real matchup first among those starting together). */
data class SportsNow(val onNow: List<SportsGame>, val later: List<SportsGame>)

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
            val current = load(playlistId, now, now - WINDOW_MS, now + 1)
            SportsDiagnostics.info("guide onAir=${current.size} elapsedMs=${android.os.SystemClock.elapsedRealtime() - started}")
            onPartial(SportsNow(current, emptyList()))
            current + load(playlistId, now, now + 1, now + WINDOW_MS)
        }
        if (cached == null && guideVersion() == version) cache = Found(playlistId, version, now, games)
        SportsDiagnostics.info("guide total=${games.size} cached=${cached != null} elapsedMs=${android.os.SystemClock.elapsedRealtime() - started}")
        SportsNow(
            onNow = games.filter { it.programme.startMs <= now && it.programme.stopMs > now },
            later = games.filter { it.programme.startMs > now && it.programme.startMs < now + WINDOW_MS },
        )
    }

    private suspend fun load(playlistId: Long, now: Long, from: Long, to: Long): List<SportsGame> {
        // Categories are told apart here: SQL can't fold accents ("Fútbol") or split a programme's several categories.
        val sportCategories = db.epg().categoriesBetween(playlistId, from, to, now).filter { SportsDetector.isSportCategory(it.split(SEP)) }
        // 800 categories leave room for the expanded multilingual query under SQLite's 999 (Fire OS 7).
        val rows = sportCategories.chunked(800).ifEmpty { listOf(emptyList()) }
            .flatMap { db.epg().programmesRaw(candidates(playlistId, it, from, to, now)) }
            .distinctBy { it.id }
        val favorites = db.favorites().observeKeys(playlistId).first().toSet()
        val order = compareBy<ChannelEntity>({ it.stableKey !in favorites }, { it.sortIndex })
        val byRef = chunkedIn(rows.map { it.epgRef }.distinct()) { db.channels().byEpgRefs(playlistId, it) }.groupBy { it.epgRef }
        // A title alone counts on sports channels only: each programme is read once, each channel's name once.
        val sportsChannel = HashMap<Long, Boolean>()
        val hits = rows.mapNotNull { p ->
            val verdict = SportsDetector.verdict(p.title, p.category?.split(SEP).orEmpty())
            if (verdict == SportsDetector.Verdict.NO) return@mapNotNull null
            byRef[p.epgRef].orEmpty()
                .filter { verdict == SportsDetector.Verdict.YES || sportsChannel.getOrPut(it.id) { SportsDetector.isSportsChannel(it.name, it.groupName) } }
                .sortedWith(order).takeIf { it.isNotEmpty() }?.let { p to it }
        }
        // The same game on several guide channels is one game; the best placed channel's programme stands for it.
        return hits.sortedWith(compareBy(order) { it.second.first() })
            .groupBy { (p, _) -> SportsDetector.gameKey(p.title) to p.startMs }.values
            .map { same -> SportsGame(same.first().first, same.flatMap { it.second }.sortedWith(order).distinctBy { it.epgRef }) }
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
