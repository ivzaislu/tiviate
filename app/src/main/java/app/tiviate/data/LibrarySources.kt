package app.tiviate.data

import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType

/** A library selection is independent of the live TV selection. No cross-provider ID merging. */
object LibrarySources {
    fun eligible(sources: List<PlaylistEntity>, series: Boolean): List<PlaylistEntity> =
        sources.filter { it.enabled && (if (series) it.loadSeries else it.loadMovies) &&
            runCatching { LibraryRepository.supportsLibrary(it) }.getOrDefault(false) }

    fun select(sources: List<PlaylistEntity>, series: Boolean, preferred: Long?, live: Long?): PlaylistEntity? {
        val available = eligible(sources, series)
        return available.firstOrNull { it.id == preferred } ?: available.firstOrNull { it.id == live } ?: available.firstOrNull()
    }

    fun live(sources: List<PlaylistEntity>, preferred: Long?): PlaylistEntity? {
        val available = sources.filter { it.enabled && it.loadLive && it.type != PlaylistType.VPORTAL }
        return available.firstOrNull { it.id == preferred } ?: available.firstOrNull()
    }
}
