package app.tiviate.ui.library

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.Pager
import androidx.paging.PagingData
import androidx.paging.cachedIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import androidx.paging.PagingConfig
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import app.tiviate.data.LibraryRepository
import app.tiviate.data.catalog.*
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.db.VodSort
import app.tiviate.ui.LocalGraph
import app.tiviate.ui.LocalNavigator
import app.tiviate.ui.Screen
import app.tiviate.data.sync.SyncException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

internal class OnlineTitle(val session: RemoteVodSession, val title: VodCatalogEntry.Title) {
    override fun equals(other: Any?) = other is OnlineTitle && session === other.session && title === other.title
    override fun hashCode() = 31 * System.identityHashCode(session) + System.identityHashCode(title)
}
internal class OnlineGroup(val name: String, val category: VodCatalogEntry.Category, val session: RemoteVodSession, val count: Long?)
internal class OnlineLibraryData(
    val groups: List<OnlineGroup>,
    val sessions: List<RemoteVodSession>,
    val direct: List<OnlineTitle>,
    val hidden: Set<String>,
    val allGroups: List<OnlineGroup>,
    val genreRoutes: Map<String, LibraryFeedRoute>,
    val ready: Boolean,
    val loading: Boolean,
    val failed: Boolean,
    val retry: () -> Unit,
)

