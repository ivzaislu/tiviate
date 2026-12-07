package app.tiviate.data.catalog

import app.tiviate.data.db.MovieEntity
import app.tiviate.data.db.SeriesEntity

/** Common bridge from transient provider cards to the existing details and player. */
internal interface RemoteVodSession : VodCatalogSource {
    /** An optional provider-wide route; null means that order/scope is not supported. */
    fun allCursor(sort: String): VodCatalogCursor? = null
    fun sortedCursor(cursor: VodCatalogCursor, sort: String): VodCatalogCursor? = null
    suspend fun clearCache()
    /** Resolves the same safe identity in both modes. A preview never inserts title rows. */
    suspend fun select(entry: VodCatalogEntry.Title, persist: Boolean = true): RemoteVodSelection
}

/** A navigation-stack-only handle. Do not serialize provider credentials or locators. */
class RemoteTitleHandle internal constructor(
    internal val session: RemoteVodSession,
    internal val entry: VodCatalogEntry.Title,
    internal val selection: RemoteVodSelection,
) {
    override fun toString() = "RemoteTitleHandle(redacted)"
}

internal fun RemoteVodSelection.sameTitle(other: RemoteVodSelection): Boolean = when (this) {
    is RemoteVodSelection.Movie -> other is RemoteVodSelection.Movie &&
        row.playlistId == other.row.playlistId && row.streamId == other.row.streamId
    is RemoteVodSelection.Series -> other is RemoteVodSelection.Series &&
        row.playlistId == other.row.playlistId && row.seriesId == other.row.seriesId
    is RemoteVodSelection.Unresolved -> false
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
