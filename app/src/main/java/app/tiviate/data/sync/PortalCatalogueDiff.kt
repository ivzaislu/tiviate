package app.tiviate.data.sync

import app.tiviate.data.db.MovieEntity
import app.tiviate.data.db.SeriesEntity
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.TiviateDatabase

/** Compare actual content, not the timestamp of this scan. Track presence in memory rather
 * than rewriting every row merely to mark it seen. Only an authoritative traversal may prune.
 * Repository syncLock serializes catalogue writers and source deletion. */
internal class PortalCatalogueDiff(private val db: TiviateDatabase, private val p: PlaylistEntity,
                                   private val full: Boolean, private val legacy: Boolean?) {
    private val dao = db.vod()
    private val oldMovies = if (full && p.loadMovies && legacy != false) dao.movieIdsBlocking(p.id).toHashSet() else hashSetOf()
    private val oldSeries = if (full && p.loadSeries) dao.seriesIdsBlocking(p.id, legacy).toHashSet() else hashSetOf()
    var changed = 0
        private set
    var unchanged = 0
        private set
    var removed = 0
        private set

    var inserted = 0
        private set
    var updated = 0
        private set
    private var movieCommandChanges = 0
    private var moviePosterChanges = 0
    private var movieCategoryChanges = 0

    /** Counters only: never expose commands, signed URLs, credentials or titles to logs.
     * Field counters can overlap when one movie has multiple changed fields. */
    fun diagnostics(): String =
        "inserted=$inserted updated=$updated movieCommandChanges=$movieCommandChanges " +
            "moviePosterChanges=$moviePosterChanges movieCategoryChanges=$movieCategoryChanges"

    fun save(movies: List<MovieEntity>, series: List<SeriesEntity>) {
        val changedMovies = ArrayList<MovieEntity>()
        val changedSeries = ArrayList<SeriesEntity>()
        for (batch in movies.chunked(500)) {
            val stored = dao.storedMoviesBlocking(p.id, batch.map { it.streamId }).associateBy { it.streamId }
            for (row in batch) {
                val old = stored[row.streamId]
                val next = if (old == null) row.copy(addedAt = row.addedAt ?: row.syncStamp)
                else row.copy(addedAt = row.addedAt ?: old.addedAt,
                    sortIndex = if (old.category == row.category) old.sortIndex else row.sortIndex)
                if (old != null && next.copy(syncStamp = old.syncStamp) == old) unchanged++ else {
                    changedMovies.add(next)
                    if (old == null) inserted++ else {
                        updated++
                        if (next.portalCommand != old.portalCommand) movieCommandChanges++
                        if (next.poster != old.poster) moviePosterChanges++
                        if (next.category != old.category) movieCategoryChanges++
                    }
                }
                oldMovies.remove(row.streamId)
            }
        }
        for (batch in series.chunked(500)) {
            val stored = dao.storedSeriesBlocking(p.id, batch.map { it.seriesId }).associateBy { it.seriesId }
            for (row in batch) {
                val old = stored[row.seriesId]
                val next = if (old != null && old.category == row.category) row.copy(sortIndex = old.sortIndex) else row
                if (old != null && next.copy(syncStamp = old.syncStamp) == old) unchanged++ else {
                    changedSeries.add(next)
                    if (old == null) inserted++ else updated++
                }
                oldSeries.remove(row.seriesId)
            }
        }
        // No write transaction or Room invalidation for an unchanged batch.
        if (changedMovies.isNotEmpty() || changedSeries.isNotEmpty()) {
            db.runInTransaction {
                changedMovies.chunked(500).forEach(dao::upsertMoviesBlocking)
                changedSeries.chunked(500).forEach(dao::upsertSeriesBlocking)
            }
            changed += changedMovies.size + changedSeries.size
        }
    }

    fun complete() {
        if (!full || oldMovies.isEmpty() && oldSeries.isEmpty()) return
        db.runInTransaction {
            oldMovies.toList().chunked(500).forEach { removed += dao.deleteMovieIdsBlocking(p.id, it) }
            oldSeries.toList().chunked(500).forEach { removed += dao.deleteSeriesIdsBlocking(p.id, it) }
        }
    }
}
