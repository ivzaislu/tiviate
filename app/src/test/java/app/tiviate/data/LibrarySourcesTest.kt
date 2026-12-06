package app.tiviate.data

import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import org.junit.Assert.*
import org.junit.Test

class LibrarySourcesTest {
    private val stalker = PlaylistEntity(id = 1L, name = "Stalker", type = PlaylistType.STALKER, url = "https://example.test/")
    private val portal = PlaylistEntity(id = 2L, name = "VPortal", type = PlaylistType.VPORTAL, url = "https://example.test/", loadLive = false)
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
