package app.tiviate.data.catalog

import app.tiviate.data.db.MovieEntity
import app.tiviate.data.db.SeriesEntity

/** Common bridge from transient provider cards to the existing details and player. */
internal interface RemoteVodSession : VodCatalogSource {
    /** An optional provider-wide route; null means that order/scope is not supported. */
    fun allCursor(sort: String): VodCatalogCursor? = null
    fun sortedCursor(cursor: VodCatalogCursor, sort: String): VodCatalogCursor? = null
    suspend fun clearCache()
    suspend fun select(entry: VodCatalogEntry.Title): RemoteVodSelection
}

internal sealed interface RemoteVodSelection {
    class Movie(val row: MovieEntity) : RemoteVodSelection {
        override fun toString() = "RemoteVodSelection.Movie(redacted)"
    }
    class Series(val row: SeriesEntity) : RemoteVodSelection {
        override fun toString() = "RemoteVodSelection.Series(redacted)"
    }
    enum class Unresolved : RemoteVodSelection {
        SOURCE_CHANGED, DISABLED_TYPE, AMBIGUOUS, CATEGORY_REQUIRED, LEGACY_IDENTITIES, RESERVED_KEY
    }
}