/** Only load advertised root categories. Personal rows remain local. */
@Composable
internal fun rememberOnlineLibrary(pid: Long, series: Boolean): OnlineLibraryData? {
    val graph = LocalGraph.current
    val enabled by remember(pid) { graph.playlists.portalOnDemand(pid) }.collectAsStateWithLifecycle(null)
    val playlists by graph.playlists.playlists.collectAsStateWithLifecycle(emptyList())
    val p = playlists.firstOrNull { it.id == pid } ?: return null
    if (enabled != true || p.type !in setOf(PlaylistType.STALKER, PlaylistType.VPORTAL)) return null
    val sessions = remember(pid, p.url, p.xtreamUser, p.xtreamPass, p.userAgent, series) {
        runCatching {
            if (p.type == PlaylistType.VPORTAL) listOfNotNull(graph.library.openRemoteCatalogue(p))
            else if (series) listOfNotNull(graph.library.openStalkerCatalogue(p, true), graph.library.openStalkerCatalogue(p, false))
            else listOfNotNull(graph.library.openStalkerCatalogue(p, false))
        }.getOrDefault(emptyList())
    }
    val marks by remember(pid) { graph.db.vod().marks(pid, LibraryRepository.HIDDEN_GROUP) }.collectAsStateWithLifecycle(null)
    val prefix = if (series) "scat:" else "mcat:"
    val hidden = marks?.filter { it.itemKey.startsWith(prefix) }?.map { it.itemKey.removePrefix(prefix) }?.toSet().orEmpty()
    val summary by remember(pid) { graph.playlists.portalCategorySummary(pid) }.collectAsStateWithLifecycle(null)
    val samples = remember(summary) { summary?.categories?.associateBy { it.key }.orEmpty() }
    var roots by remember(sessions) { mutableStateOf<List<Pair<RemoteVodSession, VodCatalogPage>>>(emptyList()) }
    var loading by remember(sessions) { mutableStateOf(true) }
    var failed by remember(sessions) { mutableStateOf(false) }
    var attempt by remember(sessions) { mutableIntStateOf(0) }
    LaunchedEffect(sessions, attempt) {
        loading = true
        failed = sessions.isEmpty()
        val loaded = mutableListOf<Pair<RemoteVodSession, VodCatalogPage>>()
        for (session in sessions) {
            try {
                val root = withContext(Dispatchers.IO) {
                    if (attempt > 0) session.clearCache()
                    session.root()
                }
                loaded += session to root
                if (!root.endKnown || root.next != null) failed = true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
        }
        if (loaded.isNotEmpty()) roots = loaded
        loading = false
    }
    val kind = if (series) VodCatalogKind.SERIES else VodCatalogKind.MOVIE
    // Wait for hidden group marks before publishing anything from the server.
    val allGroups = remember(roots, marks, samples, kind, p.type) { if (marks == null) emptyList() else roots.flatMap { (session, root) ->
        root.entries.filterIsInstance<VodCatalogEntry.Category>()
            .filter { p.type != PlaylistType.VPORTAL || VPortalCategoryKind.includes(it.title, samples[it.key], kind) }
            .map {
                val sample = samples[it.key]
                // Mixed/unknown groups have no trustworthy per-kind total.
                val count = if (p.type != PlaylistType.VPORTAL ||
                    VPortalCategoryKind.sampledKind(it.title, sample) == kind)
                    sample?.reportedCount ?: it.advertisedCount else null
                OnlineGroup(it.title, it, session, count)
            }
    } }
    val groups = remember(allGroups, hidden) { allGroups.filter { it.name !in hidden } }
    val direct = remember(roots, marks, hidden, kind) { if (marks == null) emptyList() else roots.flatMap { (session, root) ->
        root.entries.filterIsInstance<VodCatalogEntry.Title>()
            .filter { it.kind == kind && it.categoryPath.orEmpty() !in hidden }
            .map { OnlineTitle(session, it) }
    } }
    val genreRoutes = remember(roots, marks, hidden) {
        if (marks == null || hidden.isNotEmpty() || sessions.size != 1) emptyMap()
        else roots.flatMap { (session, root) -> root.genreFilters.map { it.title to LibraryFeedRoute(session, initial = it.cursor) } }.toMap()
    }
    return OnlineLibraryData(groups, if (marks == null) emptyList() else sessions, direct, hidden, allGroups, genreRoutes, marks != null,
        loading || marks == null, failed, { attempt++ })
}

@Composable
internal fun rememberOpenOnlineTitle(): (OnlineTitle, Boolean) -> Unit {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    return { card, play ->
        if (!busy) {
            busy = true
            scope.launch {
                try {
                    val selected = graph.playlists.previewRemoteVod(card.session, card.title)
                    val handle = RemoteTitleHandle(card.session, card.title, selected)
                    when (selected) {
                        is RemoteVodSelection.Movie -> {
                            val row = selected.row
                            if (play) {
                                val saved = graph.playlists.persistRemoteVod(handle) as? RemoteVodSelection.Movie
                                    ?: throw SyncException("Title could not be matched safely. Try again.")
                                val p = graph.playlists.get(row.playlistId) ?: return@launch
                                val pos = graph.db.vod().progress(row.playlistId, LibraryRepository.movieKey(row.streamId))
                                    ?.takeIf { !it.finished }?.positionMs ?: 0
                                nav.push(Screen.VodPlayer(graph.library.moviePlay(p, saved.row, pos)))
                            } else nav.push(Screen.MovieDetails(row.playlistId, row.streamId, handle))
                        }
                        is RemoteVodSelection.Series -> {
                            val row = selected.row
                            if (play) {
                                val p = graph.playlists.get(row.playlistId) ?: return@launch
                                val next = graph.library.seriesPlay(p, row)
                                if (next != null) {
                                    if (graph.playlists.persistRemoteVod(handle) !is RemoteVodSelection.Series)
                                        throw SyncException("Title could not be matched safely. Try again.")
                                    nav.push(Screen.VodPlayer(next))
                                } else nav.push(Screen.SeriesDetails(row.playlistId, row.seriesId, handle))
                            } else nav.push(Screen.SeriesDetails(row.playlistId, row.seriesId, handle))
                        }
                        else -> android.widget.Toast.makeText(context, "Title could not be matched safely. Try again.", android.widget.Toast.LENGTH_SHORT).show()
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { android.widget.Toast.makeText(context, "Title could not be opened.", android.widget.Toast.LENGTH_SHORT).show() }
                finally { busy = false }
            }
        }
    }
}


/** Map only sort options backed by an actual provider route. */
private fun serverSort(sort: Int): String? = when (sort) {
    VodSort.PROVIDER, VodSort.NEWEST -> "added"
    VodSort.NAME -> "name"
    else -> null
}

/** A recent row is only available when the provider has a genuine global added-order route. */
internal fun OnlineLibraryData.recentRoute(): LibraryFeedRoute? {
    if (!ready || hidden.isNotEmpty() || sessions.size != 1) return null
    val session = sessions.single()
    return session.allCursor("added")?.let { LibraryFeedRoute(session, initial = it) }
        ?: groups.singleOrNull { it.name.trim().lowercase(java.util.Locale.ROOT) in setOf("recently added", "newly added", "недавно добавленные", "zuletzt hinzugefügt") }
            ?.let { LibraryFeedRoute(it.session, initial = it.category.cursor) }
}

internal fun OnlineLibraryData.supportsSort(sort: Int, all: Boolean, category: String?): Boolean {
    if (sort == VodSort.PROVIDER) return true
    if (sort == VodSort.NEWEST && all && recentRoute() != null) return true
    val order = serverSort(sort) ?: return false
    if (all) return ready && hidden.isEmpty() && sessions.size == 1 && sessions.single().allCursor(order) != null
    val matched = groups.filter { it.name == category }
    return matched.size == 1 && direct.none { it.title.categoryPath == category } &&
        matched.single().session.sortedCursor(matched.single().category.cursor, order) != null
}

/** Keep the source choice outside the visual components. One group can contain several endpoints. */
@Composable
internal fun rememberOnlineFeed(data: OnlineLibraryData?, all: Boolean, category: String?, query: String = "",
                                sort: Int = VodSort.PROVIDER, genre: String? = null): LibraryFeed? {
    val groups = data?.groups
    val direct = data?.direct
    val sessions = data?.sessions
    val hidden = data?.hidden
    val ready = data?.ready
    val genreRoutes = data?.genreRoutes
    return remember(groups, direct, sessions, hidden, ready, genreRoutes, all, category, query, sort, genre) {
        if (data == null || !data.ready) null
        else {
            val order = serverSort(sort)
            // Use one wildcard stream only when it cannot bypass any hidden group and there is
            // exactly one endpoint. Multiple endpoints have no verified global merge order.
            val global = if (query.isBlank() && all && hidden.isNullOrEmpty() &&
                sessions?.size == 1 && order != null) sessions.single().allCursor(order) else null
            val routes = if (query.isNotBlank()) {
                if (hidden.isNullOrEmpty()) sessions.orEmpty().map { LibraryFeedRoute(it, query = query) }
                else emptyList()
            } else if (all && genre != null && hidden.isNullOrEmpty() && genreRoutes?.containsKey(genre) == true) {
                listOf(requireNotNull(genreRoutes[genre]))
            } else if (sort == VodSort.NEWEST && all && data.recentRoute() != null) {
                listOf(requireNotNull(data.recentRoute()))
            } else if (global != null) {
                listOf(LibraryFeedRoute(requireNotNull(sessions).single(), initial = global))
            } else buildList {
                direct.orEmpty().filter { all || it.title.categoryPath == category }.groupBy { it.session }
                    .forEach { (session, titles) -> add(LibraryFeedRoute(session, fixed = VodCatalogPage(titles.map { it.title }, null, null, true))) }
                groups.orEmpty().filter { all || it.name == category }.forEach {
                    val cursor = if (sort == VodSort.PROVIDER || order == null) it.category.cursor
                        else it.session.sortedCursor(it.category.cursor, order) ?: it.category.cursor
                    add(LibraryFeedRoute(it.session, initial = cursor))
                }
            }
            LibraryFeed(routes).takeIf { it.start() != null }
        }
    }
}

@Composable
internal fun rememberRecentOnlineFeed(data: OnlineLibraryData?): LibraryFeed? {
    val sessions = data?.sessions
    val hidden = data?.hidden
    val ready = data?.ready
    val groups = data?.groups
    return remember(sessions, hidden, ready, groups) {
        data?.recentRoute()?.let { LibraryFeed(listOf(it)) }
    }
}

internal class OnlinePageView(
    val feed: LibraryFeed,
    val pages: LazyPagingItems<RemoteVodRowItem>,
    val canBack: Boolean,
    val back: () -> Unit,
    val folder: (VodCatalogEntry.Category) -> Unit,
    val resume: (VodCatalogCursor) -> Unit,
)

/** Bounded paging window retained only while this navigation entry remains on the back stack. */
internal class OnlinePagesMemory(val initialFeed: LibraryFeed, private val scope: CoroutineScope? = null) {
    var active by mutableStateOf(initialFeed)
    var cursor by mutableStateOf(initialFeed.start())
    var stack by mutableStateOf<List<Pair<LibraryFeed, VodCatalogCursor?>>>(emptyList())
    private var flowKey: List<Any?>? = null
    private var retainedFlow: Flow<PagingData<RemoteVodRowItem>>? = null
    private var pagerScope: CoroutineScope? = null

    fun flow(current: LibraryFeed, start: VodCatalogCursor, kind: VodCatalogKind, hidden: Set<String>): Flow<PagingData<RemoteVodRowItem>> {
        val key = listOf(current, start, kind, hidden)
        if (flowKey == key) retainedFlow?.let { return it }
        pagerScope?.cancel()
        val pages = Pager(PagingConfig(pageSize = 50, initialLoadSize = 50, prefetchDistance = 8,
            enablePlaceholders = false, maxSize = 300)) {
            RemoteVodPagingSource(current, start, null, kind, hidden)
        }.flow
        val child = scope?.let { CoroutineScope(it.coroutineContext + SupervisorJob(it.coroutineContext[Job])) }
        pagerScope = child
        val result = if (child != null) pages.cachedIn(child) else pages
        retainedFlow = result
        flowKey = key
        return result
    }
}

@Composable
internal fun rememberOnlinePages(feed: LibraryFeed?, series: Boolean, hidden: Set<String>,
                                 retained: OnlinePagesMemory? = null): OnlinePageView? {
    if (feed == null) return null
    val memory = retained ?: remember(feed) { OnlinePagesMemory(feed) }
    val start = memory.cursor ?: return null
    val current = memory.active
    val kind = if (series) VodCatalogKind.SERIES else VodCatalogKind.MOVIE
    val pages = remember(memory, current, start, kind, hidden) {
        memory.flow(current, start, kind, hidden)
    }.collectAsLazyPagingItems()
    return OnlinePageView(current, pages, memory.stack.isNotEmpty(), {
        memory.stack.lastOrNull()?.let { (previous, previousCursor) ->
            memory.active = previous; memory.cursor = previousCursor; memory.stack = memory.stack.dropLast(1)
        }
    }, { category ->
        if (memory.stack.size < 16) current.sessionFor(category.cursor)?.let { session ->
            memory.stack = memory.stack + (current to start)
            val nested = LibraryFeed(listOf(LibraryFeedRoute(session, initial = category.cursor)))
            memory.active = nested
            memory.cursor = nested.start()
        }
    }, { next -> memory.cursor = next })
}


/** Keep the existing group chips/drawer; unknown counts are not shown as zero. */
internal fun libraryCategories(
    local: List<app.tiviate.data.db.LibraryCategory>,
    data: OnlineLibraryData?,
): List<app.tiviate.data.db.LibraryCategory> {
    if (data == null) return local
    val names = (data.groups.map { it.name } + data.direct.map { it.title.categoryPath }).distinct()
    return names.map { name ->
        val matching = data.groups.filter { it.name == name }
        val count = if (matching.size == 1 && data.direct.none { it.title.categoryPath == name })
            matching.single().count?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
        else null
        app.tiviate.data.db.LibraryCategory(name, count ?: -1)
    }
}
