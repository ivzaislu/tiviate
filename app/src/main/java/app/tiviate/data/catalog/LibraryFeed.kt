package app.tiviate.data.catalog

import org.json.JSONObject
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

    init {
        routes.forEachIndexed { index, route ->
            route.initial?.let { owners[index] = it.owner }
        }
    }

    fun start(): VodCatalogCursor? = if (routes.isEmpty()) null else wrap(0, routes[0].initial)

    fun sessionFor(title: VodCatalogEntry.Title): RemoteVodSession? = title.owner?.let { titleOwners[it] }
    fun sessionFor(cursor: VodCatalogCursor): RemoteVodSession? = titleOwners[cursor.owner]

    private fun wrap(index: Int, cursor: VodCatalogCursor?): VodCatalogCursor {
        val route = JSONObject().put("lane", index)
        if (cursor != null) {
            owners[index] = cursor.owner
            route.put("inner", cursor.route).put("key", cursor.categoryKey ?: JSONObject.NULL)
        }
        // The wrapper's categoryKey identifies the lane for repeat-page detection.
        return VodCatalogCursor(owner, route.toString(), "lane:$index", cursor?.categoryPath,
            cursor?.search ?: (routes[index].query != null), cursor?.inheritedMetadata.orEmpty())
    }

    override suspend fun root(): VodCatalogPage = start()?.let { page(it) }
        ?: VodCatalogPage(emptyList(), 0, null, true)

    override suspend fun search(query: String): VodCatalogPage = root()

    override suspend fun page(cursor: VodCatalogCursor): VodCatalogPage {
        require(cursor.owner === owner)
        val route = JSONObject(cursor.route)
        val index = route.getInt("lane")
        val lane = routes[index]
        val inner = if (route.has("inner")) VodCatalogCursor(
            requireNotNull(owners[index]), route.getString("inner"),
            route.optString("key").takeUnless { route.isNull("key") },
            cursor.categoryPath, cursor.search, cursor.inheritedMetadata
        ) else null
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
        val next = loaded.next?.let { wrap(index, it) }
            ?: (index + 1).takeIf { it < routes.size }?.let { wrap(it, routes[it].initial) }
        return VodCatalogPage(loaded.entries, loaded.reportedCount.takeIf { routes.size == 1 },
            next, next == null && loaded.endKnown && routes.size == 1)
    }
}
