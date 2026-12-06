package app.tiviate.ui.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import app.tiviate.data.LibraryRepository
import app.tiviate.data.catalog.GlobalVodLocalHit
import app.tiviate.data.catalog.GlobalVodSearch
import app.tiviate.data.catalog.GlobalVodTarget
import app.tiviate.data.catalog.RemoteVodSession
import app.tiviate.data.catalog.VodCatalogCursor
import app.tiviate.data.catalog.VodCatalogEntry
import app.tiviate.data.catalog.VodCatalogKind
import app.tiviate.data.catalog.VodCatalogPage
import app.tiviate.data.sync.SyncException
import app.tiviate.ui.LocalGraph
import app.tiviate.ui.components.ActionButton
import app.tiviate.ui.components.FocusRoom
import app.tiviate.ui.components.roomForFocus
import app.tiviate.ui.library.PosterCard
import app.tiviate.ui.t
import app.tiviate.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/** Local results remain independent of provider latency. Each lane publishes its own status. */
@Composable
internal fun GlobalRemoteSearchRows(
    query: String,
    targets: List<GlobalVodTarget>,
    local: List<GlobalVodLocalHit>,
    onOpen: (Long, RemoteVodSession, VodCatalogEntry.Title) -> Unit,
) {
    val permits = remember { Semaphore(2) }
    var ready by remember(query) { mutableStateOf(false) }
    LaunchedEffect(query) {
        delay(400)
        ready = true
    }
    if (!ready) {
        Text(t("Loading…"), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        return
    }
    Text("Online movies & series", style = TextStyle(color = Tokens.Text,
        fontSize = Tokens.HeadingSize, fontWeight = FontWeight.SemiBold))
    for (target in targets) {
        key(target.key, target.playlist.url, target.playlist.xtreamUser, target.playlist.xtreamPass,
            target.playlist.userAgent, target.kinds, query) {
            GlobalRemoteLane(target, query, local, permits, onOpen)
        }
    }
}

@Composable
private fun GlobalRemoteLane(
    target: GlobalVodTarget,
    query: String,
    local: List<GlobalVodLocalHit>,
    permits: Semaphore,
    onOpen: (Long, RemoteVodSession, VodCatalogEntry.Title) -> Unit,
) {
    val graph = LocalGraph.current
    val marks by remember(target.playlist.id) {
        graph.db.vod().marks(target.playlist.id, LibraryRepository.HIDDEN_GROUP)
    }.collectAsStateWithLifecycle(null)
    val hidden = marks ?: return
    val kinds = GlobalVodSearch.allowedKinds(target, hidden.map { it.itemKey })
    val label = target.playlist.name + if (target.nativeSeries) " · Series"
        else if (target.playlist.type == app.tiviate.data.db.PlaylistType.STALKER) " · VOD" else ""
    if (kinds.isEmpty()) {
        Text("$label: online search unavailable with hidden groups.",
            style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        return
    }
    key(kinds) {
        GlobalRemoteLaneResults(target, label, kinds, query, local, permits, onOpen)
    }
}

@Composable
private fun GlobalRemoteLaneResults(
    target: GlobalVodTarget,
    label: String,
    kinds: Set<VodCatalogKind>,
    query: String,
    local: List<GlobalVodLocalHit>,
    permits: Semaphore,
    onOpen: (Long, RemoteVodSession, VodCatalogEntry.Title) -> Unit,
) {
    val graph = LocalGraph.current
    val session = remember { runCatching { target.open(graph.library) }.getOrNull() }
    var page by remember { mutableStateOf<VodCatalogPage?>(null) }
    var request by remember { mutableStateOf<VodCatalogCursor?>(null) }
    var prior by remember { mutableStateOf<List<VodCatalogCursor?>>(emptyList()) }
    var displayedRequest by remember { mutableStateOf<VodCatalogCursor?>(null) }
    var displayedPrior by remember { mutableStateOf<List<VodCatalogCursor?>>(emptyList()) }
    var retry by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(request, retry) {
        loading = true
        failed = false
        try {
            val source = session ?: throw SyncException("Provider unavailable")
            val result = permits.withPermit {
                withTimeoutOrNull(15_000L) {
                    request?.let { source.page(it) } ?: source.search(query)
                } ?: throw SyncException("Search timed out")
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            GlobalVodSearch.visible(result, kinds, query)
            val old = page
            if (old != null && request != null && prior.lastOrNull()?.route != request?.route &&
                GlobalVodSearch.samePage(old, result) && old.next?.route == request?.route)
                throw SyncException("Provider repeated a search page")
            page = result
            displayedRequest = request
            displayedPrior = prior
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        finally { loading = false }
    }
    Column(Modifier.fillMaxWidth().testTag("global_remote_${target.key}"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize, fontWeight = FontWeight.SemiBold))
        if (loading) Text(t("Loading…"), style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        if (kinds != target.kinds) Text("Some content types are excluded because groups are hidden.",
            style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        val current = page
        if (current != null) {
            val matches = GlobalVodSearch.visible(current, kinds, query)
                .filterNot { GlobalVodSearch.alreadyLocal(target, it, local) }
            if (matches.isNotEmpty()) LazyRow(Modifier.roomForFocus(), contentPadding = FocusRoom,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                itemsIndexed(matches) { i, entry ->
                    PosterCard(entry.title, entry.poster, "global_remote_${target.key}_$i", width = 100.dp) {
                        if (!loading && session != null) onOpen(target.playlist.id, session, entry)
                    }
                }
            } else if (!loading && !failed) Text("No additional matching titles on this page.",
                style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
            val next = current.next
            val canAdvance = next != null && prior.size < 32 && request?.route != next.route &&
                prior.none { it?.route == next.route }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (prior.isNotEmpty()) ActionButton("Previous results", {
                    if (!loading && !failed) { request = prior.last(); prior = prior.dropLast(1) }
                }, tag = "global_remote_prev_${target.key}")
                if (canAdvance) ActionButton("More results", {
                    if (!loading && !failed) { prior = prior + listOf(request); request = next }
                }, tag = "global_remote_more_${target.key}")
            }
            if (!canAdvance && (!current.endKnown || next != null))
                Text("Complete search coverage is not confirmed.", style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
        }
        if (failed) {
            Text("Online search unavailable or incomplete. Local results are still available.",
                style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(t("Try again"), { if (!loading) retry++ }, tag = "global_remote_retry_${target.key}")
                if (page != null) ActionButton("Keep loaded results", {
                    if (!loading) { request = displayedRequest; prior = displayedPrior; failed = false }
                }, tag = "global_remote_keep_${target.key}")
            }
        }
    }
}
