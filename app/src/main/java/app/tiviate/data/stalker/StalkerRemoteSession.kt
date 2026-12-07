package app.tiviate.data.stalker

import androidx.room.withTransaction
import app.tiviate.data.catalog.CachedVodCatalogSource
import app.tiviate.data.catalog.RemoteVodSelection
import app.tiviate.data.catalog.RemoteVodSession
import app.tiviate.data.catalog.VodCatalogEntry
import app.tiviate.data.catalog.VodCatalogKind
import app.tiviate.data.db.MovieEntity
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.db.SeriesEntity
import app.tiviate.data.db.TiviateDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Browsing never writes; explicit selection uses the same keys as the full Stalker import. */
internal class StalkerRemoteSession(
    private val db: TiviateDatabase,
    private val playlist: PlaylistEntity,
    private val source: StalkerRemoteCatalogue,
    private val cache: CachedVodCatalogSource = CachedVodCatalogSource(source),
) : RemoteVodSession {
    override suspend fun root() = cache.root()
    override suspend fun page(cursor: app.tiviate.data.catalog.VodCatalogCursor) = cache.page(cursor)
    override suspend fun search(query: String) = cache.search(query)
    override fun allCursor(sort: String) = source.allCursor(sort)
    override fun sortedCursor(cursor: app.tiviate.data.catalog.VodCatalogCursor, sort: String) = source.sortedCursor(cursor, sort)
    override suspend fun clearCache() = cache.clear()

    override suspend fun select(entry: VodCatalogEntry.Title, persist: Boolean): RemoteVodSelection = withContext(Dispatchers.IO) {
        require(source.owns(entry)) { "Catalogue title belongs to another source" }
        db.withTransaction {
            val p = db.playlists().get(playlist.id)
            if (p == null || !p.enabled || p.type != PlaylistType.STALKER ||
                p.url != playlist.url || p.xtreamUser != playlist.xtreamUser || p.userAgent != playlist.userAgent)
                return@withTransaction RemoteVodSelection.Unresolved.SOURCE_CHANGED
            val series = entry.kind == VodCatalogKind.SERIES
            if (series && !p.loadSeries || !series && !p.loadMovies)
                return@withTransaction RemoteVodSelection.Unresolved.DISABLED_TYPE
            val locator = JSONObject(entry.locator)
            val opaque = locator.getString("id")
            val legacy = locator.getBoolean("legacy")
            val namespace = if (!series) "movie" else if (legacy) "legacy" else "series"
            val id = StalkerLibrary.stableId(namespace, opaque)
            require(entry.membershipId == "$namespace:$id")
            val dao = db.vod()
            val command = locator.optString("command").takeIf { it.isNotBlank() }
            val stamp = System.currentTimeMillis()
            if (series) {
                val old = dao.seriesItem(p.id, id)
                if (old != null) return@withTransaction if (old.portalId == opaque && old.portalLegacy == legacy)
                    RemoteVodSelection.Series(old) else RemoteVodSelection.Unresolved.RESERVED_KEY
                if (dao.remoteKeyHasUserState(p.id, "series:$id", id))
                    return@withTransaction RemoteVodSelection.Unresolved.RESERVED_KEY
                val row = SeriesEntity(p.id, id, entry.title, entry.categoryPath, entry.poster, entry.plot,
                    entry.metadata["rating"], entry.metadata["genre"], entry.metadata["year"], Int.MAX_VALUE, stamp,
                    portalId = opaque, portalCommand = command, portalLegacy = legacy,
                    portalEpisodes = locator.optString("episodes"))
                if (persist && dao.insertRemoteSeries(row) == -1L) RemoteVodSelection.Unresolved.RESERVED_KEY
                else RemoteVodSelection.Series(row)
            } else {
                val old = dao.movie(p.id, id)
                if (old != null) return@withTransaction if (old.portalId == opaque)
                    RemoteVodSelection.Movie(old) else RemoteVodSelection.Unresolved.RESERVED_KEY
                if (command == null || dao.remoteKeyHasUserState(p.id, "movie:$id", null))
                    return@withTransaction RemoteVodSelection.Unresolved.RESERVED_KEY
                val extension = command.substringBefore('?').substringAfterLast('.', "").lowercase()
                    .takeIf { it in setOf("mp4", "mkv", "ts", "m3u8", "mpg", "avi", "webm") } ?: "mp4"
                val row = MovieEntity(p.id, id, entry.title, entry.categoryPath, entry.poster, entry.metadata["rating"],
                    extension, null, Int.MAX_VALUE, stamp, opaque, command, entry.plot,
                    entry.metadata["genre"], entry.metadata["year"])
                if (persist && dao.insertRemoteMovie(row) == -1L) RemoteVodSelection.Unresolved.RESERVED_KEY
                else RemoteVodSelection.Movie(row)
            }
        }
    }
}
