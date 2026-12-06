package app.tiviate.data.catalog

import app.tiviate.data.LibraryRepository
import app.tiviate.data.LibrarySources
import app.tiviate.data.db.MovieEntity
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.db.SeriesEntity
import app.tiviate.data.sync.SyncException

/** One request lane per remote endpoint; Xtream/M3U use the existing Room search. */
internal class GlobalVodTarget(
    val playlist: PlaylistEntity,
    val nativeSeries: Boolean,
    val kinds: Set<VodCatalogKind>,
) {
    val key = "${playlist.id}:${if (nativeSeries) "series" else "vod"}"
    fun open(library: LibraryRepository): RemoteVodSession? =
        if (playlist.type == PlaylistType.STALKER) library.openStalkerCatalogue(playlist, nativeSeries)
        else library.openRemoteCatalogue(playlist)
    override fun toString() = "GlobalVodTarget(redacted)"
}

internal class GlobalVodLocalHit(
    val playlistId: Long,
    val kind: VodCatalogKind,
    val localId: Long,
    val title: String,
    val portalId: String?,
    val legacy: Boolean? = null,
) {
    companion object {
        fun movie(row: MovieEntity) = GlobalVodLocalHit(row.playlistId, VodCatalogKind.MOVIE,
            row.streamId, row.name, row.portalId)
        fun series(row: SeriesEntity) = GlobalVodLocalHit(row.playlistId, VodCatalogKind.SERIES,
            row.seriesId, row.name, row.portalId, row.portalLegacy)
    }
}

internal object GlobalVodSearch {
    fun targets(playlists: List<PlaylistEntity>): List<GlobalVodTarget> {
        val movies = LibrarySources.eligible(playlists, false).map { it.id }.toSet()
        val series = LibrarySources.eligible(playlists, true).map { it.id }.toSet()
        return playlists.flatMap { p ->
            val kinds = buildSet {
                if (p.id in movies) add(VodCatalogKind.MOVIE)
                if (p.id in series) add(VodCatalogKind.SERIES)
            }
            if (kinds.isEmpty()) emptyList()
            else when (p.type) {
                PlaylistType.VPORTAL -> listOf(GlobalVodTarget(p, false, kinds))
                PlaylistType.STALKER -> buildList {
                    add(GlobalVodTarget(p, false, kinds)) // native VOD includes legacy series
                    if (VodCatalogKind.SERIES in kinds)
                        add(GlobalVodTarget(p, true, setOf(VodCatalogKind.SERIES)))
                }
                else -> emptyList()
            }
        }
    }

    /** Hidden groups cannot safely be enforced against unscoped remote search responses. */
    fun allowedKinds(target: GlobalVodTarget, hiddenKeys: List<String>): Set<VodCatalogKind> =
        target.kinds.filterTo(mutableSetOf()) { kind ->
            val prefix = if (kind == VodCatalogKind.MOVIE) "mcat:" else "scat:"
            hiddenKeys.none { it.startsWith(prefix) }
        }

    fun visible(page: VodCatalogPage, kinds: Set<VodCatalogKind>, query: String): List<VodCatalogEntry.Title> {
        if (page.entries.size > 300) throw SyncException("Search response too large; narrow the query")
        return page.entries.filterIsInstance<VodCatalogEntry.Title>()
            .filter { it.kind in kinds && it.title.contains(query, ignoreCase = true) }
    }

    /** Suppress only definite Stalker local-key matches. VPortal global aliases alone do not
     * prove category membership; preserve those candidates instead of hiding a different title. */
    fun alreadyLocal(target: GlobalVodTarget, entry: VodCatalogEntry.Title, local: List<GlobalVodLocalHit>): Boolean {
        if (target.playlist.type != PlaylistType.STALKER) return false
        return local.any { hit ->
            hit.playlistId == target.playlist.id && hit.kind == entry.kind &&
                entry.membershipId == (if (hit.kind == VodCatalogKind.MOVIE) "movie:"
                    else if (hit.legacy == true) "legacy:" else "series:") + hit.localId
        }
    }

    fun samePage(first: VodCatalogPage, second: VodCatalogPage): Boolean {
        fun identities(page: VodCatalogPage) = page.entries.map { entry ->
            when (entry) {
                is VodCatalogEntry.Category -> "category:" + entry.key
                is VodCatalogEntry.Title -> entry.kind.name + ":" +
                    (entry.membershipId ?: entry.aliases.takeIf { it.isNotEmpty() }?.sorted()?.joinToString(":")
                        ?: entry.title)
            }
        }.sorted()
        return first.entries.isNotEmpty() && identities(first) == identities(second)
    }
}
