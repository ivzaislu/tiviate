package app.tiviate.data.stalker

import app.tiviate.data.catalog.VodCatalogCursor
import app.tiviate.data.catalog.VodCatalogEntry
import app.tiviate.data.catalog.VodCatalogKind
import app.tiviate.data.catalog.VodCatalogPage
import app.tiviate.data.catalog.VodCatalogSource
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.sync.SyncException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject

/**
 * One Stalker endpoint per source: "vod" includes movies and legacy series, "series"
 * includes native series. A mixed series UI can use both without conflating their IDs.
 * Uses the existing MAG session and never calls the live/EPG endpoints.
 */
internal class StalkerRemoteCatalogue(
    private val playlist: PlaylistEntity,
    private val portal: StalkerPortal,
    private val type: String,
) : VodCatalogSource {
    private val owner = Any()
    private val address = requireNotNull(playlist.url)
    private val mac = requireNotNull(playlist.xtreamUser)
    @Volatile private var categories: Map<String, String> = emptyMap()

    init {
        require(playlist.type == PlaylistType.STALKER && playlist.enabled)
        require(type == "vod" || type == "series")
    }

    private fun cursor(category: String?, name: String?, page: Int = 1, query: String? = null,
                       pageSize: Int? = null, sort: String = "added"): VodCatalogCursor {
        require(sort in setOf("added", "name"))
        val route = JSONObject().put("page", page)
        if (sort != "added") route.put("sort", sort)
        category?.let { route.put("category", it) }
        query?.let { route.put("query", it) }
        pageSize?.let { route.put("pageSize", it) }
        return VodCatalogCursor(owner, route.toString(), category?.let { "$type:$it" }, name, query != null)
    }

    override suspend fun root(): VodCatalogPage = runInterruptible(Dispatchers.IO) {
        val loaded = portal.vodCategories(address, mac, playlist.userAgent, type)
        if (loaded.size > 2_000) throw SyncException("Too many Stalker categories")
        categories = loaded.toMap()
        val entries = if (loaded.isEmpty()) {
            listOf(VodCatalogEntry.Category("All", "$type:*", cursor(null, null), null))
        } else loaded.map { (id, name) ->
            VodCatalogEntry.Category(name, "$type:$id", cursor(id, name), null)
        }
        VodCatalogPage(entries, null, null, true)
    }

    override suspend fun page(cursor: VodCatalogCursor): VodCatalogPage {
        require(cursor.owner === owner) { "Catalogue cursor belongs to another source" }
        return browse(cursor)
    }

    override suspend fun search(query: String): VodCatalogPage {
        val q = query.trim()
        require(q.isNotEmpty() && q.length <= 256) { "Invalid catalogue search" }
        return browse(cursor(null, null, query = q))
    }

    internal fun allCursor(sort: String): VodCatalogCursor? =
        if (sort in setOf("added", "name")) cursor(null, null, sort = sort) else null

    internal fun sortedCursor(original: VodCatalogCursor, sort: String): VodCatalogCursor? {
        require(original.owner === owner)
        if (sort !in setOf("added", "name")) return null
        val route = JSONObject(original.route)
        return cursor(route.optString("category").takeIf { it.isNotEmpty() }, original.categoryPath,
            query = route.optString("query").takeIf { it.isNotEmpty() }, sort = sort)
    }

    internal fun owns(entry: VodCatalogEntry.Title): Boolean = entry.owner === owner

    private suspend fun browse(cursor: VodCatalogCursor): VodCatalogPage = runInterruptible(Dispatchers.IO) {
        val request = JSONObject(cursor.route)
        val page = request.getInt("page")
        require(page in 1..10_000)
        val category = request.optString("category").takeIf { it.isNotEmpty() }
        val query = request.optString("query").takeIf { it.isNotEmpty() }
        val sort = request.optString("sort", "added")
        val response = portal.vodPage(address, mac, playlist.userAgent, type, page, categoryId = category, search = query, sortBy = sort)
        if (response.invalidItems > 0 || response.items.size > 5_000)
            throw StalkerCatalogueResponseException()
        val total = response.totalItems?.takeIf { it >= 0 }?.toLong()
        val size = response.maxPageItems?.takeIf { it > 0 }
        val previousSize = request.optInt("pageSize").takeIf { it > 0 }
        // Never skip forward based on guessed page size when a server changes its metadata.
        if (size != null && previousSize != null && size != previousSize)
            throw StalkerCatalogueResponseException()
        if (size != null && response.items.size > size) throw StalkerCatalogueResponseException()
        val offset = (page - 1L) * (size ?: previousSize ?: 0)
        if (response.items.isEmpty() && total != null &&
            ((size != null || previousSize != null) && offset < total || page == 1 && total > 0))
            throw StalkerCatalogueResponseException()
        val entries = response.items.distinctBy { it.id }.mapNotNull { item ->
            val series = type == "series" || item.isSeries || item.episodeNumbers.isNotEmpty()
            if (!series && item.command.isNullOrBlank()) return@mapNotNull null
            val name = item.name ?: if (series) "Series ${item.id}" else "Film ${item.id}"
            // Some panels ignore search. Do not display unrelated titles as search matches.
            if (query != null && !name.contains(query, ignoreCase = true)) return@mapNotNull null
            val categoryId = item.categoryId?.takeUnless { it == "*" || it == "0" } ?: category
            val path = categoryId?.let(categories::get)
                ?: cursor.categoryPath.takeIf { categoryId == category }
            val legacy = series && type == "vod"
            val namespace = if (!series) "movie" else if (legacy) "legacy" else "series"
            val stable = StalkerLibrary.stableId(namespace, item.id)
            val locator = JSONObject().put("id", item.id).put("legacy", legacy)
                .put("episodes", item.episodeNumbers.joinToString(","))
            item.command?.let { locator.put("command", it) }
            val metadata = buildMap {
                item.rating?.let { put("rating", it) }
                item.year?.let { put("year", it) }
                item.genre?.let { put("genre", it) }
            }
            VodCatalogEntry.Title(name, if (series) VodCatalogKind.SERIES else VodCatalogKind.MOVIE,
                "$namespace:$stable", emptySet(), path, portal.artwork(address, mac, item.poster),
                item.description, metadata, locator.toString(), owner)
        }
        val knownSize = size ?: previousSize
        val hasMore = response.items.isNotEmpty() && when {
            total == null || knownSize == null -> true
            else -> page.toLong() * knownSize < total
        }
        val next = if (hasMore && page < 10_000) cursor(category, cursor.categoryPath, page + 1, query, knownSize, sort) else null
        // Search totals may describe an unfiltered catalogue; real search coverage is unverified.
        // A sparse last page or an unknown-size response with a positive count cannot prove completion.
        val countAccountedFor = total == null || total == 0L ||
            (knownSize != null && offset + response.items.size >= total)
        val complete = query == null && next == null && !hasMore &&
            entries.size == response.items.size && countAccountedFor
        VodCatalogPage(entries, total.takeIf { query == null }, next, complete)
    }
}
