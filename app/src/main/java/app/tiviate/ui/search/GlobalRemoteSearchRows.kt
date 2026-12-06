package app.tiviate.ui.search

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tiviate.data.LibraryRepository
import app.tiviate.data.catalog.*
import app.tiviate.data.sync.SyncException
import app.tiviate.ui.LocalGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

internal class OnlineSearchHit(
    val target: GlobalVodTarget,
    val session: RemoteVodSession,
    val entry: VodCatalogEntry.Title,
    val key: String,
)

internal class OnlineSearchResults(
    val hits: List<OnlineSearchHit>,
    val loading: Boolean,
    val incomplete: Boolean,
    val advance: (() -> Unit)?,
    val retry: (() -> Unit)?,
)

private class SearchLane(
    val hits: List<OnlineSearchHit> = emptyList(),
    val loading: Boolean = false,
    val incomplete: Boolean = false,
    val advance: (() -> Unit)? = null,
    val retry: (() -> Unit)? = null,
)

/** Only data and request state. The original Movies & Series result row renders every hit. */
@Composable
internal fun rememberOnlineSearchResults(
    query: String,
    targets: List<GlobalVodTarget>,
    local: List<GlobalVodLocalHit>,
): OnlineSearchResults {
    val permits = remember { Semaphore(2) }
    var ready by remember(query) { mutableStateOf(false) }
    LaunchedEffect(query) { delay(400); ready = true }
    val lanes = mutableListOf<SearchLane>()
    if (ready) {
        for (target in targets) key(target.key, target.playlist.url, target.playlist.xtreamUser,
            target.playlist.xtreamPass, target.playlist.userAgent, target.kinds, query) {
            lanes += rememberLane(target, query, permits)
        }
    }
    val available = lanes.firstOrNull { it.advance != null }
    val failures = lanes.filter { it.retry != null }
    return OnlineSearchResults(
        lanes.flatMap { it.hits }.filterNot { GlobalVodSearch.alreadyLocal(it.target, it.entry, local) },
        (!ready && targets.isNotEmpty()) || lanes.any { it.loading },
        lanes.any { it.incomplete },
        available?.advance,
        if (failures.isEmpty()) null else ({ failures.forEach { it.retry?.invoke() } }),
    )
}

@Composable
private fun rememberLane(target: GlobalVodTarget, query: String, permits: Semaphore): SearchLane {
    val graph = LocalGraph.current
    val marks by remember(target.playlist.id) {
        graph.db.vod().marks(target.playlist.id, LibraryRepository.HIDDEN_GROUP)
    }.collectAsStateWithLifecycle(null)
    val hidden = marks ?: return SearchLane(loading = true)
    val kinds = GlobalVodSearch.allowedKinds(target, hidden.map { it.itemKey })
    if (kinds.isEmpty()) return SearchLane(incomplete = true)
    return key(kinds) { rememberLanePages(target, query, kinds, permits) }
}

@Composable
private fun rememberLanePages(
    target: GlobalVodTarget, query: String, kinds: Set<VodCatalogKind>, permits: Semaphore,
): SearchLane {
    val graph = LocalGraph.current
    val session = remember { runCatching { target.open(graph.library) }.getOrNull() }
    var hits by remember { mutableStateOf<List<OnlineSearchHit>>(emptyList()) }
    var page by remember { mutableStateOf<VodCatalogPage?>(null) }
    var cursor by remember { mutableStateOf<VodCatalogCursor?>(null) }
    var visited by remember { mutableStateOf<Set<String>>(emptySet()) }
    var retry by remember { mutableIntStateOf(0) }
    var step by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(cursor, retry) {
        loading = true
        failed = false
        try {
            val source = session ?: throw SyncException("Provider unavailable")
            val result = permits.withPermit {
                withTimeoutOrNull(15_000L) {
                    cursor?.let { source.page(it) } ?: source.search(query)
                } ?: throw SyncException("Search timed out")
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (page?.let { GlobalVodSearch.samePage(it, result) } == true && cursor != null)
                throw SyncException("Provider repeated a search page")
            val rows = GlobalVodSearch.visible(result, kinds, query)
            val added = rows.mapIndexed { i, entry -> OnlineSearchHit(target, source, entry, "${target.key}:$step:$i") }
            hits = if (cursor == null) added else hits + added
            cursor?.route?.let { visited = visited + it }
            step++
            page = result
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        finally { loading = false }
    }
    val next = page?.next
    val canAdvance = !loading && !failed && next != null && next.route !in visited &&
        next.route != cursor?.route && step < 32 && hits.size < 300
    return SearchLane(
        hits, loading,
        failed || kinds != target.kinds || page?.let { !it.endKnown || it.next != null } == true,
        if (canAdvance) ({ cursor = next }) else null,
        if (failed && !loading) ({ retry++ }) else null,
    )
}
