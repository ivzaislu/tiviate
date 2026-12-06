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

    @Test fun sameLibrarySectionDoesNotAddHistory() {
        val nav = Navigator(Screen.SeriesLibrary)
        nav.openLibrary(true)
        assertEquals(Screen.SeriesLibrary, nav.current)
        assertFalse(nav.canGoBack)
    }
}
