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

/** Reuse the existing MovieEntity and SeriesEntity opaque portal columns; no schema change. */
internal class VPortalLibrary(private val http: OkHttpClient) {
    class Batch(val movies: List<MovieEntity>, val series: List<SeriesEntity>)

    private fun client(p: PlaylistEntity) = VPortalClient(
        VPortalLink.of(p.url, p.xtreamPass) ?: throw SyncException("Invalid VPortal connection"), http
    )

    suspend fun validate(p: PlaylistEntity) = client(p).validateAccess()

    suspend fun importCatalog(p: PlaylistEntity, stamp: Long, onPage: (Batch) -> Unit) {
        var sort = 0
        val keys = HashSet<Long>()
        client(p).catalogue { items ->
            val movies = ArrayList<MovieEntity>()
            val series = ArrayList<SeriesEntity>()
            items.forEach { item ->
                when (item.kind) {
                    VPortalClient.Kind.MOVIE -> if (p.loadMovies) {
                        val key = StalkerLibrary.stableId("vportal-movie", item.id)
                        if (!keys.add(key)) throw SyncException("Duplicate VPortal key")
                        movies += MovieEntity(p.id, key, item.title, item.category, item.poster, item.metadata["rating"],
                            "mp4", null, sort++, stamp, portalId = item.id, portalCommand = item.locator,
                            portalPlot = item.plot, portalGenre = item.metadata["genre"], portalYear = item.metadata["year"])
                    }
                    VPortalClient.Kind.SERIES -> if (p.loadSeries) {
                        val key = StalkerLibrary.stableId("vportal-series", item.id)
                        if (!keys.add(key)) throw SyncException("Duplicate VPortal key")
                        series += SeriesEntity(p.id, key, item.title, item.category, item.poster, item.plot,
                            item.metadata["rating"], item.metadata["genre"], item.metadata["year"], sort++, stamp,
                            castNames = item.metadata["actors"], director = item.metadata["director"],
                            portalId = item.id, portalCommand = item.locator)
                    }
                    VPortalClient.Kind.EPISODE -> throw SyncException("Unexpected VPortal catalogue episode")
                }
            }
            if (movies.isNotEmpty() || series.isNotEmpty()) onPage(Batch(movies, series))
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
