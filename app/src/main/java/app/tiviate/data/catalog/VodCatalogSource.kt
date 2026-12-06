package app.tiviate.data.catalog

/**
 * One source/session, not a synchronization job. No database or UI dependencies.
 * A page request must not crawl child folders or resolve playback links.
 * Cursors are opaque and valid only for the originating source instance.
 */
internal interface VodCatalogSource {
    suspend fun root(): VodCatalogPage
    suspend fun page(cursor: VodCatalogCursor): VodCatalogPage
    suspend fun search(query: String): VodCatalogPage
}

/** May contain provider locators; do not log, serialize into preferences or share across sources. */
internal class VodCatalogCursor(
    internal val owner: Any,
    internal val route: String,
    internal val categoryKey: String?,
    internal val categoryPath: String?,
    internal val search: Boolean = false,
    internal val inheritedMetadata: Map<String, String> = emptyMap(),
) {
    override fun toString() = "VodCatalogCursor(redacted)"
}

internal enum class VodCatalogKind { MOVIE, SERIES }

internal sealed interface VodCatalogEntry {
    val title: String

    class Category(
        override val title: String,
        val key: String,
        val cursor: VodCatalogCursor,
        val advertisedCount: Long?,
    ) : VodCatalogEntry {
        override fun toString() = "VodCatalogCategory(redacted)"
    }

    class Title(
        override val title: String,
        val kind: VodCatalogKind,
        /** Existing catalogue identity when category membership is known; null for global search. */
        val membershipId: String?,
        val aliases: Set<String>,
        val categoryPath: String?,
        val poster: String?,
        val plot: String?,
        val metadata: Map<String, String>,
        /** Opaque playback or series-details locator; not a resolved video URL. */
        val locator: String,
        internal val owner: Any? = null,
    ) : VodCatalogEntry {
        override fun toString() = "VodCatalogTitle(redacted)"
    }
}

/** An exact read-only genre route advertised by the provider, not a guessed parameter. */
internal class VodGenreFilter(val title: String, val cursor: VodCatalogCursor) {
    override fun toString() = "VodGenreFilter(redacted)"
}

internal class VodCatalogPage(
    val entries: List<VodCatalogEntry>,
    /** Server-reported count for this route, not a unique global movie/series total. */
    val reportedCount: Long?,
    val next: VodCatalogCursor?,
    /** False when continuation or completeness is uncertain, even if next is null. */
    val endKnown: Boolean,
    val genreFilters: List<VodGenreFilter> = emptyList(),
) {
    override fun toString() = "VodCatalogPage(entries=${entries.size}, hasNext=${next != null})"
}
