package app.tiviate.data.catalog

import androidx.paging.PagingSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RemoteVodPagingSourceTest {
    private val owner = Any()
    private fun cursor(index: Int) = VodCatalogCursor(owner, "route-$index", "cat", "Films")
    private fun movie(id: Int) = VodCatalogEntry.Title("Film $id", VodCatalogKind.MOVIE,
        "id-$id", emptySet(), "Films", null, null, emptyMap(), "locator", owner)
    private fun series(id: Int) = VodCatalogEntry.Title("Show $id", VodCatalogKind.SERIES,
        "series-$id", emptySet(), "Films", null, null, emptyMap(), "locator", owner)

    private class Fake(private val response: (VodCatalogCursor) -> VodCatalogPage) : VodCatalogSource {
        val calls = mutableListOf<String>()
        override suspend fun root(): VodCatalogPage = error("No root traversal")
        override suspend fun search(query: String): VodCatalogPage = error("Unexpected search")
        override suspend fun page(cursor: VodCatalogCursor): VodCatalogPage {
            calls += cursor.route
            return response(cursor)
        }
    }

    private suspend fun RemoteVodPagingSource.fetch(index: Int): PagingSource.LoadResult<Int, RemoteVodRowItem> =
        load(PagingSource.LoadParams.Refresh(index, 50, false))

    @Test fun appendsAndCanReloadEvictedPageWithSameKeys() = runBlocking {
        val fake = Fake { c ->
            val i = c.route.substringAfterLast('-').toInt()
            VodCatalogPage(listOf(movie(i * 2), movie(i * 2 + 1)), 6,
                if (i < 2) cursor(i + 1) else null, i == 2)
        }
        val pager = RemoteVodPagingSource(fake, cursor(0), null, VodCatalogKind.MOVIE, emptySet())
        val first = pager.fetch(0) as PagingSource.LoadResult.Page
        assertEquals(1, first.nextKey)
        assertNull(first.prevKey)
        val second = pager.fetch(1) as PagingSource.LoadResult.Page
        assertEquals(0, second.prevKey)
        assertEquals(2, second.nextKey)
        val third = pager.fetch(2) as PagingSource.LoadResult.Page
        assertNull(third.nextKey)
        val again = pager.fetch(0) as PagingSource.LoadResult.Page
        assertEquals(first.data.map { it.key }, again.data.map { it.key })
        assertEquals(listOf("route-0", "route-1", "route-2", "route-0"), fake.calls)
    }

    @Test fun appendFailureIsRetryableAndDoesNotAdvanceCursor() = runBlocking {
        var fail = true
        val fake = Fake { c ->
            if (c.route == "route-0") VodCatalogPage(listOf(movie(1)), 2, cursor(1), false)
            else if (fail) throw IllegalStateException("Network unavailable")
            else VodCatalogPage(listOf(movie(2)), 2, null, true)
        }
        val pager = RemoteVodPagingSource(fake, cursor(0), null, VodCatalogKind.MOVIE, emptySet())
        val first = pager.fetch(0) as PagingSource.LoadResult.Page
        assertTrue(pager.fetch(1) is PagingSource.LoadResult.Error)
        fail = false
        val next = pager.fetch(1) as PagingSource.LoadResult.Page
        assertEquals("Film 2", next.data.single().entry?.title)
        assertEquals("Film 1", first.data.single().entry?.title)
    }

    @Test fun wrongKindStopsAutomaticTraversalButKeepsContinuation() = runBlocking {
        val fake = Fake { VodCatalogPage(listOf(series(1)), 9_000, cursor(1), false) }
        val pager = RemoteVodPagingSource(fake, cursor(0), null, VodCatalogKind.MOVIE, emptySet())
        val result = pager.fetch(0) as PagingSource.LoadResult.Page
        assertNull(result.nextKey)
        assertEquals("route-1", result.data.single().resume?.route)
        assertEquals(1, fake.calls.size)
    }

    @Test fun detectsRepeatedRowsAndBoundsCursorHistory() = runBlocking {
        val repeated = Fake { c -> VodCatalogPage(listOf(movie(1)), 99,
            cursor(c.route.substringAfterLast('-').toInt() + 1), false) }
        val pager = RemoteVodPagingSource(repeated, cursor(0), null, VodCatalogKind.MOVIE, emptySet())
        assertTrue(pager.fetch(0) is PagingSource.LoadResult.Page)
        assertTrue(pager.fetch(1) is PagingSource.LoadResult.Error)
        val distinct = Fake { c ->
            val i = c.route.substringAfterLast('-').toInt()
            VodCatalogPage(listOf(movie(i)), 99, cursor(i + 1), false)
        }
        val limited = RemoteVodPagingSource(distinct, cursor(0), null, VodCatalogKind.MOVIE,
            emptySet(), maxCursors = 2)
        assertTrue(limited.fetch(0) is PagingSource.LoadResult.Page)
        val end = limited.fetch(1) as PagingSource.LoadResult.Page
        assertNull(end.nextKey)
        assertEquals("route-2", end.data.last().resume?.route)
    }

    @Test fun sharedLibraryFeedLoadsOnlyRequestedRouteAndKeepsTitleProvenance() = runBlocking {
        class Session : RemoteVodSession {
            val owner = Any()
            var requests = 0
            val entry = VodCatalogEntry.Title("Same title", VodCatalogKind.MOVIE, "same-id",
                emptySet(), "Films", null, null, emptyMap(), "locator", owner)
            val initial = VodCatalogCursor(owner, "page-1", "films", "Films")
            override suspend fun root(): VodCatalogPage = error("No root traversal")
            override suspend fun search(query: String): VodCatalogPage = error("No search")
            override suspend fun page(cursor: VodCatalogCursor): VodCatalogPage {
                assertSame(owner, cursor.owner)
                requests++
                return VodCatalogPage(listOf(entry), 1, null, true)
            }
            override suspend fun clearCache() {}
            override suspend fun select(entry: VodCatalogEntry.Title, persist: Boolean): RemoteVodSelection =
                error("Browsing must not materialize")
        }
        val first = Session()
        val second = Session()
        val feed = LibraryFeed(listOf(LibraryFeedRoute(first, first.initial),
            LibraryFeedRoute(second, second.initial)))
        assertEquals(0, first.requests + second.requests)
        val paging = RemoteVodPagingSource(feed, requireNotNull(feed.start()), null,
            VodCatalogKind.MOVIE, emptySet())
        val page1 = paging.fetch(0) as PagingSource.LoadResult.Page
        assertEquals(1, first.requests)
        assertEquals(0, second.requests)
        assertSame(first, feed.sessionFor(page1.data.first().entry as VodCatalogEntry.Title))
        assertEquals(1, page1.nextKey)
        val page2 = paging.fetch(1) as PagingSource.LoadResult.Page
        assertEquals(1, second.requests)
        assertSame(second, feed.sessionFor(page2.data.first().entry as VodCatalogEntry.Title))
        assertNull(page2.nextKey)
        assertEquals(0, page2.prevKey)
    }

    @Test fun vportalGroupsAreSeparatedWithoutHidingMixedOrUnknownCategories() {
        fun sample(name: String, movies: Int, series: Int, folders: Int = 0, total: Long? = 100L) =
            VodCategoryCount("key", name, total, movies, series, folders)
        val movie = VodCatalogKind.MOVIE
        val series = VodCatalogKind.SERIES
        assertTrue(VPortalCategoryKind.includes("Фильмы", sample("Фильмы", 10, 0), movie))
        assertFalse(VPortalCategoryKind.includes("Фильмы", sample("Фильмы", 10, 0), series))
        assertFalse(VPortalCategoryKind.includes("Сериалы", sample("Сериалы", 0, 10), movie))
        assertTrue(VPortalCategoryKind.includes("Сериалы", sample("Сериалы", 0, 10), series))
        assertFalse(VPortalCategoryKind.includes("Collection", sample("Collection", 0, 10), movie))
        assertTrue(VPortalCategoryKind.includes("Collection", sample("Collection", 0, 1), movie))
        for (kind in listOf(movie, series)) {
            assertTrue(VPortalCategoryKind.includes("Mixed", sample("Mixed", 6, 4), kind))
            assertTrue(VPortalCategoryKind.includes("Series", sample("Series", 6, 4), kind))
            assertTrue(VPortalCategoryKind.includes("Folders", sample("Folders", 0, 10, 1), kind))
            assertTrue(VPortalCategoryKind.includes("Unknown", null, kind))
            assertTrue(VPortalCategoryKind.includes("Movies", sample("Movies", 0, 10), kind))
        }
        assertFalse(VPortalCategoryKind.includes("All series", null, movie))
        assertFalse(VPortalCategoryKind.includes("Tiny", sample("Tiny", 1, 0, total = 1L), series))
    }

    @Test fun mixedPageShowsOnlyTheSelectedMediaKind() = runBlocking {
        val fake = Fake { VodCatalogPage(listOf(movie(1), series(2), movie(3)), 3, null, true) }
        val films = RemoteVodPagingSource(fake, cursor(0), null, VodCatalogKind.MOVIE, emptySet())
        val shows = RemoteVodPagingSource(fake, cursor(0), null, VodCatalogKind.SERIES, emptySet())
        assertEquals(listOf("Film 1", "Film 3"), (films.fetch(0) as PagingSource.LoadResult.Page).data.map { it.entry?.title })
        assertEquals(listOf("Show 2"), (shows.fetch(0) as PagingSource.LoadResult.Page).data.map { it.entry?.title })
        assertEquals(2, fake.calls.size)
    }

    @Test fun animatedCategoriesAreSeparatedEvenWithOldOneEntrySummary() {
        val movie = VodCatalogKind.MOVIE
        val series = VodCatalogKind.SERIES
        val cartoons = VodCategoryCount("movies", "Мультфильмы", 300L, 1, 0, 0)
        val cartoonSeries = VodCategoryCount("series", "мультсериалы", 500L, 0, 1, 0)
        assertTrue(VPortalCategoryKind.includes("Мультфильмы", cartoons, movie))
        assertFalse(VPortalCategoryKind.includes("Мультфильмы", cartoons, series))
        assertTrue(VPortalCategoryKind.includes("мультсериалы", cartoonSeries, series))
        assertFalse(VPortalCategoryKind.includes("мультсериалы", cartoonSeries, movie))
        assertFalse(VPortalCategoryKind.includes("мультсериалы", null, movie))
        assertFalse(VPortalCategoryKind.includes("мультфильмы", null, series))
    }

    @Test fun wrongKindContinuationDoesNotCreateHomeRowInEitherTab() = runBlocking {
        val onlyShows = Fake { VodCatalogPage(listOf(series(1)), 117, cursor(1), false) }
        val onlyFilms = Fake { VodCatalogPage(listOf(movie(1)), 13196, cursor(1), false) }
        val films = RemoteVodPagingSource(onlyShows, cursor(0), null, VodCatalogKind.MOVIE, emptySet())
        val shows = RemoteVodPagingSource(onlyFilms, cursor(0), null, VodCatalogKind.SERIES, emptySet())
        for (page in listOf(films.fetch(0), shows.fetch(0))) {
            val rows = (page as PagingSource.LoadResult.Page).data
            assertNotNull(rows.single().resume)
            assertFalse(hasVisibleCatalogueContent(rows))
        }
        // The same pagination marker remains available in the full grid.
        assertFalse(hasVisibleCatalogueContent(listOf(RemoteVodRowItem("incomplete", incomplete = true))))
        val mixed = listOf(RemoteVodRowItem("movie", movie(2)), RemoteVodRowItem("resume", resume = cursor(1)))
        assertTrue(hasVisibleCatalogueContent(mixed))
        assertEquals(1, onlyShows.calls.size)
        assertEquals(1, onlyFilms.calls.size)
    }

    @Test fun oversizedPageIsNotSilentlyTruncated() = runBlocking {
        val fake = Fake { VodCatalogPage((1..4).map(::movie), 4, null, true) }
        val pager = RemoteVodPagingSource(fake, cursor(0), null, VodCatalogKind.MOVIE,
            emptySet(), maxPageEntries = 3)
        assertTrue(pager.fetch(0) is PagingSource.LoadResult.Error)
    }
}
