package app.tiviate.data.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tiviate.data.LibraryRepository
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.stalker.StalkerLibrary
import app.tiviate.data.stalker.StalkerLinks
import app.tiviate.data.stalker.StalkerPortal
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StalkerLibrarySyncTest {
    private val h = SyncHarness()
    private val portal = StalkerPortal(h.http)
    private val syncer = LibrarySyncer(h.db, h.http, clock = { h.now }, stalker = portal, catalogueWait = { })
    private val library = LibraryRepository(h.db, h.http, portal)
    private val api = "/portal.php?type="
    private val mac = "00:1A:79:00:00:01"

    @After fun close() = h.close()

    private fun answer(js: String) = text("""{"js":$js}""")
    private fun route(query: String, js: String) { h.routes[api + query] = { answer(js) } }

    private suspend fun playlist(): PlaylistEntity {
        val id = h.db.playlists().insert(PlaylistEntity(name = "P", type = PlaylistType.STALKER, url = h.url("/c/"), xtreamUser = mac))
        return requireNotNull(h.db.playlists().get(id))
    }

    private fun serve() {
        route("stb&action=handshake", """{"token":"test-token"}""")
        route("stb&action=get_profile", """{"id":"1"}""")
        route("vod&action=get_categories", """[{"id":"1","title":"Films"}]""")
        route("series&action=get_categories", """[{"id":"2","title":"Series"}]""")
        route("vod&action=get_ordered_list&p=1&category=", """{"total_items":2,"max_page_items":1,"data":[{"id":"film-a","name":"Film","category_id":"1","cmd":"ffmpeg /media/film.mp4","description":"Plot","screenshot_uri":"/film.jpg"}]}""")
        route("vod&action=get_ordered_list&p=2&category=", """{"total_items":2,"max_page_items":1,"data":[{"id":"old-s","name":"Old show","category_id":"1","is_series":1,"series":[1,2],"cmd":"ffmpeg /media/old.mpg"}]}""")
        route("series&action=get_ordered_list&p=1&category=", """{"total_items":1,"max_page_items":1,"data":[{"id":"show-b","name":"New show","category_id":"2"}]}""")
        route("series&action=get_ordered_list&p=1&movie_id=show-b&season_id=0", """{"data":[{"id":"season-b","name":"Season 2","season_number":2}]}""")
        route("series&action=get_ordered_list&p=1&movie_id=show-b&season_id=season-b", """{"data":[{"id":"e-b","name":"Episode 3","series_number":3,"cmd":"ffmpeg /media/e.mp4"}]}""")
        route("vod&action=create_link", """{"cmd":"ffmpeg https://edge.example/film.mp4?token=short"}""")
    }

    @Test fun optedInStalkerReadsCategoriesAndEndpointCountsWithoutImporting() = runBlocking {
        serve()
        val p = playlist()
        h.db.playlists().update(p.copy(loadLive = false))
        val schedule = PortalRefreshSchedule()
        val repo = app.tiviate.data.PlaylistRepository(h.db, h.http, h.playlistSyncer(), h.epgSyncer(),
            clock = { h.now }, librarySyncer = syncer, settingsStore = h.settings, portalSchedule = schedule, summaryStalker = portal)
        assertTrue(repo.setPortalOnDemand(true))
        val mode = app.tiviate.data.PlaylistUpdate.DAILY
        repo.scheduledUpdate(mode, atStart = true, guideOnStart = false)
        // Cold MAG login + two category lists and two first-page requests.
        assertEquals(6, h.server.requestCount)
        val snapshot = requireNotNull(repo.portalCategorySummary(p.id).first())
        assertEquals(2L, snapshot.vodEndpointCount)
        assertEquals(1L, snapshot.seriesEndpointCount)
        assertEquals(listOf("Films", "Series"), snapshot.categories.map { it.name })
        assertNull(snapshot.membershipSum)
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        assertEquals(0L, schedule.state(p.id).full)
        h.now += PortalRefreshSchedule.FULL_INTERVAL
        val before = h.server.requestCount
        repo.scheduledUpdate(mode, atStart = false, guideOnStart = false)
        assertEquals(before + 4, h.server.requestCount)
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        assertEquals(0L, schedule.state(p.id).full)
        // Wildcard count may be unavailable, but the client must not crawl all pages.
        h.routes[api + "vod&action=get_ordered_list&p=1&category="] = { text("unavailable", 503) }
        val after = h.server.requestCount
        assertTrue(repo.refreshVPortalCategorySnapshot(p.id))
        assertEquals(after + 4, h.server.requestCount)
        assertNull(repo.portalCategorySummary(p.id).first()?.vodEndpointCount)
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
    }

    @Test fun authoritativePortalPruningPreservesTitlesReferencedByUserState() = runBlocking {
        serve()
        val p = playlist()
        assertEquals(3, syncer.sync(p.id))
        val film = StalkerLibrary.stableId("movie", "film-a")
        val legacy = StalkerLibrary.stableId("legacy", "old-s")
        val native = StalkerLibrary.stableId("series", "show-b")
        h.db.vod().savePref(app.tiviate.data.db.TitlePrefEntity(p.id, "movie:$film", audioLang = "de"))
        h.db.vod().saveProgress(app.tiviate.data.db.WatchProgressEntity(p.id, "episode:9", "Old show", null, 100, 500, h.now, seriesId = legacy))
        // Complete scans now omit the old film and legacy series; native series is unreferenced.
        route("vod&action=get_ordered_list&p=1&category=", """{"total_items":0,"max_page_items":1,"data":[]}""")
        route("series&action=get_ordered_list&p=1&category=", """{"total_items":0,"max_page_items":1,"data":[]}""")
        syncer.sync(p.id)
        assertNotNull(h.db.vod().movie(p.id, film))
        assertNotNull(h.db.vod().seriesItem(p.id, legacy))
        assertNull(h.db.vod().seriesItem(p.id, native))
        assertEquals("de", h.db.vod().pref(p.id, "movie:$film")?.audioLang)
        assertEquals(100L, h.db.vod().progress(p.id, "episode:9")?.positionMs)
    }

    @Test fun remoteStalkerAllAndSortUseServerRequestsAndKeepOrderAcrossPages() = runBlocking {
        serve()
        val p = playlist()
        val remote = requireNotNull(library.openStalkerCatalogue(p, nativeSeries = false))
        val root = remote.root()
        val category = root.entries.filterIsInstance<app.tiviate.data.catalog.VodCatalogEntry.Category>().single()
        val before = h.server.requestCount
        val recent = requireNotNull(remote.allCursor("added"))
        val first = remote.page(recent)
        assertEquals(before + 1, h.server.requestCount)
        assertEquals("added", org.json.JSONObject(requireNotNull(first.next).route).optString("sort", "added"))
        val byName = requireNotNull(remote.sortedCursor(category.cursor, "name"))
        val namePage = remote.page(byName)
        assertEquals("name", org.json.JSONObject(requireNotNull(namePage.next).route).getString("sort"))
        remote.page(requireNotNull(namePage.next))
        assertEquals(before + 3, h.server.requestCount)
        val requests = (0 until h.server.requestCount).map { h.server.takeRequest().requestUrl!! }
        val ordered = requests.filter { it.queryParameter("action") == "get_ordered_list" }
        assertEquals(listOf("*", "1", "1"), ordered.map { it.queryParameter("category") })
        assertEquals(listOf("added", "name", "name"), ordered.map { it.queryParameter("sortby") })
        assertEquals(listOf("1", "1", "2"), ordered.map { it.queryParameter("p") })
        assertNull(remote.allCursor("rating"))
        assertNull(remote.sortedCursor(category.cursor, "rating"))
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
    }

    @Test fun remoteStalkerUsesIndividualPagesAndExistingKeysForBothSeriesTypes() = runBlocking {
        serve()
        val p = playlist()
        val vod = requireNotNull(library.openStalkerCatalogue(p, nativeSeries = false))
        val root = vod.root()
        val category = root.entries.filterIsInstance<app.tiviate.data.catalog.VodCatalogEntry.Category>().single()
        assertEquals("Films", category.title)
        val before = h.server.requestCount
        val first = vod.page(category.cursor)
        assertEquals(before + 1, h.server.requestCount)
        assertEquals(2L, first.reportedCount)
        val movie = first.entries.filterIsInstance<app.tiviate.data.catalog.VodCatalogEntry.Title>().single()
        assertSame(first, vod.page(category.cursor))
        assertEquals(before + 1, h.server.requestCount)
        val second = vod.page(requireNotNull(first.next))
        assertEquals(before + 2, h.server.requestCount)
        assertNull(second.next)
        assertTrue(second.endKnown)
        val legacy = second.entries.filterIsInstance<app.tiviate.data.catalog.VodCatalogEntry.Title>().single()
        assertEquals(app.tiviate.data.catalog.VodCatalogKind.SERIES, legacy.kind)
        val native = requireNotNull(library.openStalkerCatalogue(p, nativeSeries = true))
        val seriesCategory = native.root().entries.filterIsInstance<app.tiviate.data.catalog.VodCatalogEntry.Category>().single()
        val show = native.page(seriesCategory.cursor).entries.filterIsInstance<app.tiviate.data.catalog.VodCatalogEntry.Title>().single()
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        val preview = vod.select(movie, persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Movie
        val previewLegacy = (vod.select(legacy, persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Series).row
        val previewNative = (native.select(show, persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Series).row
        assertEquals(listOf(1, 2), library.seriesInfo(p, previewLegacy.seriesId, transient = previewLegacy).episodes.map { it.episode })
        assertEquals(3, library.seriesInfo(p, previewNative.seriesId, transient = previewNative).episodes.single().episode)
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        assertNull(h.db.vod().pref(p.id, "series:${previewLegacy.seriesId}"))
        val handle = app.tiviate.data.catalog.RemoteTitleHandle(vod, movie, preview)
        h.db.vod().addMark(app.tiviate.data.db.VodMarkEntity(p.id, "mcat:Films", app.tiviate.data.LibraryRepository.HIDDEN_GROUP, 1))
        assertNull(h.repo().persistRemoteVod(handle))
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        h.db.vod().removeMark(p.id, "mcat:Films", app.tiviate.data.LibraryRepository.HIDDEN_GROUP)
        val movieRow = (h.repo().persistRemoteVod(handle) as app.tiviate.data.catalog.RemoteVodSelection.Movie).row
        assertEquals(preview.row.streamId, movieRow.streamId)
        val legacyRow = (vod.select(legacy) as app.tiviate.data.catalog.RemoteVodSelection.Series).row
        val seriesRow = (native.select(show) as app.tiviate.data.catalog.RemoteVodSelection.Series).row
        assertEquals(StalkerLibrary.stableId("movie", "film-a"), movieRow.streamId)
        assertEquals(StalkerLibrary.stableId("legacy", "old-s"), legacyRow.seriesId)
        assertEquals(StalkerLibrary.stableId("series", "show-b"), seriesRow.seriesId)
        assertEquals(true, legacyRow.portalLegacy)
        assertEquals("1,2", legacyRow.portalEpisodes)
        assertEquals(false, seriesRow.portalLegacy)
        assertEquals(3, h.db.vod().libraryCount(p.id).first())
        val key = "movie:${movieRow.streamId}"
        h.db.vod().addMark(app.tiviate.data.db.VodMarkEntity(p.id, key, 1, 10))
        assertEquals(movieRow, (vod.select(movie) as app.tiviate.data.catalog.RemoteVodSelection.Movie).row)
        assertTrue(h.db.vod().isMarked(p.id, key, 1).first())
        assertEquals(listOf(1, 2), library.seriesInfo(p, legacyRow.seriesId).episodes.map { it.episode })
        assertEquals(3, library.seriesInfo(p, seriesRow.seriesId).episodes.single().episode)
        try {
            native.select(movie)
            fail("Cross-session selection must fail")
        } catch (_: IllegalArgumentException) {}
    }

    @Test fun remoteStalkerSearchDoesNotDisplayUnrelatedResultsOrScanOtherPages() = runBlocking {
        serve()
        val p = playlist()
        val vod = requireNotNull(library.openStalkerCatalogue(p, nativeSeries = false))
        vod.root()
        // The fixture ignores search, like some panels. The client must not pretend every returned row matches.
        val before = h.server.requestCount
        val results = vod.search("Missing")
        assertEquals(before + 1, h.server.requestCount)
        assertTrue(results.entries.isEmpty())
        assertNull(results.reportedCount)
        assertFalse(results.endKnown)
        assertNotNull(results.next)
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        val matching = vod.search("Film")
        assertEquals("Film", matching.entries.single().title)
    }

    @Test fun cataloguesAndBothKindsOfSeriesUseTheExistingLibrary() = runBlocking {
        serve()
        val p = playlist()
        assertEquals(3, syncer.sync(p.id))
        assertEquals(3, h.db.vod().libraryCount(p.id).first())
        val movie = requireNotNull(h.db.vod().movie(p.id, StalkerLibrary.stableId("movie", "film-a")))
        assertEquals("film-a", movie.portalId)
        assertEquals("Films", movie.category)
        assertEquals(h.url("/film.jpg"), movie.poster)
        assertEquals("Plot", library.movieDetails(p, movie.streamId).plot)
        val play = library.moviePlay(p, movie, 123L)
        val ref = requireNotNull(StalkerLinks.parseVod(play.url))
        assertEquals(123L, play.startAtMs)
        assertEquals("ffmpeg /media/film.mp4", ref.command)
        assertNull(StalkerLinks.parse(play.url))
        assertEquals("https://edge.example/film.mp4?token=short", portal.vodLink(p.url!!, mac, ref.command, null))

        val old = requireNotNull(h.db.vod().seriesItem(p.id, StalkerLibrary.stableId("legacy", "old-s")))
        val oldInfo = library.seriesInfo(p, old.seriesId)
        assertEquals(listOf(1, 2), oldInfo.episodes.map { it.episode })
        val ep = library.episodePlay(p, old.seriesId, old.name, oldInfo.episodes.last(), null, 0)
        assertEquals(2, StalkerLinks.parseVod(ep.url)?.episode)
        val show = requireNotNull(h.db.vod().seriesItem(p.id, StalkerLibrary.stableId("series", "show-b")))
        val episode = library.seriesInfo(p, show.seriesId).episodes.single()
        assertEquals(2, episode.season)
        assertEquals(3, episode.episode)
        assertEquals("ffmpeg /media/e.mp4", episode.portalCommand)
    }

    @Test fun aFailedSecondPageKeepsTheUnseenLegacySeriesAndUpdatesTheReceivedMovie() = runBlocking {
        serve()
        val p = playlist()
        syncer.sync(p.id)
        h.now += 1000
        route("vod&action=get_ordered_list&p=1&category=", """{"total_items":2,"max_page_items":1,"data":[{"id":"film-a","name":"Changed","cmd":"ffmpeg /media/new.mp4"}]}""")
        h.routes[api + "vod&action=get_ordered_list&p=2&category="] = { text("busy", code = 503) }
        assertTrue(runCatching { syncer.sync(p.id) }.isFailure)
        assertEquals("Changed", h.db.vod().movie(p.id, StalkerLibrary.stableId("movie", "film-a"))?.name)
        assertNotNull(h.db.vod().seriesItem(p.id, StalkerLibrary.stableId("legacy", "old-s")))
        assertNotNull(syncer.problems.value[p.id])
    }

    @Test fun categoryFallbackLoadsWhenTheAllRequestIsEmpty() = runBlocking {
        serve()
        val p = playlist()
        route("vod&action=get_ordered_list&p=1&category=*", """{"total_items":0,"data":[]}""")
        route("vod&action=get_ordered_list&p=1&category=1", """{"total_items":1,"data":[{"id":"f","name":"Category film","cmd":"ffmpeg /media/f.mp4"}]}""")
        assertEquals(2, syncer.sync(p.id))
        val movie = requireNotNull(h.db.vod().movie(p.id, StalkerLibrary.stableId("movie", "f")))
        assertEquals("Films", movie.category)
    }

    @Test fun pagesAreSavedAndSeriesLoadBeforeTheMovieCatalogueFinishes() = runBlocking {
        serve()
        val p = playlist()
        val release = java.util.concurrent.CountDownLatch(1)
        h.routes[api + "vod&action=get_ordered_list&p=2&category="] = {
            check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
            answer("""{"total_items":2,"max_page_items":1,"data":[{"id":"old-s","name":"Old show","is_series":1,"series":[1],"cmd":"ffmpeg /media/old.mpg"}]}""")
        }
        val loading = async(kotlinx.coroutines.Dispatchers.IO) { syncer.sync(p.id) }
        try {
            kotlinx.coroutines.withTimeout(10_000) {
                h.db.vod().libraryCount(p.id).first { it >= 2 }
            }
            assertNotNull(h.db.vod().movie(p.id, StalkerLibrary.stableId("movie", "film-a")))
            assertNotNull(h.db.vod().seriesItem(p.id, StalkerLibrary.stableId("series", "show-b")))
            assertFalse(loading.isCompleted)
        } finally { release.countDown() }
        assertEquals(3, loading.await())
    }

    @Test fun manyCategoriesStartWithIndividualCategoryPages() = runBlocking {
        serve()
        val p = playlist()
        route("vod&action=get_categories", """[{"id":"1","title":"Films"},{"id":"3","title":"Other"}]""")
        h.routes[api + "vod&action=get_ordered_list&p=1&category=*"] = { text("unexpected wildcard", 503) }
        route("vod&action=get_ordered_list&p=1&category=1", """{"total_items":1,"data":[{"id":"f1","name":"First","cmd":"ffmpeg /media/1.mp4"}]}""")
        route("vod&action=get_ordered_list&p=1&category=3", """{"total_items":1,"data":[{"id":"f3","name":"Third","cmd":"ffmpeg /media/3.mp4"}]}""")
        assertEquals(3, syncer.sync(p.id))
        assertEquals("Other", h.db.vod().movie(p.id, StalkerLibrary.stableId("movie", "f3"))?.category)
    }

    @Test fun liveAndVodReferencesStaySeparateAndCommandsRoundTrip() {
        val cmd = "ffmpeg http://example.invalid/a.m3u8?x=one&y=two"
        val vod = StalkerLinks.vodOf(7, cmd, 3)
        assertEquals(StalkerLinks.VodRef(7, cmd, 3), StalkerLinks.parseVod(vod))
        assertNull(StalkerLinks.parse(vod))
        val live = StalkerLinks.of(7, cmd)
        assertNull(StalkerLinks.parseVod(live))
        assertEquals(7L to cmd, StalkerLinks.parse(live))
    }

    @Test fun threeDeferredCategoriesDoNotPreventLaterCategoriesAndResumeFromFailedPage() = runBlocking {
        serve()
        val p = playlist()
        route("vod&action=get_categories", """[{"id":"1","title":"A"},{"id":"2","title":"B"},{"id":"3","title":"C"},{"id":"4","title":"D"}]""")
        val attempts = (1..3).associateWith { java.util.concurrent.atomic.AtomicInteger() }
        val firstPages = (1..3).associateWith { java.util.concurrent.atomic.AtomicInteger() }
        val fourth = java.util.concurrent.atomic.AtomicBoolean(false)
        for (i in 1..3) {
            h.routes[api + "vod&action=get_ordered_list&p=1&category=$i"] = {
                firstPages.getValue(i).incrementAndGet()
                answer("""{"total_items":2,"max_page_items":1,"data":[{"id":"a$i","cmd":"ffmpeg /media/a$i.mp4"}]}""")
            }
            h.routes[api + "vod&action=get_ordered_list&p=2&category=$i"] = {
                if (attempts.getValue(i).incrementAndGet() <= 3) text("busy", 503)
                else {
                    check(fourth.get())
                    answer("""{"total_items":2,"max_page_items":1,"data":[{"id":"b$i","cmd":"ffmpeg /media/b$i.mp4"}]}""")
                }
            }
        }
        h.routes[api + "vod&action=get_ordered_list&p=1&category=4"] = {
            fourth.set(true)
            answer("""{"total_items":1,"data":[{"id":"d","cmd":"ffmpeg /media/d.mp4"}]}""")
        }
        assertEquals(8, syncer.sync(p.id))
        assertEquals(8, h.db.vod().libraryCount(p.id).first())
        assertTrue(firstPages.values.all { it.get() == 1 })
        assertTrue(attempts.values.all { it.get() == 4 })
        assertNull(syncer.problems.value[p.id])
    }

    @Test fun unknownTotalReadsEveryPageUntilEmpty() = runBlocking {
        serve()
        val p = playlist()
        route("vod&action=get_ordered_list&p=1&category=", """{"data":[{"id":"f1","cmd":"ffmpeg /media/1.mp4"}]}""")
        route("vod&action=get_ordered_list&p=2&category=", """{"data":[{"id":"f2","cmd":"ffmpeg /media/2.mp4"}]}""")
        route("vod&action=get_ordered_list&p=3&category=", """{"data":[]}""")
        assertEquals(3, syncer.sync(p.id))
        assertNotNull(h.db.vod().movie(p.id, StalkerLibrary.stableId("movie", "f2")))
    }

    @Test fun permanentMiddlePageDoesNotDiscardLaterPagesOrOldTitles() = runBlocking {
        serve()
        val p = playlist()
        syncer.sync(p.id)
        h.now += 1000
        route("vod&action=get_categories", """[{"id":"1","title":"A"},{"id":"2","title":"B"}]""")
        route("vod&action=get_ordered_list&p=1&category=1", """{"total_items":3,"max_page_items":1,"data":[{"id":"f1","cmd":"ffmpeg /media/1.mp4"}]}""")
        h.routes[api + "vod&action=get_ordered_list&p=2&category=1"] = { text("busy", 503) }
        route("vod&action=get_ordered_list&p=3&category=1", """{"total_items":3,"max_page_items":1,"data":[{"id":"f3","cmd":"ffmpeg /media/3.mp4"}]}""")
        route("vod&action=get_ordered_list&p=1&category=2", """{"total_items":1,"data":[{"id":"f4","cmd":"ffmpeg /media/4.mp4"}]}""")
        assertTrue(runCatching { syncer.sync(p.id) }.isFailure)
        for (id in listOf("film-a", "f1", "f3", "f4")) {
            assertNotNull(h.db.vod().movie(p.id, StalkerLibrary.stableId("movie", id)))
        }
        assertNotNull(h.db.vod().seriesItem(p.id, StalkerLibrary.stableId("legacy", "old-s")))
        assertNotNull(syncer.problems.value[p.id])
    }

    @Test fun unchangedFullRefreshKeepsStoredRowsAndQuickCheckDoesNotPruneLaterPages() = runBlocking {
        serve()
        val p = playlist()
        assertEquals(3, syncer.sync(p.id))
        val movieId = StalkerLibrary.stableId("movie", "film-a")
        val seriesId = StalkerLibrary.stableId("legacy", "old-s")
        val movie = requireNotNull(h.db.vod().movie(p.id, movieId))
        val old = requireNotNull(h.db.vod().seriesItem(p.id, seriesId))
        h.now += 60_000L
        assertEquals(3, syncer.sync(p.id))
        assertEquals(movie, h.db.vod().movie(p.id, movieId))
        assertEquals(old, h.db.vod().seriesItem(p.id, seriesId))
        val before = h.server.requestCount
        assertEquals(2, syncer.sync(p.id, full = false))
        val quickRequests = h.server.requestCount - before
        assertEquals(3, h.db.vod().libraryCount(p.id).first())
        assertEquals(old, h.db.vod().seriesItem(p.id, seriesId))
        val next = h.server.requestCount
        assertEquals(3, syncer.sync(p.id))
        assertTrue(h.server.requestCount - next > quickRequests)
        // A complete, successful scan may remove entries that no longer exist.
        route("vod&action=get_ordered_list&p=1&category=", """{"total_items":1,"data":[{"id":"film-a","name":"Film","category_id":"1","cmd":"ffmpeg /media/film.mp4","description":"Plot","screenshot_uri":"/film.jpg"}]}""")
        assertEquals(2, syncer.sync(p.id))
        assertNull(h.db.vod().seriesItem(p.id, seriesId))
    }
}
