package app.tiviate.ui.library

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tiviate.data.LibraryRepository
import app.tiviate.data.catalog.*
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.ui.LocalGraph
import app.tiviate.ui.LocalNavigator
import app.tiviate.ui.Screen
import app.tiviate.data.sync.SyncException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

internal class OnlineTitle(val session: RemoteVodSession, val title: VodCatalogEntry.Title)
internal class OnlineGroup(val name: String, val category: VodCatalogEntry.Category, val session: RemoteVodSession, val count: Long?)
internal class OnlineLibraryData(
    val groups: List<OnlineGroup>,
    val sessions: List<RemoteVodSession>,
    val direct: List<OnlineTitle>,
    val hidden: Set<String>,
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
    val counts = summary?.categories?.associate { it.key to it.reportedCount }.orEmpty()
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
    val groups = if (marks == null) emptyList() else roots.flatMap { (session, root) ->
        root.entries.filterIsInstance<VodCatalogEntry.Category>()
            .filter { it.title !in hidden }
            .map { OnlineGroup(it.title, it, session, counts[it.key] ?: it.advertisedCount) }
    }
    val direct = if (marks == null) emptyList() else roots.flatMap { (session, root) ->
        root.entries.filterIsInstance<VodCatalogEntry.Title>()
            .filter { it.kind == kind && it.categoryPath.orEmpty() !in hidden }
            .map { OnlineTitle(session, it) }
    }
    return OnlineLibraryData(groups, if (marks == null) emptyList() else sessions, direct, hidden,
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
                    when (val selected = graph.playlists.selectRemoteVod(card.session, card.title)) {
                        is RemoteVodSelection.Movie -> {
                            val row = selected.row
                            if (play) {
                                val p = graph.playlists.get(row.playlistId) ?: return@launch
                                val pos = graph.db.vod().progress(row.playlistId, LibraryRepository.movieKey(row.streamId))
                                    ?.takeIf { !it.finished }?.positionMs ?: 0
                                nav.push(Screen.VodPlayer(graph.library.moviePlay(p, row, pos)))
                            } else nav.push(Screen.MovieDetails(row.playlistId, row.streamId))
                        }
                        is RemoteVodSelection.Series -> {
                            val row = selected.row
                            if (play) {
                                val p = graph.playlists.get(row.playlistId) ?: return@launch
                                val next = graph.library.seriesPlay(p, row)
                                if (next != null) nav.push(Screen.VodPlayer(next))
                                else nav.push(Screen.SeriesDetails(row.playlistId, row.seriesId))
                            } else nav.push(Screen.SeriesDetails(row.playlistId, row.seriesId))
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
