package app.tiviate.data

import app.tiviate.data.catalog.GlobalVodSearch
import app.tiviate.data.catalog.GlobalVodLocalHit
import app.tiviate.data.catalog.VodCatalogEntry
import app.tiviate.data.catalog.VodCatalogKind
import app.tiviate.data.catalog.VodCatalogPage
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import org.junit.Assert.*
import org.junit.Test

class LibrarySourcesTest {
    private val stalker = PlaylistEntity(id = 1L, name = "Stalker", type = PlaylistType.STALKER, url = "https://example.test/")
    private val portal = PlaylistEntity(id = 2L, name = "VPortal", type = PlaylistType.VPORTAL, url = "https://example.test/", loadLive = false)
    @Test fun globalSearchPlansOnlyEnabledRemoteEndpointsAndPreservesLegacySeries() {
        val xtream = stalker.copy(id = 3, type = PlaylistType.XTREAM)
        val disabled = stalker.copy(id = 4, enabled = false)
        val targets = GlobalVodSearch.targets(listOf(stalker, portal, xtream, disabled))
        assertEquals(listOf("1:vod", "1:series", "2:vod"), targets.map { it.key })
        assertEquals(setOf(VodCatalogKind.MOVIE, VodCatalogKind.SERIES), targets[0].kinds)
        assertEquals(setOf(VodCatalogKind.SERIES), targets[1].kinds)
        assertEquals(listOf("1:vod"), GlobalVodSearch.targets(listOf(stalker.copy(loadSeries = false))).map { it.key })
        assertEquals(setOf(VodCatalogKind.SERIES),
            GlobalVodSearch.allowedKinds(targets[0], listOf("mcat:Hidden")))
        assertTrue(GlobalVodSearch.allowedKinds(targets[1], listOf("scat:Hidden")).isEmpty())
    }

    @Test fun globalSearchOnlyDeduplicatesDefinitePlaylistScopedKeys() {
        val targets = GlobalVodSearch.targets(listOf(stalker, portal))
        fun entry(kind: VodCatalogKind, membership: String?, name: String = "Film") =
            VodCatalogEntry.Title(name, kind, membership, emptySet(), null, null, null, emptyMap(), "route")
        val film = entry(VodCatalogKind.MOVIE, "movie:42")
        val legacy = entry(VodCatalogKind.SERIES, "legacy:43")
        val local = listOf(
            GlobalVodLocalHit(1, VodCatalogKind.MOVIE, 42, "Film", "remote-id"),
            GlobalVodLocalHit(1, VodCatalogKind.SERIES, 43, "Film", "legacy-id", true))
        assertTrue(GlobalVodSearch.alreadyLocal(targets[0], film, local))
        assertTrue(GlobalVodSearch.alreadyLocal(targets[0], legacy, local))
        assertFalse(GlobalVodSearch.alreadyLocal(targets[1], entry(VodCatalogKind.SERIES, "series:43"), local))
        assertFalse(GlobalVodSearch.alreadyLocal(targets[2], film, local))
        assertFalse(GlobalVodSearch.alreadyLocal(targets[0], film, listOf(local[0].let {
            GlobalVodLocalHit(2, it.kind, it.localId, it.title, it.portalId)
        })))
        val first = VodCatalogPage(listOf(film, legacy, entry(VodCatalogKind.MOVIE, "movie:44", "Unrelated")), null, null, false)
        assertEquals(listOf(film), GlobalVodSearch.visible(first, setOf(VodCatalogKind.MOVIE), "film"))
        assertTrue(GlobalVodSearch.samePage(first, VodCatalogPage(first.entries.reversed(), null, null, false)))
        assertFalse(GlobalVodSearch.samePage(first, VodCatalogPage(listOf(film), null, null, false)))
    }

    @Test fun independentlySelectedLibrariesNeverChangeLiveSource() {
        val sources = listOf(stalker, portal)
        assertEquals(2L, LibrarySources.select(sources, false, 2L, 1L)?.id)
        assertEquals(1L, LibrarySources.select(sources, true, 1L, 1L)?.id)
        assertEquals(1L, LibrarySources.live(sources, 2L)?.id)
        assertNull(LibrarySources.live(listOf(portal), 2L))
    }
    @Test fun disabledDeletedOrWrongContentSourcesFallBack() {
        val sources = listOf(stalker, portal.copy(loadSeries = false))
        assertEquals(1L, LibrarySources.select(sources, true, 2L, 1L)?.id)
        assertEquals(1L, LibrarySources.select(listOf(stalker, portal.copy(enabled = false)), false, 2L, 1L)?.id)
        assertEquals(1L, LibrarySources.select(listOf(stalker), false, 2L, 1L)?.id)
    }
}
