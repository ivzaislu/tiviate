package app.tiviate.data.sync

import app.tiviate.core.xtream.XtreamCategory
import app.tiviate.core.xtream.XtreamCredentials
import app.tiviate.core.xtream.XtreamJson
import app.tiviate.core.xtream.XtreamUrls
import app.tiviate.core.xtream.XtreamVodJson
import app.tiviate.data.LibraryRepository
import app.tiviate.data.db.MovieEntity
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.stalker.StalkerLibrary
import app.tiviate.data.vportal.VPortalLibrary
import app.tiviate.data.stalker.StalkerPortal
import app.tiviate.data.db.SeriesEntity
import app.tiviate.data.db.TiviateDatabase
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient

/**
 * Movies & Series of an Xtream account. Loaded after the live channels (which never wait for it);
 * a failure leaves the previous lists in place.
 */
class LibrarySyncer(
    private val db: TiviateDatabase,
    private val http: OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val stalker: StalkerPortal = StalkerPortal(http),
    private val catalogueWait: suspend (Long) -> Unit = { delay(it) },
) {
    private val _problems = MutableStateFlow<Map<Long, String>>(emptyMap())
    /** Why the last load of a playlist's films or series failed (shown on an empty Movies & Series tab). */
    val problems: StateFlow<Map<Long, String>> = _problems
    private val _active = MutableStateFlow<Set<Long>>(emptySet())
    val active: StateFlow<Set<Long>> = _active

    /** Big panels take a while to start sending these lists: more patience than for the live channels. */
    private val slow = http.newBuilder().readTimeout(90, TimeUnit.SECONDS).build()

    /**
     * Returns how many films and series were loaded (0 for playlists without an Xtream login). Films and series load on their own:
     * one failing keeps that list as it was and still loads the other; it then throws the first failure.
     */
    suspend fun sync(playlistId: Long): Int {
        _active.update { it + playlistId }
        try { return syncInternal(playlistId) }
        finally { _active.update { it - playlistId } }
    }

    private suspend fun syncInternal(playlistId: Long): Int = withContext(Dispatchers.IO) {
        val p = db.playlists().get(playlistId) ?: return@withContext 0
        if (p.type == PlaylistType.VPORTAL) {
            try {
                val stamp = clock()
                val count = syncVPortal(p, stamp)
                db.playlists().markSynced(p.id, stamp, null)
                _problems.update { it - p.id }
                app.tiviate.data.EventLog.note("VPortal", "playlist=$playlistId catalogue complete: $count titles")
                return@withContext count
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val reason = app.tiviate.data.Logs.clean(e.message ?: "VPortal sync failed")
                _problems.update { it + (p.id to reason) }
                db.playlists().setError(p.id, reason)
                app.tiviate.data.EventLog.note("VPortal", "playlist=$playlistId catalogue incomplete")
                throw e
            }
        }
        if (p.type == PlaylistType.STALKER) {
            app.tiviate.data.EventLog.note("Stalker VOD", "playlist=$playlistId sync started (movies=${p.loadMovies}, series=${p.loadSeries})")
            try {
                val count = syncStalker(p, clock())
                _problems.update { it - p.id }
                app.tiviate.data.EventLog.note("Stalker VOD", "playlist=$playlistId sync complete: $count titles")
                return@withContext count
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = app.tiviate.data.Logs.clean(e.message ?: e.javaClass.simpleName)
                _problems.update { it + (p.id to reason) }
                app.tiviate.data.EventLog.note("Stalker VOD", "playlist=$playlistId sync failed: $reason")
                throw e
            }
        }
        val creds = LibraryRepository.libraryCreds(p) ?: run {
            // An M3U link edited away from a panel's: what the old one loaded can't be played any more.
            db.vod().deleteMovies(p.id)
            db.vod().deleteSeries(p.id)
            return@withContext 0
        }
        val stamp = clock()
        // What to load (Settings → Playlists): a list turned off is emptied, not asked for.
        val movies = if (p.loadMovies) runCatching { syncMovies(p, creds, stamp) } else runCatching { db.vod().deleteMovies(p.id); 0 }
        val series = if (p.loadSeries) runCatching { syncSeries(p, creds, stamp) } else runCatching { db.vod().deleteSeries(p.id); 0 }
        val failure = movies.exceptionOrNull() ?: series.exceptionOrNull()
        _problems.update { if (failure == null) it - p.id else it + (p.id to (failure.message ?: failure.javaClass.simpleName)) }
        if (failure is CancellationException) throw failure
        failure?.let { throw it }
        movies.getOrThrow() + series.getOrThrow()
    }

    /** Import movies and series independently so a large movie library cannot delay the series tab. */
    private suspend fun syncStalker(p: PlaylistEntity, stamp: Long): Int = coroutineScope {
        val adapter = StalkerLibrary(stalker, catalogueWait)
        if (!p.loadMovies) db.vod().deleteMovies(p.id)
        if (!p.loadSeries) db.vod().deleteSeries(p.id)

        suspend fun importType(type: String): Result<Int> {
            var count = 0
            val movies = ArrayList<MovieEntity>(STALKER_BATCH)
            val series = ArrayList<SeriesEntity>(STALKER_BATCH)
            var lastWrite = System.nanoTime()
            var storageFailed = false
            fun flush() {
                if (movies.isEmpty() && series.isEmpty()) return
                try {
                    db.runInTransaction {
                        movies.chunked(BATCH).forEach(db.vod()::upsertMoviesBlocking)
                        series.chunked(BATCH).forEach(db.vod()::upsertSeriesBlocking)
                    }
                } catch (e: Exception) {
                    storageFailed = true
                    throw e
                }
                count += movies.size + series.size
                movies.clear()
                series.clear()
                lastWrite = System.nanoTime()
                app.tiviate.data.EventLog.note("Stalker VOD", "playlist=${p.id} $type saved=$count")
            }
            return try {
                adapter.importCatalog(p, type, stamp) { batch ->
                    if (p.loadMovies && type == "vod") movies.addAll(batch.movies)
                    if (p.loadSeries) series.addAll(batch.series)
                    // First page is visible immediately. Coalesce later tiny pages.
                    if (CatalogueBatchPolicy.shouldFlush(count, movies.size + series.size, System.nanoTime() - lastWrite)) flush()
                }
                flush()
                // Only prune this catalogue after all its pages were fetched and written successfully.
                db.runInTransaction {
                    if (p.loadMovies && type == "vod") db.vod().deleteStaleMoviesBlocking(p.id, stamp)
                    if (p.loadSeries) db.vod().deleteStaleStalkerSeriesBlocking(p.id, type == "vod", stamp)
                }
                app.tiviate.data.EventLog.note("Stalker VOD", "playlist=${p.id} $type complete: $count titles")
                Result.success(count)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!storageFailed) {
                    try { flush() } catch (write: Exception) { e.addSuppressed(write) }
                }
                val reason = app.tiviate.data.Logs.clean(e.message ?: e.javaClass.simpleName)
                app.tiviate.data.EventLog.note("Stalker VOD", "playlist=${p.id} $type partial after saving $count titles: $reason")
                _problems.update { it + (p.id to reason) }
                Result.failure(e)
            }
        }

        val jobs = buildList {
            // Legacy portals include their series in VOD.
            if (p.loadMovies || p.loadSeries) add(async { importType("vod") })
            if (p.loadSeries) add(async { importType("series") })
        }
        val results = jobs.awaitAll()
        results.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
        results.sumOf { it.getOrThrow() }
    }

    private suspend fun syncVPortal(p: PlaylistEntity, stamp: Long): Int {
        if (!p.loadMovies) db.vod().deleteMovies(p.id)
        if (!p.loadSeries) db.vod().deleteSeries(p.id)
        if (!p.loadMovies && !p.loadSeries) return 0
        var count = 0
        val movies = ArrayList<MovieEntity>(STALKER_BATCH)
        val series = ArrayList<SeriesEntity>(STALKER_BATCH)
        var lastWrite = System.nanoTime()
        var storageFailed = false
        fun flush() {
            if (movies.isEmpty() && series.isEmpty()) return
            try {
                db.runInTransaction {
                    val dao = db.vod()
                    movies.chunked(BATCH).forEach { batch ->
                        val known = dao.storedMoviesBlocking(p.id, batch.map { it.streamId }).associateBy { it.streamId }
                        dao.upsertMoviesBlocking(batch.map { row ->
                            val old = known[row.streamId]
                            // First seen locally, not a provider release date. Keep the date across refreshes.
                            row.copy(addedAt = old?.addedAt ?: old?.syncStamp ?: stamp)
                        })
                    }
                    series.chunked(BATCH).forEach(dao::upsertSeriesBlocking)
                }
            } catch (e: Exception) { storageFailed = true; throw e }
            count += movies.size + series.size
            movies.clear()
            series.clear()
            lastWrite = System.nanoTime()
            app.tiviate.data.EventLog.note("VPortal", "playlist=" + p.id + " saved=$count")
        }
        try {
            val oldMovies = if (p.loadMovies) db.vod().vportalMoviesBlocking(p.id) else emptyList()
            val oldSeries = if (p.loadSeries) db.vod().vportalSeriesBlocking(p.id) else emptyList()
            VPortalLibrary(http).importCatalog(p, stamp, oldMovies, oldSeries) { batch ->
                movies.addAll(batch.movies)
                series.addAll(batch.series)
                if (CatalogueBatchPolicy.shouldFlush(count, movies.size + series.size, System.nanoTime() - lastWrite)) flush()
            }
            flush()
            if (count == 0) throw SyncException("VPortal returned no titles; existing catalogue kept")
            db.runInTransaction {
                if (p.loadMovies) db.vod().deleteStaleMoviesBlocking(p.id, stamp)
                if (p.loadSeries) db.vod().deleteStaleSeriesBlocking(p.id, stamp)
            }
            return count
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (!storageFailed) try { flush() } catch (write: Exception) { e.addSuppressed(write) }
            throw e
        }
    }

    private fun syncMovies(p: PlaylistEntity, creds: XtreamCredentials, stamp: Long): Int {
        val http = slow
        val movieCats = rank(http.getOrThrow(XtreamUrls.api(creds, "get_vod_categories"), p.userAgent, "Movie groups").use { XtreamJson.categories(it.body.source()) })
        val movies = ArrayList<MovieEntity>(BATCH)
        var position = 0
        val movieCount = http.getOrThrow(XtreamUrls.api(creds, "get_vod_streams"), p.userAgent, "Movies").use { response ->
            XtreamVodJson.movies(response.body.source()) { m ->
                val (category, rank) = movieCats[m.categoryId] ?: (null to movieCats.size)
                movies += MovieEntity(p.id, m.streamId, m.name, category, m.poster, m.rating, m.extension, m.addedAt, sortIndex(rank, ++position), stamp)
                if (movies.size >= BATCH) { db.vod().upsertMoviesBlocking(ArrayList(movies)); movies.clear() }
            }
        }
        if (movies.isNotEmpty()) db.vod().upsertMoviesBlocking(movies)
        // Only after the list arrived in full: what the provider dropped goes.
        db.vod().deleteStaleMoviesBlocking(p.id, stamp)
        return movieCount
    }

    private fun syncSeries(p: PlaylistEntity, creds: XtreamCredentials, stamp: Long): Int {
        val http = slow
        val seriesCats = rank(http.getOrThrow(XtreamUrls.api(creds, "get_series_categories"), p.userAgent, "Series groups").use { XtreamJson.categories(it.body.source()) })
        val series = ArrayList<SeriesEntity>(BATCH)
        var position = 0
        val seriesCount = http.getOrThrow(XtreamUrls.api(creds, "get_series"), p.userAgent, "Series").use { response ->
            XtreamVodJson.series(response.body.source()) { s ->
                val (category, rank) = seriesCats[s.categoryId] ?: (null to seriesCats.size)
                series += SeriesEntity(
                    p.id, s.seriesId, s.name, category, s.cover, s.plot, s.rating, s.genre, s.year, sortIndex(rank, ++position), stamp,
                    backdrop = s.backdrop, trailer = s.trailer, lastModified = s.lastModified, castNames = s.cast, director = s.director,
                )
                if (series.size >= BATCH) { db.vod().upsertSeriesBlocking(ArrayList(series)); series.clear() }
            }
        }
        if (series.isNotEmpty()) db.vod().upsertSeriesBlocking(series)
        db.vod().deleteStaleSeriesBlocking(p.id, stamp)
        return seriesCount
    }

    /** Category id → (name, position in the provider's order). */
    private fun rank(list: List<XtreamCategory>): Map<String, Pair<String, Int>> =
        list.withIndex().associate { (i, c) -> c.id to (c.name to i) }

    private companion object {
        const val BATCH = 500
        const val STALKER_BATCH = CatalogueBatchPolicy.ROWS
        /** Items keep the provider's order inside their category; categories keep theirs. */
        const val BAND = 1_000_000

        fun sortIndex(rank: Int, position: Int): Int =
            (rank.toLong() * BAND + position % BAND).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
