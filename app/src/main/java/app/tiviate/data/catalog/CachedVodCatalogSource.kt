package app.tiviate.data.catalog

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Session-local, bounded LRU. The provider owns its cursors; no cursor, URL or query is
 * persisted in plaintext. A fresh session or explicit clear discards the entire cache.
 */
internal class CachedVodCatalogSource(
    private val source: VodCatalogSource,
    private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val maxPages: Int = 12,
    private val maxEntries: Int = 1_200,
    private val maxChars: Long = 1_000_000L,
    private val ttlMs: Long = 60_000L,
) : VodCatalogSource {
    private val lock = Mutex()
    private object Root
    private class Search(val query: String) {
        override fun equals(other: Any?) = other is Search && query == other.query
        override fun hashCode() = query.hashCode()
        override fun toString() = "Search(redacted)"
    }
    // LibraryFeed reconstructs the provider cursor on backward scrolling. Compare its
    // complete scoped contents instead of relying on the cursor object's reference identity.
    private class PageKey(val cursor: VodCatalogCursor) {
        override fun equals(other: Any?) = other is PageKey && cursor.owner === other.cursor.owner &&
            cursor.route == other.cursor.route && cursor.categoryKey == other.cursor.categoryKey &&
            cursor.categoryPath == other.cursor.categoryPath && cursor.search == other.cursor.search &&
            cursor.inheritedMetadata == other.cursor.inheritedMetadata
        override fun hashCode(): Int {
            var h = System.identityHashCode(cursor.owner)
            h = 31 * h + cursor.route.hashCode()
            h = 31 * h + cursor.categoryKey.hashCode()
            h = 31 * h + cursor.categoryPath.hashCode()
            h = 31 * h + cursor.search.hashCode()
            return 31 * h + cursor.inheritedMetadata.hashCode()
        }
        override fun toString() = "PageKey(redacted)"
    }
    private class Cached(val page: VodCatalogPage, val at: Long, val chars: Long)
    private val pages = LinkedHashMap<Any, Cached>(16, 0.75f, true)
    private var entries = 0
    private var chars = 0L

    init { require(maxPages > 0 && maxEntries > 0 && maxChars > 0 && ttlMs > 0) }

    override suspend fun root() = get(Root) { source.root() }
    override suspend fun page(cursor: VodCatalogCursor) = get(PageKey(cursor)) { source.page(cursor) }
    override suspend fun search(query: String): VodCatalogPage {
        val q = query.trim()
        require(q.isNotEmpty() && q.length <= 256) { "Invalid catalogue search" }
        return get(Search(q)) { source.search(q) }
    }

    suspend fun clear() = lock.withLock {
        pages.clear()
        entries = 0
        chars = 0
    }

    private fun remove(key: Any) {
        val old = pages.remove(key) ?: return
        entries -= old.page.entries.size
        chars -= old.chars
    }

    private fun cursorChars(cursor: VodCatalogCursor?): Long = cursor?.let {
        it.route.length.toLong() + (it.categoryKey?.length ?: 0) + (it.categoryPath?.length ?: 0) +
            it.inheritedMetadata.entries.sumOf { entry -> entry.key.length.toLong() + entry.value.length }
    } ?: 0L

    private fun weight(page: VodCatalogPage): Long = cursorChars(page.next) +
        page.genreFilters.sumOf { it.title.length.toLong() + cursorChars(it.cursor) } + page.entries.sumOf { entry ->
        when (entry) {
            is VodCatalogEntry.Category -> entry.title.length.toLong() + entry.key.length + cursorChars(entry.cursor)
            is VodCatalogEntry.Title -> entry.title.length.toLong() + entry.locator.length +
                (entry.membershipId?.length ?: 0) + (entry.categoryPath?.length ?: 0) +
                (entry.poster?.length ?: 0) + (entry.plot?.length ?: 0) +
                entry.aliases.sumOf { it.length.toLong() } +
                entry.metadata.entries.sumOf { it.key.length.toLong() + it.value.length }
        }
    }

    private suspend fun get(key: Any, load: suspend () -> VodCatalogPage): VodCatalogPage = lock.withLock {
        val t = now()
        pages.filterValues { t - it.at !in 0L until ttlMs }.keys.toList().forEach(::remove)
        pages[key]?.let { return@withLock it.page }
        val page = load() // cancellation and failure do not populate cache
        val size = weight(page) + when (key) {
            is PageKey -> cursorChars(key.cursor)
            is Search -> key.query.length.toLong()
            else -> 0L
        }
        if (page.entries.size <= maxEntries && size <= maxChars) {
            pages[key] = Cached(page, now(), size)
            entries += page.entries.size
            chars += size
            while (pages.size > maxPages || entries > maxEntries || chars > maxChars) {
                remove(pages.keys.first())
            }
        }
        page
    }
}
