package app.tiviate.data

import android.content.Context
import app.tiviate.core.sports.Game
import app.tiviate.core.sports.Leagues
import app.tiviate.data.db.ChannelEntity
import app.tiviate.data.db.TiviateDatabase
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Activity-scoped producer of materialized cards. The screen only consumes these pages.
 * SQL, network, artwork matching and persistence all run off the main thread.
 */
internal class SportsCardsRepository(
    private val db: TiviateDatabase, private val settings: SettingsStore,
    private val catalog: SportsCatalog, private val scores: SportsScores,
    root: File, private val syncBusy: () -> Boolean, private val context: Context,
) {
    private val store = SportsCardStore(root)
    private val mutable = MutableStateFlow<SportsCardsState?>(null)
    val state: StateFlow<SportsCardsState?> = mutable.asStateFlow()
    private var job: Job? = null
    private val prefetched = LinkedHashSet<String>()

    private fun date() = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            val keys = settings.settings.map { SportsCardKey.of(it) }.distinctUntilChanged()
            // Invalidate before any new work on visibility/profile changes. Even restored channel IDs
            // are re-resolved through the same VISIBLE DAO used by the sports catalogue.
            val changes = db.invalidationTracker.createFlow("channel", "group_pref", "kids_group", "playlist")
                .onEach { mutable.value = null }
            combine(keys, catalog.state, changes) { key, snap, _ -> key to snap }.collectLatest { (key, snap) ->
                if (snap == null || key.playlist != snap.playlistId || key.profile != snap.profileId) {
                    mutable.value = null
                    return@collectLatest
                }
                while (currentCoroutineContext().isActive) {
                    try { produce(key, snap); break }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { SportsDiagnostics.failure("cards", "produce", e); delay(5_000) }
                }
            }
        }
    }
    fun stop() { job?.cancel(); job = null; mutable.value = null }

    private suspend fun visible(pid: Long, ids: List<Long>): Map<Long, ChannelEntity> {
        if (db.playlists().get(pid)?.enabled != true) return emptyMap()
        return ids.distinct().chunked(800).flatMap { db.channels().sportsChannels(pid, it) }.associateBy { it.id }
    }

    private suspend fun publish(scope: SportsCardsState, page: String, data: PreparedSportsPage,
        complete: Boolean) {
        val pid = scope.key.playlist ?: return
        if (db.playlists().get(pid)?.enabled != true) { mutable.value = null; return }
        val allowed = visible(pid, data.events.flatMap { it.channels }.map { it.id })
        val now = System.currentTimeMillis()
        val currentEvents = data.events.mapNotNull { it.visibleSources(allowed, now, scope.key.catchupGuess) }
        val safe = data.copy(events = currentEvents)
        currentCoroutineContext().ensureActive()
        val latest = settings.settings.first()
        if (SportsCardKey.of(latest) != scope.key || catalog.state.value?.stamp != scope.stamp || date() != scope.date) return
        val current = mutable.value?.takeIf { it.key == scope.key && it.stamp == scope.stamp && it.date == scope.date } ?: scope
        if (current.pages[page] != safe) {
            mutable.value = current.copy(pages = current.pages + (page to safe))
            if (complete) store.write(scope, page, safe)
        }
    }

    private suspend fun produce(key: SportsCardKey, snapshot: SportsCatalogSnapshot) {
        val pid = snapshot.playlistId
        if (db.playlists().get(pid)?.enabled != true) { mutable.value = null; return }
        val builder = SportsCardBuilder()
        var scope = SportsCardsState(key, snapshot.stamp, date())
        val dayOrder = listOf(SportsDay.TODAY, SportsDay.YESTERDAY, SportsDay.TODAY, SportsDay.TOMORROW)
        var turn = 0
        val boards = HashMap<SportsDay, SportsBoard?>()
        var directory = emptyMap<String, LeagueArtwork>()
        var history = emptyMap<String, List<Game>>()
        var initial = true
        while (currentCoroutineContext().isActive) {
            val s = settings.settings.first()
            if (SportsCardKey.of(s) != key || catalog.state.value?.stamp != scope.stamp) return
            if (scope.date != date()) {
                scope = SportsCardsState(key, snapshot.stamp, date())
                mutable.value = null
                boards.clear(); directory = emptyMap(); history = emptyMap()
                initial = true
            }
            if (initial) {
                val retained = mutable.value?.takeIf { it.key == key && it.stamp == scope.stamp && it.date == scope.date }
                mutable.value = retained ?: scope
                if (snapshot.complete && retained == null) {
                    for (page in listOf("TODAY", "ARCHIVE", "YESTERDAY", "TOMORROW")) {
                        val restored = store.read(scope, page) { ids -> visible(pid, ids) } ?: continue
                        currentCoroutineContext().ensureActive()
                        val current = mutable.value ?: scope
                        mutable.value = current.copy(pages = current.pages + (page to restored))
                    }
                }
                val guide = withContext(Dispatchers.Default) { snapshot.at(System.currentTimeMillis(), s.catchupGuess) }
                // First installation has no prepared file: publish EPG cards immediately, without awaiting any API.
                for (day in SportsDay.entries.sortedBy { if (it == SportsDay.TODAY) 0 else 1 }) {
                    if (mutable.value?.pages?.containsKey(day.name) != true) {
                        val data = withContext(Dispatchers.Default) {
                            builder.build(s, day, false, guide, null, emptyMap(), emptyMap(), s.sportsScores, false)
                        }
                        publish(scope, day.name, data, snapshot.complete && !s.sportsScores)
                    }
                }
                if (mutable.value?.pages?.containsKey("ARCHIVE") != true) {
                    val data = withContext(Dispatchers.Default) {
                        builder.build(s, SportsDay.TODAY, true, guide, null, emptyMap(), emptyMap(), false, false)
                    }
                    publish(scope, "ARCHIVE", data, snapshot.complete && !key.artwork)
                }
                // Seed the enrichment from the existing parsed disk caches once, not from the network.
                if (key.artwork && !syncBusy()) {
                    val ids = (guide.onNow + guide.later + guide.archive).mapNotNull { it.leagueId }.distinct()
                    val chosen = (listOf(Leagues.KHL, Leagues.RPL).filter { it in ids } + ids +
                        SportsScores.followed(s).map { it.league }).distinct().take(96)
                    directory = scores.teamArtwork(chosen, cachedOnly = true, open = false)
                    history = scores.guideHistory(chosen, cachedOnly = true, open = false)
                }
                initial = false
            }
            if (syncBusy()) { delay(2_000); continue }
            val guide = withContext(Dispatchers.Default) { snapshot.at(System.currentTimeMillis(), s.catchupGuess) }
            val day = dayOrder[turn++ % dayOrder.size]
            val guideIds = (guide.onNow + guide.later + guide.archive).mapNotNull { it.leagueId }.distinct()
            val priority = (listOf(Leagues.KHL, Leagues.RPL).filter { it in guideIds } + guideIds).distinct()
            val open = catalog.screenOpen
            try {
                if (key.scores) {
                    // A single day per pass. The previous materialized page remains visible until ready.
                    boards[day] = scores.board(pid, day, progressive = true, priority = priority, open = open)
                }
                val board = boards[day]
                val data = withContext(Dispatchers.Default) {
                    builder.build(s, day, false, guide, board, directory, history,
                        board?.pending == true, board?.failed == true)
                }
                publish(scope, day.name, data, snapshot.complete)
                if (key.artwork && !syncBusy()) {
                    val ids = (priority + SportsScores.followed(s).map { it.league } +
                        board?.leagues.orEmpty().map { it.first.id }).distinct().take(96)
                    directory = (directory + scores.teamArtwork(ids, open = open)).entries.toList().takeLast(96).associate { it.toPair() }
                    if (!syncBusy() && (day == SportsDay.TODAY || history.isEmpty())) history = scores.guideHistory(priority, open = open)
                    val decorated = withContext(Dispatchers.Default) {
                        builder.build(s, day, false, guide, board, directory, history,
                            board?.pending == true, board?.failed == true)
                    }
                    publish(scope, day.name, decorated, snapshot.complete)
                    prefetch(decorated)
                }
                if (day == SportsDay.TODAY) {
                    val archive = withContext(Dispatchers.Default) {
                        builder.build(s, day, true, guide, null, directory, history, false, false)
                    }
                    publish(scope, "ARCHIVE", archive, snapshot.complete)
                    if (key.artwork && !syncBusy()) prefetch(archive)
                }
                if (!open && !syncBusy() && turn % 2 == 0) scores.warmWindow(priority)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { SportsDiagnostics.failure("cards", day.name, e) }
            // No screen-open refresh burst; all production is bounded and independent of navigation.
            delay(if (open && boards[day]?.pending == true) 5_000 else if (open) 15_000 else 30_000)
        }
    }

    private suspend fun prefetch(page: PreparedSportsPage) {
        val urls = page.events.asSequence().take(20).flatMap { e ->
            (e.displayTeams.mapNotNull { it.logoUrl } + listOfNotNull(e.leagueLogo)).asSequence()
        }.distinct().filterNot { it in prefetched }.take(8).toList()
        for (url in urls) {
            if (syncBusy()) break
            val result = SingletonImageLoader.get(context).execute(ImageRequest.Builder(context).data(url).size(128, 128).build())
            if (result is coil3.request.SuccessResult) {
                prefetched += url
                while (prefetched.size > 256) prefetched.remove(prefetched.first())
            }
            delay(100)
        }
    }
}
