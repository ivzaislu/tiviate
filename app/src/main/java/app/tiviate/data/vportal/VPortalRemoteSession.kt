package app.tiviate.data.vportal

import androidx.room.withTransaction
import app.tiviate.data.catalog.CachedVodCatalogSource
import app.tiviate.data.catalog.RemoteVodSession
import app.tiviate.data.catalog.RemoteVodSelection
import app.tiviate.data.catalog.VodCatalogEntry
import app.tiviate.data.catalog.VodCatalogKind
import app.tiviate.data.db.MovieEntity
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.db.SeriesEntity
import app.tiviate.data.db.TiviateDatabase
import app.tiviate.data.stalker.StalkerLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Browsing and previews are transient. Only a user action requiring durable state materializes
 * a title. No eviction or catalogue reconciliation runs here.
 */
internal class VPortalRemoteSession(
    private val db: TiviateDatabase,
    private val playlist: PlaylistEntity,
    private val client: VPortalClient,
    private val cache: CachedVodCatalogSource = CachedVodCatalogSource(client),
) : RemoteVodSession {
    override suspend fun root() = cache.root()
    override suspend fun page(cursor: app.tiviate.data.catalog.VodCatalogCursor) = cache.page(cursor)
    override suspend fun search(query: String) = cache.search(query)
    private val hash = Regex("[0-9a-f]{64}")

    override suspend fun clearCache() = cache.clear()

    override suspend fun select(entry: VodCatalogEntry.Title, persist: Boolean): RemoteVodSelection = withContext(Dispatchers.IO) {
        require(client.owns(entry)) { "Catalogue title belongs to another source" }
        db.withTransaction {
            val p = db.playlists().get(playlist.id)
            if (p == null || !p.enabled || p.type != PlaylistType.VPORTAL ||
                p.url != playlist.url || p.xtreamPass != playlist.xtreamPass) {
                return@withTransaction RemoteVodSelection.Unresolved.SOURCE_CHANGED
            }
            if ((entry.kind == VodCatalogKind.MOVIE && !p.loadMovies) ||
                (entry.kind == VodCatalogKind.SERIES && !p.loadSeries)) {
                return@withTransaction RemoteVodSelection.Unresolved.DISABLED_TYPE
            }
            val membership = entry.membershipId
            require(membership == null || hash.matches(membership)) { "Invalid catalogue membership" }
            val aliases = entry.aliases.filter { hash.matches(it) }.take(8)
            when (entry.kind) {
                VodCatalogKind.MOVIE -> selectMovie(p, entry, membership, aliases, persist)
                VodCatalogKind.SERIES -> selectSeries(p, entry, membership, aliases, persist)
            }
        }
    }

    private suspend fun selectMovie(p: PlaylistEntity, e: VodCatalogEntry.Title, membership: String?,
                                    aliases: List<String>, persist: Boolean): RemoteVodSelection {
        val dao = db.vod()
        if (membership != null) {
            val exact = dao.remoteMovieMembership(p.id, membership)
            if (exact.size > 1) return RemoteVodSelection.Unresolved.AMBIGUOUS
            exact.singleOrNull()?.let { return RemoteVodSelection.Movie(it) }
        }
        val searchKey = VPortalIdentity.searchMovieMembership(e.title, e.locator)
            ?: return RemoteVodSelection.Unresolved.CATEGORY_REQUIRED
        val candidates = aliases.flatMap { dao.remoteMovieAlias(p.id, it) }.distinctBy { it.streamId }
        val exactRoute = candidates.filter {
            VPortalIdentity.searchMovieMembership(it.name, it.portalCommand) == searchKey
        }
        if (exactRoute.size > 1) return RemoteVodSelection.Unresolved.AMBIGUOUS
        if (membership == null) {
            // Opening a search hit does not require a local catalogue. Reuse an exact
            // playback locator, not a possibly shared provider ID or the name alone.
            exactRoute.singleOrNull()?.let { return RemoteVodSelection.Movie(it) }
            val saved = dao.remoteMovieMembership(p.id, searchKey)
            if (saved.size > 1) return RemoteVodSelection.Unresolved.AMBIGUOUS
            saved.singleOrNull()?.let {
                return if (VPortalIdentity.searchMovieMembership(it.name, it.portalCommand) == searchKey)
                    RemoteVodSelection.Movie(it) else RemoteVodSelection.Unresolved.RESERVED_KEY
            }
        } else {
            // Reuse a search-saved movie if its playback locator also matches in the
            // category. Distinct real category memberships are not merged.
            exactRoute.singleOrNull()?.takeIf {
                VPortalIdentity.isSearchMembership(it.portalId, searchKey)
            }?.let { return RemoteVodSelection.Movie(it) }
            if (candidates.isNotEmpty()) return RemoteVodSelection.Unresolved.AMBIGUOUS
            if (aliases.isEmpty()) return RemoteVodSelection.Unresolved.CATEGORY_REQUIRED
        }
        if (dao.hasLegacyRemoteMovies(p.id)) return RemoteVodSelection.Unresolved.LEGACY_IDENTITIES
        val durableMembership = membership ?: searchKey
        val id = StalkerLibrary.stableId("vportal-movie", durableMembership)
        if (dao.movie(p.id, id) != null || dao.remoteKeyHasUserState(p.id, "movie:$id", null))
            return RemoteVodSelection.Unresolved.RESERVED_KEY
        val row = MovieEntity(p.id, id, e.title, e.categoryPath, e.poster, e.metadata["rating"],
            "mp4", null, Int.MAX_VALUE, System.currentTimeMillis(),
            portalId = VPortalIdentity.encode(durableMembership, aliases.toSet()), portalCommand = e.locator,
            portalPlot = e.plot, portalGenre = e.metadata["genre"], portalYear = e.metadata["year"])
        if (persist && dao.insertRemoteMovie(row) == -1L) return RemoteVodSelection.Unresolved.RESERVED_KEY
        return RemoteVodSelection.Movie(row)
    }

    private suspend fun selectSeries(p: PlaylistEntity, e: VodCatalogEntry.Title, membership: String?,
                                     aliases: List<String>, persist: Boolean): RemoteVodSelection {
        val dao = db.vod()
        if (membership != null) {
            val exact = dao.remoteSeriesMembership(p.id, membership)
            if (exact.size > 1) return RemoteVodSelection.Unresolved.AMBIGUOUS
            exact.singleOrNull()?.let { return RemoteVodSelection.Series(it) }
        }
        val searchKey = VPortalIdentity.searchSeriesMembership(e.title, e.locator)
            ?: return RemoteVodSelection.Unresolved.CATEGORY_REQUIRED
        // A season can share a provider ID with other seasons. Reuse a stored title only
        // for its exact episode request and title, never just a shared provider-ID alias.
        val candidates = aliases.flatMap { dao.remoteSeriesAlias(p.id, it) }.distinctBy { it.seriesId }
        val exactRoute = candidates.filter {
            VPortalIdentity.searchSeriesMembership(it.name, it.portalCommand) == searchKey
        }
        if (exactRoute.size > 1) return RemoteVodSelection.Unresolved.AMBIGUOUS
        if (membership == null) {
            exactRoute.singleOrNull()?.let { return RemoteVodSelection.Series(it) }
            val saved = dao.remoteSeriesMembership(p.id, searchKey)
            if (saved.size > 1) return RemoteVodSelection.Unresolved.AMBIGUOUS
            saved.singleOrNull()?.let {
                return if (VPortalIdentity.searchSeriesMembership(it.name, it.portalCommand) == searchKey)
                    RemoteVodSelection.Series(it) else RemoteVodSelection.Unresolved.RESERVED_KEY
            }
            if (candidates.any { it.name.trim().equals(e.title.trim(), ignoreCase = true) })
                return RemoteVodSelection.Unresolved.AMBIGUOUS
        } else {
            // A title saved from search may later be opened from its category, retaining
            // the same history key. Do not merge two real category memberships.
            exactRoute.singleOrNull()?.takeIf {
                VPortalIdentity.isSearchMembership(it.portalId, searchKey)
            }?.let { return RemoteVodSelection.Series(it) }
            if (candidates.isNotEmpty()) return RemoteVodSelection.Unresolved.AMBIGUOUS
        }
        if (dao.hasLegacyRemoteSeries(p.id)) return RemoteVodSelection.Unresolved.LEGACY_IDENTITIES
        if (aliases.isEmpty()) return RemoteVodSelection.Unresolved.CATEGORY_REQUIRED
        val durableMembership = membership ?: searchKey
        val id = StalkerLibrary.stableId("vportal-series", durableMembership)
        if (dao.seriesItem(p.id, id) != null || dao.remoteKeyHasUserState(p.id, "series:$id", id))
            return RemoteVodSelection.Unresolved.RESERVED_KEY
        val row = SeriesEntity(p.id, id, e.title, e.categoryPath, e.poster, e.plot, e.metadata["rating"],
            e.metadata["genre"], e.metadata["year"], Int.MAX_VALUE, System.currentTimeMillis(),
            castNames = e.metadata["actors"], director = e.metadata["director"],
            portalId = VPortalIdentity.encode(durableMembership, aliases.toSet()), portalCommand = e.locator)
        if (persist && dao.insertRemoteSeries(row) == -1L) return RemoteVodSelection.Unresolved.RESERVED_KEY
        return RemoteVodSelection.Series(row)
    }
}
