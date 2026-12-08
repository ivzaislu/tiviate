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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Activity-scoped producer of materialized cards. Only the current three days, archive and
 * the selected distant date are resident. Selecting a date only reads an already materialized page.
 */
internal class SportsCardsRepository(
    private val db: TiviateDatabase, private val settings: SettingsStore,
    private val catalog: SportsCatalog, private val scores: SportsScores,
    root: File, private val syncBusy: () -> Boolean, private val context: Context,
) {
    private val store = SportsCardStore(root)
    private val diskLock = Mutex()
    private val mutable = MutableStateFlow<SportsCardsState?>(null)
    val state: StateFlow<SportsCardsState?> = mutable.asStateFlow()
    private val selected = MutableStateFlow(0)
    private var job: Job? = null
    private var loader: Job? = null
    private val prefetched = LinkedHashSet<String>()
    // Public metadata only; carry it across successive partial snapshots of the same scope.
    private class Metadata(val key: SportsCardKey, val stamp: String) {
        var directory = emptyMap<String, LeagueArtwork>()
        var history = emptyMap<String, List<Game>>()
    }

    fun selectDay(offset: Int) { selected.value = offset.coerceIn(-14, 14) }
    private fun date() = SportsCalendar.date(System.currentTimeMillis())
    private fun resident(scope: SportsCardsState): Set<String> =
        setOf(SportsCalendar.ARCHIVE, SportsCalendar.day(scope.date, -1), scope.date,
            SportsCalendar.day(scope.date, 1),
            SportsCalendar.day(scope.date, selected.value.coerceIn(-scope.key.pastDays, scope.key.futureDays)))
    private fun same(a: SportsCardsState?, b: SportsCardsState) =
        a != null && a.key == b.key && a.stamp == b.stamp && a.date == b.date

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            SportsRuntimeMetadata.load(context)
            val keys = settings.settings.map { SportsCardKey.of(it) }.distinctUntilChanged()
            // Invalidate immediately on channel/group/profile changes; all restored sources are checked again.
            val changes = db.invalidationTracker.createFlow("channel", "group_pref", "kids_group", "playlist")
                .onEach { mutable.value = null }
            var metadata: Metadata? = null
            combine(keys, catalog.state, changes) { key, snap, _ -> key to snap }.collectLatest { (key, snap) ->
                if (snap == null || key.playlist != snap.playlistId || key.profile != snap.profileId) {
                    mutable.value = null
                    metadata = null
                    return@collectLatest
                }
                val cache = metadata?.takeIf { it.key == key && it.stamp == snap.stamp }
                    ?: Metadata(key, snap.stamp).also { metadata = it }
                while (currentCoroutineContext().isActive) {
                    try { produce(key, snap, cache); break }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { SportsDiagnostics.failure("cards", "produce", e); delay(5_000) }
                }
            }
        }
        loader = scope.launch(Dispatchers.IO) {
            combine(mutable.map { it?.copy(pages = emptyMap()) }.distinctUntilChanged(), selected) { key, offset ->
                key to offset
            }.collectLatest { (key, offset) ->
                if (key == null) return@collectLatest
                mutable.update { current ->
                    if (same(current, key)) current!!.copy(pages = current.pages.filterKeys { it in resident(key) }) else current
                }
                val page = SportsCalendar.day(key.date, offset.coerceIn(-key.key.pastDays, key.key.futureDays))
                if (mutable.value?.pages?.containsKey(page) == true || catalog.state.value?.complete != true) return@collectLatest
                restore(key, page)
            }
        }
    }
    fun stop() { job?.cancel(); loader?.cancel(); job = null; loader = null; mutable.value = null }

    /** Explicit export only: existing catalogue, cached metadata and materialized pages. No network or EPG query. */
    suspend fun diagnosticReport(): String = withContext(Dispatchers.IO) {
        val key = SportsCardKey.of(settings.settings.first())
        val scope = mutable.value ?: error("No sports cards")
        val snapshot = catalog.state.value ?: error("No sports catalogue")
        check(scope.key == key && scope.stamp == snapshot.stamp && scope.date == date())
        val pid = key.playlist ?: error("No active playlist")
        val allowed = visible(pid, snapshot.games.flatMap { it.channels }.map { it.id } +
            snapshot.excluded.flatMap { it.channelIds })
        val visibleRows = snapshot.games.filter { g -> g.channels.any { allowed[it.id]?.stableKey == it.stableKey } }
        val rows = visibleRows.filterNot { it.isShow }
        val shows = visibleRows.count { it.isShow }
        val now = System.currentTimeMillis()
        val leagues = rows.sortedBy { kotlin.math.abs(it.programme.startMs - now) }.mapNotNull { it.leagueId }.distinct()
        val directory = if (key.artwork) scores.teamArtwork(leagues.take(96), cachedOnly = true, open = false) else emptyMap()
        val history = if (key.artwork) scores.guideHistory(leagues.take(64), cachedOnly = true, open = false) else emptyMap()
        val evidence = SportsReportEvidence()
        for (page in (listOf(SportsCalendar.ARCHIVE) + SportsCalendar.offsets(key.pastDays, key.futureDays)
            .map { SportsCalendar.day(scope.date, it) }).distinct()) {
            currentCoroutineContext().ensureActive()
            val data = scope.pages[page] ?: read(scope, page)
            if (data != null) evidence.add(page, data)
        }
        check(current(scope) && catalog.state.value === snapshot) { "Sports catalogue changed; retry export" }
        val text = withContext(Dispatchers.Default) {
            SportsReport.build(snapshot, scope, rows, snapshot.excluded.filter { e -> e.channelIds.any { it in allowed } },
                directory, history, evidence, leagues.size, System.currentTimeMillis(), shows)
        }
        check(current(scope) && catalog.state.value === snapshot) { "Sports catalogue changed; retry export" }
        text
    }

    private suspend fun visible(pid: Long, ids: List<Long>): Map<Long, ChannelEntity> {
        if (db.playlists().get(pid)?.enabled != true) return emptyMap()
        return ids.distinct().chunked(800).flatMap { db.channels().sportsChannels(pid, it) }.associateBy { it.id }
    }
    private suspend fun current(scope: SportsCardsState): Boolean =
        SportsCardKey.of(settings.settings.first()) == scope.key &&
            catalog.state.value?.stamp == scope.stamp && date() == scope.date &&
            same(mutable.value, scope)

    private suspend fun read(scope: SportsCardsState, page: String, publicFallback: Boolean = false): PreparedSportsPage? {
        val pid = scope.key.playlist ?: return null
        return diskLock.withLock { store.read(scope, page, publicFallback) { ids -> visible(pid, ids) } }
    }
    private suspend fun restore(scope: SportsCardsState, page: String): Boolean {
        val restored = read(scope, page) ?: return false
        currentCoroutineContext().ensureActive()
        if (!current(scope)) return false
        mutable.update { state ->
            if (same(state, scope) && page in resident(scope) && page !in state!!.pages)
                state.copy(pages = state.pages + (page to restored)) else state
        }
        return true
    }

    private suspend fun publish(scope: SportsCardsState, page: String, data: PreparedSportsPage,
        complete: Boolean, previous: PreparedSportsPage? = null) {
        val pid = scope.key.playlist ?: return
        if (db.playlists().get(pid)?.enabled != true) { mutable.value = null; return }
        val allowed = visible(pid, data.events.flatMap { it.channels }.map { it.id })
        val now = System.currentTimeMillis()
        val safe = data.copy(events = data.events.mapNotNull {
            it.visibleSources(allowed, now, scope.key.catchupGuess, scope.key.pastDays)
        })
        currentCoroutineContext().ensureActive()
        if (!current(scope)) return
        val old = mutable.value?.pages?.get(page) ?: previous
        mutable.update { state ->
            if (same(state, scope) && page in resident(scope))
                state!!.copy(pages = state.pages.filterKeys { it in resident(scope) } + (page to safe))
            else state
        }
        if (scope.key.championat && page != SportsCalendar.ARCHIVE && old != safe) {
            val count = safe.events.count { it.board?.game?.id?.startsWith("championat:") == true }
            val art = safe.events.count { event -> event.displayTeams.any { it.logoUrl?.contains("img.championat.com/") == true } }
            SportsDiagnostics.info("Championat cards page=$page events=$count artwork=$art total=${safe.events.size} resident=${page in resident(scope)} complete=$complete")
        }
        if (complete) diskLock.withLock {
            if (current(scope) && (old != safe || !store.hasCurrentPage(scope, page))) {
                store.write(scope, page, safe)
                store.prune(scope)
            }
        }
    }

    /** Old EPG generations may contribute only public results; never guide titles or old playback links. */
    private fun retainPublic(data: PreparedSportsPage, old: PreparedSportsPage?, now: Long): PreparedSportsPage {
        val keys = data.events.mapTo(HashSet()) { it.key }
        // A provider switch must not retain a second copy of the same fixture.
        val freshByLeague = data.events.mapNotNull { it.board?.game }.groupBy { it.league }
        fun sameFixture(a: Game, b: Game): Boolean {
            if (a.league != b.league || kotlin.math.abs(a.startMs - b.startMs) > 2 * 3_600_000L) return false
            fun source(id: String) = id.substringBefore(':').takeIf { ':' in id } ?: "espn"
            if (source(a.id) == source(b.id)) return false
            fun sameSide(x: app.tiviate.core.sports.Side?, y: app.tiviate.core.sports.Side?) =
                x != null && y != null && SportsArtwork.aliasKeys(x, a.league).any { it in SportsArtwork.aliasKeys(y, a.league) }
            return sameSide(a.home, b.home) && sameSide(a.away, b.away)
        }
        val retained = old?.events.orEmpty().filter {
            it.board != null && it.key !in keys && freshByLeague[it.board.game.league].orEmpty().none { fresh -> sameFixture(it.board.game, fresh) } && (it.state == app.tiviate.core.sports.GameState.POST ||
                it.state == app.tiviate.core.sports.GameState.PRE && (!it.timeValid || it.startMs >= now))
        }.map { it.copy(board = it.board!!.copy(channels = emptyList())) }
        return data.copy(events = data.events + retained)
    }

    private suspend fun produce(key: SportsCardKey, snapshot: SportsCatalogSnapshot, metadata: Metadata) {
        val pid = snapshot.playlistId
        if (db.playlists().get(pid)?.enabled != true) { mutable.value = null; return }
        var builder = SportsCardBuilder()
        // One grouping for this EPG generation, not one full guide scan per day.
        val byDate = withContext(Dispatchers.Default) {
            val format = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
            snapshot.games.groupBy { format.format(java.util.Date(it.programme.startMs)) }
        }
        fun dayGuide(now: Long, scope: SportsCardsState, offset: Int, s: AppSettings): SportsNow {
            val day = SportsCalendar.day(scope.date, offset)
            val rows = byDate[day].orEmpty()
            val live = if (offset == 0) rows + byDate[SportsCalendar.day(scope.date, -1)].orEmpty()
                else emptyList()
            return SportsNow(
                live.filter { it.programme.startMs <= now && it.programme.stopMs > now }.sortedBy { it.programme.startMs },
                rows.filter { it.programme.startMs > now }.sortedBy { it.programme.startMs },
                rows.asSequence().filter { it.programme.stopMs <= now }.mapNotNull { g ->
                    val p = g.programme
                    val channels = g.channels.filter { sportsArchiveAvailable(it, p.startMs, p.stopMs, now,
                        s.catchupGuess, key.pastDays) }
                    if (channels.isEmpty()) null else g.copy(channels = channels)
                }.sortedByDescending { it.programme.startMs }.toList(),
            )
        }
        var scope = SportsCardsState(key, snapshot.stamp, date())
        val offsets = SportsCalendar.offsets(key.pastDays, key.futureDays)
        // Every second pass is today; all other dates rotate fairly. No navigation-triggered HTTP burst.
        val dayOrder = offsets.filter { it != 0 }.flatMap { listOf(0, it) }
        var turn = 0
        var directory = metadata.directory
        var history = metadata.history
        var initial = true
        var pendingToday = false
        var lastEarlyDirectoryAt = 0L
        var lastPartialBoardAt = 0L
        val initialized = HashSet<String>()
        suspend fun earlyChampionat(s: AppSettings, scope: SportsCardsState, network: Boolean) {
            if (!key.scores || !key.championat) return
            val now = System.currentTimeMillis()
            val open = catalog.screenOpen
            // One provider refresh at most; all three resident dates use its parsed cache.
            for (offset in listOf(0, -1, 1)) {
                val page = SportsCalendar.day(scope.date, offset)
                val old = mutable.value?.takeIf { same(it, scope) }?.pages?.get(page)
                val board = scores.earlyChampionatBoard(pid, offset, open, refresh = network && offset == 0) ?: continue
                val guide = withContext(Dispatchers.Default) { dayGuide(now, scope, offset, s) }
                val data = withContext(Dispatchers.Default) {
                    builder.build(s, offset, false, guide, board, directory, history, true, false)
                }
                // Keep stable finished and future results through incomplete refreshes.
                // retainPublic excludes old LIVE events and expired scheduled events.
                publish(scope, page, retainPublic(data, old, now), snapshot.complete, old)
            }
        }
        suspend fun earlyArtwork(s: AppSettings, scope: SportsCardsState, network: Boolean) {
            if (!key.artwork) return
            val page = mutable.value?.takeIf { same(it, scope) }?.pages?.get(scope.date) ?: return
            val ids = sportsStartupLeagues(page.events)
            if (ids.isEmpty()) return
            val started = android.os.SystemClock.elapsedRealtime()
            // Cache first; during a running playlist/EPG sync only one light directory request is
            // allowed when Sports is on screen. Never run history or broad scoreboards in this path.
            val busy = syncBusy()
            val fetch = network && (!busy || catalog.screenOpen)
            val requested = if (fetch && busy) 1 else 2
            val result = scores.teamArtwork(ids, cachedOnly = !fetch, open = catalog.screenOpen,
                directoryOnly = true, maxDirectoryRequests = requested)
            directory = (directory + result).entries.toList().takeLast(96).associate { it.toPair() }
            metadata.directory = directory
            val decorated = withContext(Dispatchers.Default) {
                builder.decorate(s, "0", page, directory, history)
            }
            publish(scope, scope.date, decorated, snapshot.complete, page)
            SportsDiagnostics.info("cards early artwork complete=${snapshot.complete} busy=$busy network=$fetch leagues=${ids.size} directories=${result.size} matched=${decorated.events.count { it.guideArt != null }} elapsedMs=${android.os.SystemClock.elapsedRealtime() - started}")
            if (fetch && !busy && !catalog.screenOpen) prefetch(decorated)
        }
        while (currentCoroutineContext().isActive) {
            val s = settings.settings.first()
            if (SportsCardKey.of(s) != key || catalog.state.value?.stamp != scope.stamp) return
            if (scope.date != date()) {
                scope = SportsCardsState(key, snapshot.stamp, date())
                mutable.value = null
                builder = SportsCardBuilder()
                initialized.clear(); turn = 0; initial = true
                lastEarlyDirectoryAt = 0L; lastPartialBoardAt = 0L
            }
            if (initial) {
                val previous = mutable.value?.takeIf { it.key == scope.key && it.date == scope.date }
                val retained = previous?.takeIf { same(it, scope) }
                mutable.value = retained ?: scope
                if (snapshot.complete) {
                    diskLock.withLock { store.prune(scope) }
                    for (page in listOf(scope.date, SportsCalendar.ARCHIVE,
                        SportsCalendar.day(scope.date, -1), SportsCalendar.day(scope.date, 1))) {
                        if (restore(scope, page)) initialized += page
                    }
                }
                val now = System.currentTimeMillis()
                // Prioritize EPG cards immediately. Distant date pages are filled in the background below.
                for (offset in listOf(0, -1, 1)) {
                    val page = SportsCalendar.day(scope.date, offset)
                    if (page in initialized) continue
                    val board = if (key.scores && key.championat)
                        scores.earlyChampionatBoard(pid, offset, catalog.screenOpen) else null
                    val data = withContext(Dispatchers.Default) {
                        builder.build(s, offset, false, dayGuide(now, scope, offset, s), board,
                            directory, history, s.sportsScores, false)
                    }
                    val saved = previous?.pages?.get(page) ?: if (snapshot.complete && key.scores)
                        read(scope, page, publicFallback = true) else null
                    publish(scope, page, retainPublic(data, saved, now), snapshot.complete)
                    initialized += page
                }
                if (SportsCalendar.ARCHIVE !in initialized) {
                    val data = withContext(Dispatchers.Default) {
                        builder.build(s, 0, true, snapshot.at(now, s.catchupGuess, key.pastDays), null,
                            directory, history, false, false)
                    }
                    publish(scope, SportsCalendar.ARCHIVE, data, snapshot.complete)
                    initialized += SportsCalendar.ARCHIVE
                }
                // Today is already visible. Enrich it before touching history, far dates or
                // broad scoreboards. A partial guide is enough to recognize its competitions.
                if (key.championat && key.scores && (catalog.screenOpen || !syncBusy())) {
                    earlyChampionat(s, scope, network = true)
                    lastPartialBoardAt = System.currentTimeMillis()
                }
                if (key.artwork) {
                    earlyArtwork(s, scope, network = false)
                    earlyArtwork(s, scope, network = true)
                    lastEarlyDirectoryAt = System.currentTimeMillis()
                }
                if (!snapshot.complete) {
                    initial = false
                    continue
                }
                if (key.artwork && !syncBusy()) {
                    val chosen = snapshot.games.mapNotNull { it.leagueId }.distinct()
                    val ids = (listOf(Leagues.KHL, Leagues.RPL).filter { it in chosen } + chosen +
                        SportsScores.followed(s).map { it.league }).distinct().take(96)
                    directory = (directory + scores.teamArtwork(ids, cachedOnly = true, open = false)).entries.toList().takeLast(96).associate { it.toPair() }
                    metadata.directory = directory
                }
                // Prepare the remaining EPG day pages in bounded portions before slow API rotation.
                // Valid persisted pages are reused, without constructing their cards again.
                for (offset in offsets.filter { it !in -1..1 }) {
                    // Do not block early score publication on a new playlist sync. The
                    // regular rotation fills remaining pages once the database is idle.
                    if (syncBusy()) break
                    val page = SportsCalendar.day(scope.date, offset)
                    if (page !in resident(scope) && diskLock.withLock { store.hasCurrentPage(scope, page) }) {
                        initialized += page
                        continue
                    }
                    if (restore(scope, page)) { initialized += page; continue }
                    val data = withContext(Dispatchers.Default) {
                        builder.build(s, offset, false, dayGuide(now, scope, offset, s), null,
                            directory, history, s.sportsScores, false)
                    }
                    val saved = if (key.scores) read(scope, page, publicFallback = true) else null
                    publish(scope, page, retainPublic(data, saved, now), true)
                    initialized += page
                    delay(40)
                }
                initial = false
            }
            // A partial catalogue is published several times during a long scan. Keep its
            // current cards alive and enrich them; do not make metadata wait for complete=true.
            if (!snapshot.complete) {
                val now = System.currentTimeMillis()
                val open = catalog.screenOpen
                try {
                    if (key.championat && key.scores && (open || !syncBusy()) &&
                        now - lastPartialBoardAt >= (if (open) 30_000L else 60_000L)) {
                        earlyChampionat(s, scope, network = true)
                        lastPartialBoardAt = System.currentTimeMillis()
                    }
                    if (key.artwork && now - lastEarlyDirectoryAt >= (if (open) 30_000L else 60_000L)) {
                        earlyArtwork(s, scope, network = true)
                        lastEarlyDirectoryAt = System.currentTimeMillis()
                    }
                    if (!key.championat && !syncBusy() && key.scores && now - lastPartialBoardAt >= (if (open) 30_000L else 60_000L)) {
                        val guide = withContext(Dispatchers.Default) { dayGuide(now, scope, 0, s) }
                        val old = mutable.value?.pages?.get(scope.date)
                        val priority = old?.let { sportsStartupLeagues(it.events) }.orEmpty()
                        val board = scores.boardForOffset(pid, 0, priority = priority, open = open)
                        val data = withContext(Dispatchers.Default) {
                            builder.build(s, 0, false, guide, board, directory, history, true, board?.failed == true)
                        }
                        publish(scope, scope.date, retainPublic(data, old, now), false)
                        lastPartialBoardAt = System.currentTimeMillis()
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { SportsDiagnostics.failure("cards", "early metadata", e) }
                delay(if (open) 5_000 else 15_000)
                continue
            }
            if (syncBusy()) {
                // Even a complete cached index may coexist with a long-running playlist sync.
                if (catalog.screenOpen && key.championat && key.scores &&
                    System.currentTimeMillis() - lastPartialBoardAt >= 30_000L) {
                    earlyChampionat(s, scope, network = true)
                    lastPartialBoardAt = System.currentTimeMillis()
                }
                if (catalog.screenOpen && key.artwork && System.currentTimeMillis() - lastEarlyDirectoryAt >= 30_000L) {
                    earlyArtwork(s, scope, network = true)
                    lastEarlyDirectoryAt = System.currentTimeMillis()
                }
                delay(2_000); continue
            }
            val now = System.currentTimeMillis()
            val day = dayOrder[turn++ % dayOrder.size]
            val page = SportsCalendar.day(scope.date, day)
            val guide = withContext(Dispatchers.Default) { dayGuide(now, scope, day, s) }
            val guideIds = (guide.onNow + guide.later + guide.archive).mapNotNull { it.leagueId }.distinct()
            val priority = (listOf(Leagues.KHL, Leagues.RPL).filter { it in guideIds } + guideIds).distinct()
            val open = catalog.screenOpen
            try {
                val old = mutable.value?.pages?.get(page) ?: read(scope, page, publicFallback = key.scores)
                val board = if (key.scores) scores.boardForOffset(pid, day, priority = priority, open = open)
                    else null
                if (day == 0) pendingToday = board?.pending == true
                var data = withContext(Dispatchers.Default) {
                    builder.build(s, day, false, guide, board, directory, history,
                        board?.pending == true, board?.failed == true)
                }
                // Keep known finished results and future fixtures through incomplete/failed refreshes.
                // Do not keep old LIVE scores or old channel identities when a source cannot be checked.
                if (board?.pending == true || board?.failed == true) {
                    data = retainPublic(data, old, now)
                }
                publish(scope, page, data, true, old)
                if (key.artwork && !syncBusy()) {
                    val ids = (priority + SportsScores.followed(s).map { it.league } +
                        board?.leagues.orEmpty().map { it.first.id }).distinct().take(96)
                    directory = (directory + scores.teamArtwork(ids, open = open)).entries.toList().takeLast(96).associate { it.toPair() }
                    metadata.directory = directory
                    // Publish crests immediately; a slow history batch must not delay them.
                    val withCrests = withContext(Dispatchers.Default) {
                        builder.decorate(s, day.toString(), data, directory, history)
                    }
                    publish(scope, page, withCrests, true, data)
                    if (page in resident(scope) && !open) prefetch(withCrests)
                    if (!syncBusy() && (day == 0 || history.isEmpty())) {
                        val historical = snapshot.games.mapNotNull { it.leagueId }.distinct().take(64)
                        history = scores.guideHistory(historical, open = open)
                        metadata.history = history
                    }
                    val decorated = withContext(Dispatchers.Default) {
                        builder.build(s, day, false, guide, board, directory, history,
                            board?.pending == true, board?.failed == true)
                    }
                    val fresh = decorated.events.mapTo(HashSet()) { it.key }
                    val merged = decorated.copy(events = decorated.events + data.events.filter { it.key !in fresh })
                    publish(scope, page, merged, true, data)
                    if (page in resident(scope)) prefetch(merged)
                }
                if (day == 0 && !syncBusy()) {
                    val archive = withContext(Dispatchers.Default) {
                        builder.build(s, 0, true, snapshot.at(System.currentTimeMillis(), s.catchupGuess, key.pastDays),
                            null, directory, history, false, false)
                    }
                    publish(scope, SportsCalendar.ARCHIVE, archive, true)
                    if (key.artwork && open) prefetch(archive)
                }
                if (!open && !syncBusy() && turn % 4 == 0) scores.warmWindow(priority)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { SportsDiagnostics.failure("cards", day.toString(), e) }
            delay(if (open && pendingToday) 5_000 else if (open) 15_000 else 30_000)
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
