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
    private val syncer = LibrarySyncer(h.db, h.http, clock = { h.now }, stalker = portal)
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
}
