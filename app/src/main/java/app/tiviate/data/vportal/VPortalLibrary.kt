package app.tiviate.data.vportal

import app.tiviate.core.xtream.XtreamDetails
import app.tiviate.core.xtream.XtreamEpisode
import app.tiviate.core.xtream.XtreamSeriesInfo
import app.tiviate.data.db.MovieEntity
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.SeriesEntity
import app.tiviate.data.stalker.StalkerLibrary
import app.tiviate.data.sync.SyncException
import okhttp3.OkHttpClient
import kotlinx.coroutines.ensureActive

/** Reuse the existing MovieEntity and SeriesEntity opaque portal columns; no schema change. */
internal class VPortalLibrary(private val http: OkHttpClient) {
    class Batch(val movies: List<MovieEntity>, val series: List<SeriesEntity>)

    private fun client(p: PlaylistEntity) = VPortalClient(
        VPortalLink.of(p.url, p.xtreamPass) ?: throw SyncException("Invalid VPortal connection"), http
    )

    suspend fun validate(p: PlaylistEntity) = client(p).validateAccess()

    suspend fun importCatalog(p: PlaylistEntity, stamp: Long, oldMovies: List<VPortalIdentity.Stored> = emptyList(),
                              oldSeries: List<VPortalIdentity.Stored> = emptyList(), full: Boolean = true, onPage: (Batch) -> Unit) {
        var sort = 0
        val movieIndex = VPortalIdentity.Index(oldMovies, false)
        val seriesIndex = VPortalIdentity.Index(oldSeries, true)
        data class Pending(val item: VPortalClient.Item, val sort: Int)
        val pending = ArrayList<Pending>()

        fun emit(rows: List<Pair<Pending, Long>>) {
            val movies = ArrayList<MovieEntity>()
            val series = ArrayList<SeriesEntity>()
            for ((entry, key) in rows) {
                val item = entry.item
                val portalId = VPortalIdentity.encode(item.id, item.aliases)
                if (item.kind == VPortalClient.Kind.MOVIE) {
                    movies += MovieEntity(p.id, key, item.title, item.category, item.poster, item.metadata["rating"],
                        "mp4", null, entry.sort, stamp, portalId = portalId, portalCommand = item.locator,
                        portalPlot = item.plot, portalGenre = item.metadata["genre"], portalYear = item.metadata["year"])
                } else {
                    series += SeriesEntity(p.id, key, item.title, item.category, item.poster, item.plot,
                        item.metadata["rating"], item.metadata["genre"], item.metadata["year"], entry.sort, stamp,
                        castNames = item.metadata["actors"], director = item.metadata["director"],
                        portalId = portalId, portalCommand = item.locator)
                }
            }
            if (movies.isNotEmpty() || series.isNotEmpty()) onPage(Batch(movies, series))
        }
        client(p).catalogue(full) { items ->
            val ready = ArrayList<Pair<Pending, Long>>()
            for (item in items) {
                val index = when (item.kind) {
                    VPortalClient.Kind.MOVIE -> if (p.loadMovies) movieIndex else continue
                    VPortalClient.Kind.SERIES -> if (p.loadSeries) seriesIndex else continue
                    VPortalClient.Kind.EPISODE -> throw SyncException("Unexpected VPortal catalogue episode")
                }
                val entry = Pending(item, sort++)
                val key = index.offer(item.id, item.aliases)
                if (key == null) pending += entry else ready += entry to key
            }
            emit(ready)
        }
        // Only a successful full traversal can prove a move is unambiguous. On a partial scan
        // deferred rows remain untouched, and the old catalogue and watch keys are retained.
        if (!full) return // no proof of unique category moves from a sample
        pending.chunked(200).forEach { batch ->
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            emit(batch.map { entry ->
                val index = if (entry.item.kind == VPortalClient.Kind.MOVIE) movieIndex else seriesIndex
                entry to index.finish(entry.item.id, entry.item.aliases)
            })
        }
    }

    suspend fun seriesInfo(p: PlaylistEntity, series: SeriesEntity): XtreamSeriesInfo {
        val route = series.portalCommand ?: throw SyncException("Missing VPortal series route")
        val episodes = client(p).episodes(route).map { item ->
            val id = StalkerLibrary.stableId("vportal-episode:" + series.seriesId, item.id)
            XtreamEpisode(id, item.season, item.episode, item.title, "mp4", item.plot,
                item.poster ?: series.cover, null, portalCommand = item.locator)
        }
        if (episodes.map { it.id }.toSet().size != episodes.size) throw SyncException("Duplicate VPortal episode key")
        return XtreamSeriesInfo(XtreamDetails(plot = series.plot, genre = series.genre, year = series.year, rating = series.rating),
            episodes.sortedWith(compareBy({ it.season }, { it.episode })))
    }

    fun resolve(p: PlaylistEntity, route: String): String = client(p).resolve(route)
}
