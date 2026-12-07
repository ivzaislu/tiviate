package app.tiviate.ui

import org.junit.Assert.*
import org.junit.Test

class NavigatorTest {
    @Test fun switchesLibrarySectionWithoutGrowingBackStack() {
        val nav = Navigator(Screen.Guide)
        nav.openLibrary(false)
        assertEquals(Screen.Library, nav.current)
        nav.openLibrary(true)
        assertEquals(Screen.SeriesLibrary, nav.current)
        nav.openLibrary(false)
        assertEquals(Screen.Library, nav.current)
        assertTrue(nav.back())
        assertEquals(Screen.Guide, nav.current)
        assertFalse(nav.canGoBack)
    }

    @Test fun backRestoresSameEntryAndNewVisitGetsDifferentId() {
        val nav = Navigator(Screen.Guide)
        nav.openLibrary(false)
        val entry = nav.currentEntry
        nav.push(Screen.MovieDetails(1, 2))
        assertNotEquals(entry.id, nav.currentEntry.id)
        assertTrue(nav.back())
        assertSame(entry, nav.currentEntry)
        assertTrue(nav.back())
        nav.openLibrary(false)
        assertNotEquals(entry.id, nav.currentEntry.id)
        nav.close()
    }

    @Test fun sameLibrarySectionDoesNotAddHistory() {
        val nav = Navigator(Screen.SeriesLibrary)
        nav.openLibrary(true)
        assertEquals(Screen.SeriesLibrary, nav.current)
        assertFalse(nav.canGoBack)
    }
}
