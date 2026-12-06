package app.tiviate.data.vportal

import androidx.room.withTransaction
import app.tiviate.data.catalog.CachedVodCatalogSource
import app.tiviate.data.catalog.VodCatalogEntry
import app.tiviate.data.catalog.VodCatalogKind
import app.tiviate.data.catalog.VodCatalogSource
import app.tiviate.data.db.MovieEntity
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.db.SeriesEntity
import app.tiviate.data.db.TiviateDatabase
import app.tiviate.data.stalker.StalkerLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Unresolved is deliberate: a partial page cannot prove that a title moved categories. */
internal sealed interface VPortalSelection {
    class Movie(val row: MovieEntity) : VPortalSelection {
        override fun toString() = "VPortalSelection.Movie(redacted)"
    }
    class Series(val row: SeriesEntity) : VPortalSelection {
        override fun toString() = "VPortalSelection.Series(redacted)"
    }
    enum class Unresolved : VPortalSelection {
        SOURCE_CHANGED, DISABLED_TYPE, AMBIGUOUS, CATEGORY_REQUIRED, LEGACY_IDENTITIES, RESERVED_KEY
    }
}

/**
 * Browsing is transient; only an explicit selection may materialize a title for the existing
 * details/player APIs. No eviction or catalogue reconciliation runs here. Not yet wired to UI.
 */
internal class VPortalRemoteSession(
    private val db: TiviateDatabase,
    private val playlist: PlaylistEntity,
    private val client: VPortalClient,
    private val cache: CachedVodCatalogSource = CachedVodCatalogSource(client),
) : VodCatalogSource by cache {
    private val hash = Regex("[0-9a-f]{64}")

    suspend fun clearCache() = cache.clear()

    suspend fun select(entry: VodCatalogEntry.Title): VPortalSelection = withContext(Dispatchers.IO) {
        require(client.owns(entry)) { "Catalogue title belongs to another source" }
        db.withTransaction {
            val p = db.playlists().get(playlist.id)
            if (p == null || !p.enabled || p.type != PlaylistType.VPORTAL ||
                p.url != playlist.url || p.xtreamPass != playlist.xtreamPass) {
                return@withTransaction VPortalSelection.Unresolved.SOURCE_CHANGED
            }
            if ((entry.kind == VodCatalogKind.MOVIE && !p.loadMovies) ||
                (entry.kind == VodCatalogKind.SERIES && !p.loadSeries)) {
                return@withTransaction VPortalSelection.Unresolved.DISABLED_TYPE
            }
            val membership = entry.membershipId
            require(membership == null || hash.matches(membership)) { "Invalid catalogue membership" }
            val aliases = entry.aliases.filter { hash.matches(it) }.take(8)
            when (entry.kind) {
                VodCatalogKind.MOVIE -> selectMovie(p, entry, membership, aliases)
                VodCatalogKind.SERIES -> selectSeries(p, entry, membership, aliases)
            }
        }
    }

    private suspend fun selectMovie(p: PlaylistEntity, e: VodCatalogEntry.Title, membership: String?,
                                    aliases: List<String>): VPortalSelection {
        val dao = db.vod()
        if (membership != null) {
            val exact = dao.remoteMovieMembership(p.id, membership)
            if (exact.size > 1) return VPortalSelection.Unresolved.AMBIGUOUS
            exact.singleOrNull()?.let { return VPortalSelection.Movie(it) }
        }
        val candidates = aliases.flatMap { dao.remoteMovieAlias(p.id, it) }.distinctBy { it.streamId }
        if (candidates.size > 1) return VPortalSelection.Unresolved.AMBIGUOUS
        if (dao.hasLegacyRemoteMovies(p.id)) return VPortalSelection.Unresolved.LEGACY_IDENTITIES
        if (membership == null) {
            // Search may reuse a known exact-title/alias match, but never creates a new global ID.
            val old = candidates.singleOrNull() ?: return VPortalSelection.Unresolved.CATEGORY_REQUIRED
            return if (old.name.trim().equals(e.title.trim(), ignoreCase = true)) VPortalSelection.Movie(old)
                else VPortalSelection.Unresolved.AMBIGUOUS
        }
        if (candidates.isNotEmpty()) return VPortalSelection.Unresolved.AMBIGUOUS
        if (aliases.isEmpty()) return VPortalSelection.Unresolved.CATEGORY_REQUIRED
        val id = StalkerLibrary.stableId("vportal-movie", membership)
        if (dao.movie(p.id, id) != null || dao.remoteKeyHasUserState(p.id, "movie:$id", null))
            return VPortalSelection.Unresolved.RESERVED_KEY
        val row = MovieEntity(p.id, id, e.title, e.categoryPath, e.poster, e.metadata["rating"],
            "mp4", null, Int.MAX_VALUE, System.currentTimeMillis(),
            portalId = VPortalIdentity.encode(membership, aliases.toSet()), portalCommand = e.locator,
            portalPlot = e.plot, portalGenre = e.metadata["genre"], portalYear = e.metadata["year"])
        if (dao.insertRemoteMovie(row) == -1L) return VPortalSelection.Unresolved.RESERVED_KEY
        return VPortalSelection.Movie(row)
    }

    private suspend fun selectSeries(p: PlaylistEntity, e: VodCatalogEntry.Title, membership: String?,
                                     aliases: List<String>): VPortalSelection {
        val dao = db.vod()
        if (membership != null) {
            val exact = dao.remoteSeriesMembership(p.id, membership)
            if (exact.size > 1) return VPortalSelection.Unresolved.AMBIGUOUS
            exact.singleOrNull()?.let { return VPortalSelection.Series(it) }
        }
        val candidates = aliases.flatMap { dao.remoteSeriesAlias(p.id, it) }.distinctBy { it.seriesId }
        if (candidates.size > 1) return VPortalSelection.Unresolved.AMBIGUOUS
        if (dao.hasLegacyRemoteSeries(p.id)) return VPortalSelection.Unresolved.LEGACY_IDENTITIES
        if (membership == null) {
            val old = candidates.singleOrNull() ?: return VPortalSelection.Unresolved.CATEGORY_REQUIRED
            return if (old.name.trim().equals(e.title.trim(), ignoreCase = true)) VPortalSelection.Series(old)
                else VPortalSelection.Unresolved.AMBIGUOUS
        }
        if (candidates.isNotEmpty()) return VPortalSelection.Unresolved.AMBIGUOUS
        if (aliases.isEmpty()) return VPortalSelection.Unresolved.CATEGORY_REQUIRED
        val id = StalkerLibrary.stableId("vportal-series", membership)
        if (dao.seriesItem(p.id, id) != null || dao.remoteKeyHasUserState(p.id, "series:$id", id))
            return VPortalSelection.Unresolved.RESERVED_KEY
        val row = SeriesEntity(p.id, id, e.title, e.categoryPath, e.poster, e.plot, e.metadata["rating"],
            e.metadata["genre"], e.metadata["year"], Int.MAX_VALUE, System.currentTimeMillis(),
            castNames = e.metadata["actors"], director = e.metadata["director"],
            portalId = VPortalIdentity.encode(membership, aliases.toSet()), portalCommand = e.locator)
        if (dao.insertRemoteSeries(row) == -1L) return VPortalSelection.Unresolved.RESERVED_KEY
        return VPortalSelection.Series(row)
    }
}
