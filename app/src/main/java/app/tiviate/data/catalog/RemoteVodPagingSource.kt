package app.tiviate.data.catalog

import androidx.paging.PagingSource
import androidx.paging.PagingState
import app.tiviate.data.sync.SyncException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow

/** Stable within one row generation, including when Android Paging evicts and reloads a page. */
internal class RemoteVodRowItem(
    val key: String,
    val entry: VodCatalogEntry? = null,
    val resume: VodCatalogCursor? = null,
    val incomplete: Boolean = false,
) {
    override fun toString() = "RemoteVodRowItem(redacted)"
}

/** Paging markers alone must never create a visible movie/series home row. */
internal fun hasVisibleCatalogueContent(items: List<RemoteVodRowItem>): Boolean =
    items.any { it.entry != null }

/**
 * Provider cursors are retained only for this PagingSource generation. The pager can drop old
 * poster pages and fetch them again on backward scrolling. No server-wide scan or Room writes.
 */
internal class RemoteVodPagingSource(
    private val source: VodCatalogSource,
    private val initial: VodCatalogCursor?,
    private val query: String?,
    private val kind: VodCatalogKind,
    private val hidden: Set<String>,
    private val reportedCount: MutableStateFlow<Long?> = MutableStateFlow(null),
    private val maxPageEntries: Int = 300,
    private val maxCursors: Int = 1_024,
    private val maxCursorChars: Long = 2_000_000L,
) : PagingSource<Int, RemoteVodRowItem>() {
    private val cursors = mutableMapOf<Int, VodCatalogCursor?>(0 to initial)
    private val fingerprints = mutableMapOf<Int, String>()
    private var cursorChars = initial?.let(::weight) ?: 0L
    private val loadLock = kotlinx.coroutines.sync.Mutex()

    init {
        require(initial != null || !query.isNullOrBlank())
        require(maxPageEntries > 0 && maxCursors > 0 && maxCursorChars > 0)
    }

    private fun weight(c: VodCatalogCursor): Long = c.route.length.toLong() +
        (c.categoryKey?.length ?: 0) + (c.categoryPath?.length ?: 0) +
        c.inheritedMetadata.entries.sumOf { it.key.length.toLong() + it.value.length }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun identity(entry: VodCatalogEntry): String = when (entry) {
        is VodCatalogEntry.Category -> "category:" + entry.key
        is VodCatalogEntry.Title -> entry.kind.name + ":" +
            (entry.membershipId ?: entry.aliases.takeIf { it.isNotEmpty() }?.sorted()?.joinToString(":")
            ?: digest(entry.title))
    }

    override fun getRefreshKey(state: PagingState<Int, RemoteVodRowItem>): Int? = null

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, RemoteVodRowItem> =
        withContext(Dispatchers.IO) { loadLock.withLock { loadPage(params) } }

    private suspend fun loadPage(params: LoadParams<Int>): LoadResult<Int, RemoteVodRowItem> {
        val index = params.key ?: 0
        return try {
            if (!cursors.containsKey(index)) throw SyncException("Remote page cursor unavailable; refresh row")
            val cursor = cursors[index]
            val page = cursor?.let { source.page(it) } ?: source.search(requireNotNull(query))
            if (page.entries.size > maxPageEntries) throw SyncException("Remote page too large; narrow the search")
            val visible = page.entries.filter { entry ->
                when (entry) {
                    is VodCatalogEntry.Category -> entry.cursor.categoryPath.orEmpty() !in hidden
                    is VodCatalogEntry.Title -> entry.kind == kind && entry.categoryPath.orEmpty() !in hidden
                }
            }
            // Different advertised category lanes can legitimately contain the same titles.
            val signature = digest(cursor?.categoryKey.orEmpty() + "\u0000" + page.entries.map(::identity).sorted().joinToString("\u0000"))
            if (page.entries.isNotEmpty() && fingerprints.any { (key, value) -> key != index && value == signature })
                throw SyncException("Provider repeated a catalogue page")
            if (fingerprints[index]?.let { it != signature } == true)
                throw SyncException("Remote catalogue changed; refresh row")
            val next = page.next
            if (next != null && cursors.any { (key, value) -> key != index + 1 && value?.route == next.route })
                throw SyncException("Provider repeated a catalogue cursor")
            val existing = cursors[index + 1]
            if (cursors.containsKey(index + 1) && existing?.route != next?.route)
                throw SyncException("Remote continuation changed; refresh row")
            fingerprints[index] = signature
            page.reportedCount?.let { reportedCount.value = it }
            val items = visible.mapIndexed { i, entry -> RemoteVodRowItem("$index:$i:" + identity(entry), entry) }.toMutableList()
            var nextKey: Int? = null
            if (next != null) {
                val fits = cursors.containsKey(index + 1) ||
                    (cursors.size < maxCursors && cursorChars + weight(next) <= maxCursorChars)
                if (visible.isNotEmpty() && fits) {
                    if (!cursors.containsKey(index + 1)) {
                        cursors[index + 1] = next
                        cursorChars += weight(next)
                    }
                    nextKey = index + 1
                } else {
                    // An empty filtered page must not turn into a background crawl. A deliberate
                    // user action can start another bounded window from the advertised cursor.
                    items += RemoteVodRowItem("$index:resume", resume = next, incomplete = true)
                }
            } else if (!page.endKnown) {
                items += RemoteVodRowItem("$index:incomplete", incomplete = true)
            }
            LoadResult.Page(data = items, prevKey = (index - 1).takeIf { it >= 0 }, nextKey = nextKey)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { LoadResult.Error(e) }
    }
}
