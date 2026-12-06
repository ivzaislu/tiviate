package app.tiviate.data.catalog

import java.util.concurrent.ConcurrentHashMap

/** A single provider route, search endpoint or already received root titles. */
internal class LibraryFeedRoute(
    val session: RemoteVodSession,
    val initial: VodCatalogCursor? = null,
    val query: String? = null,
    val fixed: VodCatalogPage? = null,
)

/**
 * The UI can browse one category or a sequence of advertised categories with the same pager.
 * A request reads at most one underlying response. Cursors stay in memory and preserve session
 * provenance; no catalogue traversal, local import or cross-provider key merging occurs here.
 */
internal class LibraryFeed(private val routes: List<LibraryFeedRoute>) : VodCatalogSource {
    private val owner = Any()
    private val owners = ConcurrentHashMap<Int, Any>()
    private val titleOwners = ConcurrentHashMap<Any, RemoteVodSession>()
    private val laneEnds = ConcurrentHashMap<Int, Boolean>()

    init {
        routes.forEachIndexed { index, route ->
            route.initial?.let { owners[index] = it.owner }
        }
    }

    fun start(): VodCatalogCursor? = if (routes.isEmpty()) null else wrap(0, routes[0].initial)

    fun sessionFor(title: VodCatalogEntry.Title): RemoteVodSession? = title.owner?.let { titleOwners[it] }
    fun sessionFor(cursor: VodCatalogCursor): RemoteVodSession? = titleOwners[cursor.owner]

    private fun wrap(index: Int, cursor: VodCatalogCursor?): VodCatalogCursor {
        val route = if (cursor == null) "$index:" else {
            owners[index] = cursor.owner
            val key = cursor.categoryKey
            "$index:${key?.length ?: -1}:${key.orEmpty()}${cursor.route}"
        }
        // The wrapper's categoryKey identifies the lane for repeat-page detection.
        return VodCatalogCursor(owner, route, "lane:$index", cursor?.categoryPath,
            cursor?.search ?: (routes[index].query != null), cursor?.inheritedMetadata.orEmpty())
    }

    override suspend fun root(): VodCatalogPage = start()?.let { page(it) }
        ?: VodCatalogPage(emptyList(), 0, null, true)

    override suspend fun search(query: String): VodCatalogPage = root()

    override suspend fun page(cursor: VodCatalogCursor): VodCatalogPage {
        require(cursor.owner === owner)
        val index = cursor.route.substringBefore(':').toInt()
        val lane = routes[index]
        val payload = cursor.route.substringAfter(':')
        val inner = if (payload.isNotEmpty()) {
            val length = payload.substringBefore(':').toInt()
            require(length >= -1)
            val rest = payload.substringAfter(':')
            require(rest.length >= length.coerceAtLeast(0))
            VodCatalogCursor(requireNotNull(owners[index]), rest.drop(length.coerceAtLeast(0)),
                if (length == -1) null else rest.take(length), cursor.categoryPath,
                cursor.search, cursor.inheritedMetadata)
        } else null
        val loaded = when {
            inner != null -> lane.session.page(inner)
            lane.fixed != null -> lane.fixed
            lane.query != null -> lane.session.search(lane.query)
            else -> error("Missing catalogue route")
        }
        for (entry in loaded.entries) {
            when (entry) {
                is VodCatalogEntry.Title -> entry.owner?.let { titleOwners[it] = lane.session }
                is VodCatalogEntry.Category -> titleOwners[entry.cursor.owner] = lane.session
            }
        }
        if (loaded.next == null) laneEnds[index] = loaded.endKnown
        val next = loaded.next?.let { wrap(index, it) }
            ?: (index + 1).takeIf { it < routes.size }?.let { wrap(it, routes[it].initial) }
        return VodCatalogPage(loaded.entries, loaded.reportedCount.takeIf { routes.size == 1 },
            next, next == null && routes.indices.all { laneEnds[it] == true })
    }
}
