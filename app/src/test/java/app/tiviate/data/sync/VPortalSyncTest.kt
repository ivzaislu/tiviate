package app.tiviate.data.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tiviate.data.LibraryRepository
import app.tiviate.data.catalog.VodCatalogEntry
import app.tiviate.data.catalog.VodCatalogKind
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.vportal.VPortalClient
import app.tiviate.data.vportal.VPortalLibrary
import app.tiviate.data.vportal.VPortalLink
import app.tiviate.data.vportal.VPortalLinks
import app.tiviate.data.Logs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VPortalSyncTest {
    private val h = SyncHarness()
    private val key = "test-cabinet-key"
    private val connection get() = requireNotNull(VPortalLink.of(h.url("/portal/"), key))
    private val syncer = LibrarySyncer(h.db, h.http, clock = { h.now })
    private val library = LibraryRepository(h.db, h.http)
    @Volatile private var incomplete = false
    @Volatile private var newTitle = false
    private var links = 0

    @After fun close() = h.close()

    private fun serve() {
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                assertEquals("POST", request.method)
                val body = JSONObject(request.body.readUtf8())
                assertEquals(key, body.getString("key"))
                assertEquals("LunaTV", body.getString("app"))
                assertFalse(request.path.orEmpty().contains(key))
                return when (body.optString("cmd")) {
                    "" -> text("""{"type":"videoportal","items":[
                        {"type":"category","title":"Films","request":{"cmd":"films","limit":1000}},
                        {"type":"category","title":"Shows","request":{"cmd":"shows"}},
                        {"type":"stream","fid":"root","title":"Root film","request":{"cmd":"play","fid":"root"}}${if (newTitle) """,{"type":"stream","fid":"new","title":"New film","request":{"cmd":"play","fid":"new"}}""" else ""}
                    ]}""")
                    "films" -> {
                        assertEquals(300, body.getInt("limit"))
                        if (body.optInt("offset") == 0) text("""{"type":"category","items":[
                            {"type":"stream","fid":"a","title":"Film A","year":2024,"genre":"Drama","description":"Plot","request":{"cmd":"play","fid":"a"}},
                            {"type":"next","request":{"offset":1}}
                        ]}""")
                        else if (incomplete) text("unavailable", 404)
                        else text("""{"type":"category","items":[
                            {"type":"stream","fid":"b","title":"Film B","url":"https://example.test/expiring.mp4"}
                        ]}""")
                    }
                    "shows" -> text("""{"type":"category","items":[{"type":"multistream","fid":"s","title":"Show","request":{"cmd":"show","fid":"s"}}]}""")
                    "show" -> text("""{"type":"multistream","items":[{"type":"category","title":"Season 2","request":{"cmd":"season","fid":"s","season":2}}]}""")
                    "season" -> text("""{"type":"category","items":[
                        {"type":"stream","fid":"e7","title":"Episode 7","request":{"cmd":"play","fid":"e7"}},
                        {"type":"stream","fid":"e8","title":"Another episode","request":{"cmd":"play","fid":"e8"}}
                    ]}""")
                    "play" -> {
                        links++
                        text("""{"type":"stream","url":"https://example.test/video.m3u8?temporary=$links"}""")
                    }
                    else -> text("not found", 404)
                }
            }
        }
    }

    private suspend fun playlist(): PlaylistEntity {
        val id = h.db.playlists().insert(PlaylistEntity(name = "VPortal", type = PlaylistType.VPORTAL,
            url = connection.endpoint, xtreamPass = key, loadLive = false))
        return requireNotNull(h.db.playlists().get(id))
    }

    @Test fun newPortalsUseGlobalOnDemandBeforeAnyNetworkOrImport() = runBlocking {
        val repo = h.repo()
        val id = repo.addVPortal("VPortal", connection)
        val stalkerId = repo.addStalker("Stalker", h.url("/c/"), "00:1A:79:00:00:01")
        assertTrue(h.repo().portalOnDemand(id).first())
        assertTrue(h.repo().portalOnDemand(stalkerId).first())
        assertEquals(0, h.server.requestCount)
        assertEquals(0, h.db.vod().libraryCount(id).first())
        repo.delete(id)
        assertFalse(repo.portalOnDemand(id).first())
        assertTrue(repo.portalOnDemand(stalkerId).first())
    }

    @Test fun globalPolicyIgnoresLegacyOptInsAndDoesNotAffectOtherSources() = runBlocking {
        val repo = h.repo()
        val v = repo.addVPortal("V", connection)
        val s = repo.addStalker("S", h.url("/c/"), "00:1A:79:00:00:01")
        val m = repo.addM3uUrl("M", "https://example.test/list", null, null)
        val x = repo.addXtream("X", app.tiviate.core.xtream.XtreamCredentials("https://example.test", "u", "p"), false)
        h.db.vod().cache(app.tiviate.data.db.MetaCacheEntity(
            app.tiviate.data.catalog.PortalOnDemandStore.KIND, v.toString(), "{}", h.now))
        assertTrue(repo.portalOnDemand(v).first())
        assertTrue(repo.portalOnDemand(s).first()) // absence of the old opt-in is no longer false
        assertFalse(repo.portalOnDemand(m).first())
        assertFalse(repo.portalOnDemand(x).first())
        assertTrue(repo.setPortalOnDemand(false))
        assertFalse(h.repo().portalOnDemand(v).first())
        assertFalse(h.repo().portalOnDemand(s).first())
        val later = repo.addVPortal("Later", connection)
        assertFalse(repo.portalOnDemand(later).first())
        assertTrue(repo.setPortalOnDemand(true))
        assertTrue(repo.portalOnDemand(later).first())
        assertEquals(0, h.server.requestCount)
    }

    @Test fun activeSummaryRejectsGlobalModeChange() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                entered.countDown()
                check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                return text("""{"type":"videoportal","items":[]}""")
            }
        }
        val p = playlist()
        val repo = app.tiviate.data.PlaylistRepository(h.db, h.http, h.playlistSyncer(), h.epgSyncer(),
            clock = { h.now }, librarySyncer = syncer, settingsStore = h.settings)
        val work = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async {
            repo.syncAll()
        }
        try {
            assertTrue(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                entered.await(10, java.util.concurrent.TimeUnit.SECONDS)
            })
            assertFalse(repo.setPortalOnDemand(false))
            assertTrue(h.settings.settings.first().portalOnDemand)
        } finally { release.countDown() }
        work.await()
        assertTrue(repo.setPortalOnDemand(false))
        assertFalse(repo.portalOnDemand(p.id).first())
    }

    @Test fun explicitFullRefreshStillImportsInGlobalOnDemandMode() = runBlocking {
        serve()
        val p = playlist()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val repo = app.tiviate.data.PlaylistRepository(h.db, h.http, h.playlistSyncer(), h.epgSyncer(),
                clock = { h.now }, librarySyncer = syncer, settingsStore = h.settings, scope = scope)
            assertTrue(repo.portalOnDemand(p.id).first())
            h.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = JSONObject(request.body.readUtf8())
                    return when (body.optString("cmd")) {
                        "" -> text("""{"type":"videoportal","items":[
                            {"type":"category","title":"Films","request":{"cmd":"films"}},
                            {"type":"category","title":"Shows","request":{"cmd":"shows"}}]}""")
                        "films" -> {
                            assertEquals(10, body.getInt("limit"))
                            text("""{"type":"category","count":3,"items":[{"type":"stream","fid":"a","title":"Film A","request":{"cmd":"play","fid":"a"}}]}""")
                        }
                        "shows" -> text("""{"type":"category","count":1,"items":[{"type":"multistream","fid":"s","title":"Show","request":{"cmd":"show","fid":"s"}}]}""")
                        else -> text("unexpected", 400)
                    }
                }
            }
            // Opening an empty library refreshes summaries; Update now does the same.
            repo.loadStalkerLibraryIfEmpty(p.id)
            kotlinx.coroutines.withTimeout(10_000) { repo.libraryLoading.first { it.isEmpty() } }
            assertNotNull(repo.portalCategorySummary(p.id).first())
            assertEquals(0, h.db.vod().libraryCount(p.id).first())
            repo.sync(p.id).collect { }
            kotlinx.coroutines.withTimeout(10_000) { repo.libraryLoading.first { it.isEmpty() } }
            assertEquals(0, h.db.vod().libraryCount(p.id).first())
            serve()
            repo.reloadLibrary(p.id)
            kotlinx.coroutines.withTimeout(10_000) { repo.libraryLoading.first { it.isEmpty() } }
            assertEquals(4, h.db.vod().libraryCount(p.id).first())
            assertTrue(repo.portalOnDemand(p.id).first())
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
    }

    @Test fun optedInVPortalUpdatesOnlySummariesAndKeepsLocalUserState() = runBlocking {
        serve()
        val p = playlist()
        assertEquals(4, syncer.sync(p.id))
        val movie = requireNotNull(h.db.vod().findMovies(p.id, "Film A").singleOrNull())
        val key = "movie:${movie.streamId}"
        h.db.vod().addMark(app.tiviate.data.db.VodMarkEntity(p.id, key, 1, h.now))
        h.db.vod().saveProgress(app.tiviate.data.db.WatchProgressEntity(p.id, key, movie.name, null, 123, 500, h.now))
        val schedule = PortalRefreshSchedule()
        val repo = app.tiviate.data.PlaylistRepository(h.db, h.http, h.playlistSyncer(), h.epgSyncer(),
            clock = { h.now }, librarySyncer = syncer, settingsStore = h.settings, portalSchedule = schedule)
        assertTrue(repo.setPortalOnDemand(true))
        assertTrue(h.repo().portalOnDemand(p.id).first())
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                return when (body.optString("cmd")) {
                    "" -> text("""{"type":"videoportal","items":[{"type":"category","title":"Films","request":{"cmd":"films"}},
                        {"type":"category","title":"Shows","request":{"cmd":"shows"}}]}""")
                    "films" -> {
                        assertEquals(10, body.getInt("limit"))
                        assertEquals(0, body.optInt("offset"))
                        text("""{"type":"category","count":13196,"items":[{"type":"stream","fid":"a","title":"Film A","request":{"cmd":"play","fid":"a"}},
                            {"type":"next","request":{"offset":1}}]}""")
                    }
                    "shows" -> {
                        assertEquals(10, body.getInt("limit"))
                        text("""{"type":"category","count":4928,"items":[{"type":"multistream","fid":"s","title":"Show","request":{"cmd":"show","fid":"s"}}]}""")
                    }
                    else -> text("unexpected", 400)
                }
            }
        }
        val mode = app.tiviate.data.PlaylistUpdate.DAILY
        val before = h.server.requestCount
        assertTrue(repo.needsStartSync(mode, guideOnStart = false))
        repo.scheduledUpdate(mode, atStart = true, guideOnStart = false)
        assertEquals(before + 3, h.server.requestCount)
        assertEquals(0L, schedule.state(p.id).full)
        assertEquals(18124L, repo.portalCategorySummary(p.id).first()?.membershipSum)
        assertEquals(4, h.db.vod().libraryCount(p.id).first())
        assertFalse(repo.needsStartSync(mode, guideOnStart = false))
        h.now += PortalRefreshSchedule.FULL_INTERVAL
        val later = h.server.requestCount
        repo.scheduledUpdate(mode, atStart = false, guideOnStart = false)
        assertEquals(later + 3, h.server.requestCount)
        assertEquals(0L, schedule.state(p.id).full)
        repo.syncAll()
        assertEquals(later + 6, h.server.requestCount)
        assertEquals(movie, h.db.vod().movie(p.id, movie.streamId))
        assertTrue(h.db.vod().isMarked(p.id, key, 1).first())
        assertEquals(123L, h.db.vod().progress(p.id, key)?.positionMs)
        assertTrue(repo.setPortalOnDemand(false))
        assertFalse(repo.portalOnDemand(p.id).first())
        serve()
        repo.scheduledUpdate(mode, atStart = false, guideOnStart = false)
        assertEquals(h.now, schedule.state(p.id).full)
    }

    @Test fun startupKeepsExistingCatalogueAndDefersMissingOrExpiredBaseline() = runBlocking {
        serve()
        val p = playlist()
        assertEquals(4, syncer.sync(p.id))
        val schedule = PortalRefreshSchedule()
        val repo = app.tiviate.data.PlaylistRepository(h.db, h.http, h.playlistSyncer(), h.epgSyncer(),
            clock = { h.now }, librarySyncer = syncer, settingsStore = h.settings, portalSchedule = schedule)
        assertTrue(repo.setPortalOnDemand(false))
        val mode = app.tiviate.data.PlaylistUpdate.DAILY
        val before = h.server.requestCount
        assertFalse(repo.needsStartSync(mode, guideOnStart = false))
        repo.scheduledUpdate(mode, atStart = true, guideOnStart = false)
        assertEquals(before, h.server.requestCount)
        assertEquals(0L, schedule.state(p.id).full)
        assertEquals(4, h.db.vod().libraryCount(p.id).first())
        repo.scheduledUpdate(mode, atStart = false, guideOnStart = false)
        assertTrue(h.server.requestCount > before)
        assertEquals(h.now, schedule.state(p.id).full)
        h.now += PortalRefreshSchedule.FULL_INTERVAL
        val after = h.server.requestCount
        assertFalse(repo.needsStartSync(mode, guideOnStart = false))
        repo.scheduledUpdate(mode, atStart = true, guideOnStart = false)
        assertEquals(after, h.server.requestCount)
        assertEquals(h.now - PortalRefreshSchedule.FULL_INTERVAL, schedule.state(p.id).full)
    }

    @Test fun localModeEmptyCatalogueStillLoadsAtStartup() = runBlocking {
        serve()
        val p = playlist()
        val schedule = PortalRefreshSchedule()
        val repo = app.tiviate.data.PlaylistRepository(h.db, h.http, h.playlistSyncer(), h.epgSyncer(),
            clock = { h.now }, librarySyncer = syncer, settingsStore = h.settings, portalSchedule = schedule)
        assertTrue(repo.setPortalOnDemand(false))
        val mode = app.tiviate.data.PlaylistUpdate.DAILY
        assertTrue(repo.needsStartSync(mode, guideOnStart = false))
        repo.scheduledUpdate(mode, atStart = true, guideOnStart = false)
        assertEquals(4, h.db.vod().libraryCount(p.id).first())
        assertEquals(h.now, schedule.state(p.id).full)
    }

    @Test fun capabilityProbeSamplesPagesAndSearchWithoutWritingOrLeaking() = runBlocking {
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                assertEquals(key, body.getString("key"))
                assertEquals(10, body.getInt("limit"))
                return when (body.optString("cmd")) {
                    "" -> text("""{"type":"videoportal","total_movies":600,"controls":{"search":true,"filters":[{"items":[{"request":{"sort":"added"}}]}]},"items":[
                        {"type":"category","title":"Private category","request":{"cmd":"films"}},
                        {"type":"category","title":"Shows","request":{"cmd":"shows"}}]}""")
                    "films" -> if (body.optInt("offset") == 0) text("""{"type":"category","total":45,"items":[
                        {"type":"stream","title":"Private film","url":"https://example.test/secret"},
                        {"type":"next","request":{"offset":1}}]}""")
                        else text("""{"type":"category","items":[{"type":"stream","title":"Other film"}]}""")
                    "shows" -> text("""{"type":"category","total":7,"items":[{"type":"multistream","title":"Private show","request":{"cmd":"show"}}]}""")
                    "search" -> if (body.optString("query") == "Private film")
                        text("""{"type":"category","total":1,"items":[{"type":"stream","title":"Private film","url":"https://example.test/secret"}]}""")
                        else text("""{"type":"category","total":0,"items":[]}""")
                    else -> text("unexpected", 400)
                }
            }
        }
        val p = playlist()
        val before = h.db.vod().libraryCount(p.id).first()
        val report = VPortalClient(connection, h.http).diagnose().joinToString("\n")
        assertEquals(6, h.server.requestCount)
        assertTrue(report.contains("total_movies=600"))
        assertTrue(report.contains("filterFields=sort"))
        assertTrue(report.contains("categoryNext type=category"))
        assertTrue(report.contains("searchPositive titleMatches=1"))
        assertTrue(report.contains("searchNegative titleMatches=0"))
        assertTrue(report.contains("attempts=6"))
        assertFalse(report.contains(key))
        assertFalse(report.contains("Private film"))
        assertFalse(report.contains("Private category"))
        assertFalse(report.contains("https://"))
        assertEquals(before, h.db.vod().libraryCount(p.id).first())
    }

    @Test fun capabilityProbeStopsOnRateLimitWithoutRetry() = runBlocking {
        h.routes["/portal/"] = { MockResponse().setResponseCode(429).setHeader("Retry-After", "1") }
        val report = VPortalClient(connection, h.http).diagnose().joinToString("\n")
        assertEquals(1, h.server.requestCount)
        assertTrue(report.contains("http=429"))
        assertTrue(report.contains("stopped=true"))
    }

    @Test fun extendedProbeChecksCategoriesAndIndependentSearchPages() = runBlocking {
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                assertEquals(key, body.getString("key"))
                val cmd = body.optString("cmd")
                val offset = body.optInt("offset")
                val query = body.optString("query")
                assertEquals(if (cmd.isEmpty()) 100 else if (query == "Private") 2 else 10, body.getInt("limit"))
                return when (cmd) {
                    "" -> text("""{"type":"videoportal","items":[
                        {"type":"category","title":"All movies","request":{"cmd":"films"}},
                        {"type":"category","title":"All series","request":{"cmd":"shows"}},
                        {"type":"category","title":"Private selection","request":{"cmd":"selection"}}]}""")
                    "films" -> if (offset == 0) text("""{"type":"category","count":45,"items":[
                        {"type":"stream","fid":"a","title":"Private film","url":"https://example.test/secret"},
                        {"type":"next","request":{"offset":1}}]}""")
                        else text("""{"type":"category","count":45,"items":[{"type":"stream","fid":"b","title":"Other film"}]}""")
                    "shows" -> if (offset == 0) text("""{"type":"category","count":7,"items":[
                        {"type":"multistream","fid":"s","title":"Private series","request":{"cmd":"show"}},
                        {"type":"next","request":{"offset":1}}]}""")
                        else text("""{"type":"category","items":[{"type":"multistream","fid":"t","title":"Other series"}]}""")
                    "selection" -> text("""{"type":"category","count":1,"items":[{"type":"stream","fid":"a","title":"Private film"}]}""")
                    "search" -> when (query) {
                        "Private film" -> text("""{"type":"category","items":[{"type":"stream","fid":"a","title":"Private film"}]}""")
                        "Private series" -> text("""{"type":"category","items":[{"type":"multistream","fid":"s","title":"Private series"}]}""")
                        "Private" -> if (offset == 0) text("""{"type":"category","items":[{"type":"stream","fid":"a","title":"Private film"},
                            {"type":"multistream","fid":"s","title":"Private series"},{"type":"next","request":{"offset":2}}]}""")
                            else text("""{"type":"category","items":[{"type":"stream","fid":"c","title":"Private third"}]}""")
                        else -> text("unexpected", 400)
                    }
                    else -> text("unexpected", 400)
                }
            }
        }
        val p = playlist()
        val before = h.db.vod().libraryCount(p.id).first()
        val report = VPortalClient(connection, h.http).diagnoseExtended().joinToString("\n")
        assertEquals(10, h.server.requestCount)
        assertTrue(report.contains("categorySamples=3 advertised=3 rootHasNext=false"))
        assertTrue(report.contains("category1 titleHint=all-movies-hint"))
        assertTrue(report.contains("category2 titleHint=all-series-hint"))
        assertTrue(report.contains("movieNext overlap firstPlayable=1 secondPlayable=1 firstIds=1 secondIds=1 sharedIds=0"))
        assertTrue(report.contains("seriesNext overlap firstPlayable=1 secondPlayable=1 firstIds=1 secondIds=1 sharedIds=0"))
        assertTrue(report.contains("category3 vs category1 firstPlayable=1 secondPlayable=1 firstIds=1 secondIds=1 sharedIds=1"))
        assertTrue(report.contains("searchSeries titleMatches=1 seriesMatches=1"))
        assertTrue(report.contains("searchBroadNext overlap"))
        assertTrue(report.contains("extended finished attempts=10 timedOut=false stopped=false"))
        assertFalse(report.contains(key))
        assertFalse(report.contains("Private"))
        assertFalse(report.contains("https://"))
        assertEquals(before, h.db.vod().libraryCount(p.id).first())
    }

    @Test fun extendedProbeStopsOnRateLimitWithoutRetry() = runBlocking {
        h.routes["/portal/"] = { MockResponse().setResponseCode(429).setHeader("Retry-After", "1") }
        val report = VPortalClient(connection, h.http).diagnoseExtended().joinToString("\n")
        assertEquals(1, h.server.requestCount)
        assertTrue(report.contains("http=429"))
        assertTrue(report.contains("stopped=true"))
    }

    @Test fun remoteCatalogueReadsOnlyRequestedPagesAndKeepsMembershipIdentity() = runBlocking {
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                assertEquals(key, body.getString("key"))
                return when (body.optString("cmd")) {
                    "" -> text("""{"type":"videoportal","items":[{"type":"category","title":"Movies","request":{"cmd":"films"}},
                        {"type":"category","title":"Series","request":{"cmd":"shows"}}]}""")
                    "films" -> if (body.optInt("offset") == 0) text("""{"type":"category","count":2,"items":[
                        {"type":"stream","fid":"a","title":"First","request":{"cmd":"play","fid":"a"}},
                        {"type":"next","request":{"offset":1}}]}""")
                        else text("""{"type":"category","count":2,"items":[{"type":"stream","fid":"b","title":"Second","url":"https://example.test/temporary.mp4"}]}""")
                    "shows" -> text("""{"type":"category","count":1,"items":[{"type":"multistream","fid":"s","title":"Show","request":{"cmd":"show","fid":"s"}}]}""")
                    "search" -> text("""{"type":"category","items":[
                        {"type":"stream","fid":"a","title":"First","request":{"cmd":"play","fid":"a"}},
                        {"type":"multistream","fid":"s","title":"Show","request":{"cmd":"show","fid":"s"}}]}""")
                    else -> text("unexpected", 400)
                }
            }
        }
        val p = playlist()
        val remote = requireNotNull(library.openRemoteCatalogue(p))
        assertEquals(0, h.server.requestCount)
        val root = remote.root()
        assertEquals(1, h.server.requestCount)
        val categories = root.entries.filterIsInstance<VodCatalogEntry.Category>()
        assertEquals(2, categories.size)
        val first = remote.page(categories[0].cursor)
        assertEquals(2, h.server.requestCount)
        assertEquals(2L, first.reportedCount)
        assertFalse(first.endKnown)
        val film = first.entries.filterIsInstance<VodCatalogEntry.Title>().single()
        assertEquals(VodCatalogKind.MOVIE, film.kind)
        val second = remote.page(requireNotNull(first.next))
        assertEquals(3, h.server.requestCount)
        assertTrue(second.endKnown)
        val direct = second.entries.filterIsInstance<VodCatalogEntry.Title>().single()
        assertFalse(direct.locator.contains("temporary.mp4"))
        val show = remote.page(categories[1].cursor).entries.filterIsInstance<VodCatalogEntry.Title>().single()
        assertEquals(VodCatalogKind.SERIES, show.kind)
        val results = remote.search("First").entries.filterIsInstance<VodCatalogEntry.Title>()
        assertEquals(5, h.server.requestCount)
        assertEquals(2, results.size)
        assertTrue(results.all { it.membershipId == null })
        assertEquals(film.aliases, results[0].aliases)
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        val old = mutableListOf<VPortalClient.Item>()
        VPortalClient(connection, h.http).catalogue { old.addAll(it) }
        assertEquals(old.first { it.title == "First" }.id, film.membershipId)
        assertEquals(old.first { it.title == "Show" }.id, show.membershipId)
        val other = requireNotNull(library.openRemoteCatalogue(p))
        val before = h.server.requestCount
        try {
            other.page(categories[0].cursor)
            fail("A cursor must not cross source sessions")
        } catch (_: IllegalArgumentException) {}
        assertEquals(before, h.server.requestCount)
    }

    @Test fun remoteCatalogueDoesNotPretendMissingContinuationIsComplete() = runBlocking {
        h.routes["/portal/"] = { text("""{"type":"category","count":500,"items":[
            {"type":"stream","fid":"a","title":"First","request":{"cmd":"play","fid":"a"}}]}""") }
        val result = VPortalClient(connection, h.http).search("First")
        assertEquals(500L, result.reportedCount)
        assertNull(result.next)
        assertFalse(result.endKnown)
        assertEquals(1, h.server.requestCount)
    }

    @Test fun remoteCatalogueAcceptsSearchResponseLargerThanRequestedLimit() = runBlocking {
        h.routes["/portal/"] = {
            val rows = org.json.JSONArray()
            repeat(147) { i ->
                rows.put(JSONObject().put("type", "stream").put("fid", "$i").put("title", "Film $i")
                    .put("request", JSONObject().put("cmd", "play").put("fid", "$i")))
            }
            text(JSONObject().put("type", "category").put("items", rows).toString())
        }
        val result = VPortalClient(connection, h.http).search("Film")
        assertEquals(147, result.entries.size)
        assertNull(result.reportedCount)
        assertNull(result.next)
        assertFalse(result.endKnown)
        assertEquals(1, h.server.requestCount)
    }

    @Test fun searchSeasonsOpenWithoutCategoryMembershipAndKeepDistinctKeys() = runBlocking {
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                return when (body.optString("cmd")) {
                    "" -> text("""{"type":"videoportal","items":[{"type":"category","title":"Shows","request":{"cmd":"shows"}}]}""")
                    "search" -> text("""{"type":"category","items":[
                        {"type":"multistream","fid":"shared","title":"Show Season 1","request":{"cmd":"season","fid":"shared","season":1}},
                        {"type":"multistream","fid":"shared","title":"Show Season 2","request":{"cmd":"season","fid":"shared","season":2}}]}""")
                    "shows" -> text("""{"type":"category","items":[
                        {"type":"multistream","fid":"shared","title":"Show Season 1","request":{"cmd":"season","fid":"shared","season":1}}]}""")
                    "season" -> text("""{"type":"multistream","items":[
                        {"type":"stream","fid":"ep-${body.optInt("season")}","title":"Episode 1","request":{"cmd":"play","fid":"ep-${body.optInt("season")}"}}]}""")
                    else -> text("unexpected", 400)
                }
            }
        }
        val p = playlist()
        val remote = requireNotNull(library.openRemoteCatalogue(p))
        val seasons = remote.search("Show").entries.filterIsInstance<VodCatalogEntry.Title>()
        assertEquals(2, seasons.size)
        assertTrue(seasons.all { it.membershipId == null })
        val first = remote.select(seasons[0], persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Series
        val second = remote.select(seasons[1], persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Series
        assertNotEquals(first.row.seriesId, second.row.seriesId)
        assertEquals(1, library.seriesInfo(p, first.row.seriesId, transient = first.row).episodes.size)
        assertEquals(1, library.seriesInfo(p, second.row.seriesId, transient = second.row).episodes.size)
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        val repo = h.repo()
        val saved1 = repo.persistRemoteVod(app.tiviate.data.catalog.RemoteTitleHandle(remote, seasons[0], first))
            as app.tiviate.data.catalog.RemoteVodSelection.Series
        val saved2 = repo.persistRemoteVod(app.tiviate.data.catalog.RemoteTitleHandle(remote, seasons[1], second))
            as app.tiviate.data.catalog.RemoteVodSelection.Series
        assertEquals(first.row.seriesId, saved1.row.seriesId)
        assertEquals(second.row.seriesId, saved2.row.seriesId)
        assertEquals(2, h.db.vod().libraryCount(p.id).first())
        val reopened = remote.select(seasons[0], persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Series
        assertEquals(saved1.row.seriesId, reopened.row.seriesId)
        val category = remote.root().entries.filterIsInstance<VodCatalogEntry.Category>().single()
        val categorySeason = remote.page(category.cursor).entries.filterIsInstance<VodCatalogEntry.Title>().single()
        val categoryPreview = remote.select(categorySeason, persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Series
        assertEquals(saved1.row.seriesId, categoryPreview.row.seriesId)
        assertEquals(2, h.db.vod().libraryCount(p.id).first())
    }

    @Test fun searchMoviesOpenWithoutCategoryAndResolveFreshPlaybackLinks() = runBlocking {
        var linkVersion = 0
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                return when (body.optString("cmd")) {
                    "" -> text("""{"type":"videoportal","items":[{"type":"category","title":"Films","request":{"cmd":"films"}}]}""")
                    "search" -> text("""{"type":"category","items":[
                        {"type":"stream","fid":"shared","title":"Film A","request":{"cmd":"play","fid":"shared","version":1}},
                        {"type":"stream","fid":"shared","title":"Film A","request":{"cmd":"play","fid":"shared","version":2}},
                        {"type":"stream","title":"Direct film","url":"https://example.test/direct.mp4?v=${++linkVersion}"}]}""")
                    "films" -> text("""{"type":"category","items":[
                        {"type":"stream","fid":"shared","title":"Film A","request":{"cmd":"play","fid":"shared","version":1}}]}""")
                    "play" -> text("""{"type":"stream","url":"https://example.test/movie.mp4?v=${body.getInt("version")}"}""")
                    else -> text("unexpected", 400)
                }
            }
        }
        val p = playlist()
        val remote = requireNotNull(library.openRemoteCatalogue(p))
        val hits = remote.search("Film").entries.filterIsInstance<VodCatalogEntry.Title>()
        assertEquals(3, hits.size)
        assertTrue(hits.all { it.membershipId == null })
        val previews = hits.map { remote.select(it, persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Movie }
        assertEquals(3, previews.map { it.row.streamId }.distinct().size)
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        val repo = h.repo()
        val saved = hits.zip(previews).map { (entry, preview) ->
            repo.persistRemoteVod(app.tiviate.data.catalog.RemoteTitleHandle(remote, entry, preview))
                as app.tiviate.data.catalog.RemoteVodSelection.Movie
        }
        assertEquals(previews.map { it.row.streamId }, saved.map { it.row.streamId })
        assertEquals(3, h.db.vod().libraryCount(p.id).first())
        val provider = VPortalLibrary(h.http)
        assertEquals("https://example.test/movie.mp4?v=1", provider.resolve(p, requireNotNull(saved[0].row.portalCommand)))
        assertEquals("https://example.test/movie.mp4?v=2", provider.resolve(p, requireNotNull(saved[1].row.portalCommand)))
        assertEquals("https://example.test/direct.mp4?v=2", provider.resolve(p, requireNotNull(saved[2].row.portalCommand)))
        val reopened = remote.select(hits[2], persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Movie
        assertEquals(saved[2].row.streamId, reopened.row.streamId)
        val category = remote.root().entries.filterIsInstance<VodCatalogEntry.Category>().single()
        val categoryMovie = remote.page(category.cursor).entries.filterIsInstance<VodCatalogEntry.Title>().single()
        val fromCategory = remote.select(categoryMovie, persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Movie
        assertEquals(saved[0].row.streamId, fromCategory.row.streamId)
        assertEquals(3, h.db.vod().libraryCount(p.id).first())
    }

    @Test fun remoteSelectionKeepsLocalKeysAndNeverImportsUnselectedTitles() = runBlocking {
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                return when (body.optString("cmd")) {
                    "" -> text("""{"type":"videoportal","items":[
                        {"type":"category","title":"Movies","request":{"cmd":"films"}},
                        {"type":"category","title":"Other","request":{"cmd":"other"}}]}""")
                    "films" -> text("""{"type":"category","count":3,"items":[
                        {"type":"stream","fid":"a","title":"First","request":{"cmd":"play","fid":"a"}},
                        {"type":"stream","fid":"b","title":"Second","request":{"cmd":"play","fid":"b"}},
                        {"type":"multistream","fid":"s","title":"Show","request":{"cmd":"show","fid":"s"}}]}""")
                    "other" -> text("""{"type":"category","count":1,"items":[
                        {"type":"stream","fid":"a","title":"First","request":{"cmd":"play","fid":"a"}}]}""")
                    "search" -> text("""{"type":"category","items":[
                        {"type":"stream","fid":"a","title":"First","request":{"cmd":"play","fid":"a"}},
                        {"type":"stream","fid":"b","title":"Second","request":{"cmd":"play","fid":"b"}},
                        {"type":"multistream","fid":"s","title":"Show","request":{"cmd":"show","fid":"s"}}]}""")
                    else -> text("unexpected", 400)
                }
            }
        }
        val p = playlist()
        val remote = requireNotNull(library.openRemoteCatalogue(p))
        val root = remote.root()
        assertSame(root, remote.root())
        assertEquals(1, h.server.requestCount)
        val cats = root.entries.filterIsInstance<VodCatalogEntry.Category>()
        val page = remote.page(cats[0].cursor)
        assertSame(page, remote.page(cats[0].cursor))
        assertEquals(2, h.server.requestCount)
        val titles = page.entries.filterIsInstance<VodCatalogEntry.Title>()
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        val previewMovie = remote.select(titles[0], persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Movie
        val previewSeries = remote.select(titles[2], persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Series
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        val movie = (h.repo().persistRemoteVod(app.tiviate.data.catalog.RemoteTitleHandle(remote, titles[0], previewMovie))
            as app.tiviate.data.catalog.RemoteVodSelection.Movie).row
        val series = (h.repo().persistRemoteVod(app.tiviate.data.catalog.RemoteTitleHandle(remote, titles[2], previewSeries))
            as app.tiviate.data.catalog.RemoteVodSelection.Series).row
        assertEquals(previewMovie.row.streamId, movie.streamId)
        assertEquals(previewSeries.row.seriesId, series.seriesId)
        assertEquals(2, h.db.vod().libraryCount(p.id).first())
        val key = "movie:${movie.streamId}"
        h.db.vod().addMark(app.tiviate.data.db.VodMarkEntity(p.id, key, 1, 10))
        h.db.vod().saveProgress(app.tiviate.data.db.WatchProgressEntity(p.id, key, movie.name, null, 123, 500, 10))
        h.db.vod().savePref(app.tiviate.data.db.TitlePrefEntity(p.id, key, audioLang = "de"))
        val results = remote.search("First").entries.filterIsInstance<VodCatalogEntry.Title>()
        assertEquals(movie.streamId, (remote.select(results[0]) as app.tiviate.data.catalog.RemoteVodSelection.Movie).row.streamId)
        assertEquals(series.seriesId, (remote.select(results[2]) as app.tiviate.data.catalog.RemoteVodSelection.Series).row.seriesId)
        val searchOnly = remote.select(results[1], persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Movie
        assertEquals("Second", searchOnly.row.name)
        assertEquals(2, h.db.vod().libraryCount(p.id).first())
        val other = remote.page(cats[1].cursor).entries.filterIsInstance<VodCatalogEntry.Title>().single()
        assertEquals(app.tiviate.data.catalog.RemoteVodSelection.Unresolved.AMBIGUOUS, remote.select(other))
        assertEquals(2, h.db.vod().libraryCount(p.id).first())
        assertTrue(h.db.vod().isMarked(p.id, key, 1).first())
        assertEquals(123L, h.db.vod().progress(p.id, key)?.positionMs)
        assertEquals("de", h.db.vod().pref(p.id, key)?.audioLang)
        val reserved = app.tiviate.data.stalker.StalkerLibrary.stableId("vportal-movie", requireNotNull(titles[1].membershipId))
        h.db.vod().addMark(app.tiviate.data.db.VodMarkEntity(p.id, "movie:$reserved", 1, 10))
        assertEquals(app.tiviate.data.catalog.RemoteVodSelection.Unresolved.RESERVED_KEY, remote.select(titles[1]))
        assertEquals(2, h.db.vod().libraryCount(p.id).first())
        val fresh = requireNotNull(library.openRemoteCatalogue(p))
        try {
            fresh.select(titles[0])
            fail("Selection from a different source session must be rejected")
        } catch (_: IllegalArgumentException) {}
        val before = h.server.requestCount
        remote.clearCache()
        remote.root()
        assertEquals(before + 1, h.server.requestCount)
    }

    @Test fun advertisedVPortalGenreRoutesRemainReadOnlyAndUnscoped() = runBlocking {
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                if (body.has("genre")) {
                    assertEquals("genre", body.optString("filter"))
                    assertEquals("drama", body.optString("genre"))
                    assertEquals(50, body.optInt("limit"))
                    return if (body.optInt("offset") == 0) text("""{"type":"category","count":2,"items":[
                        {"type":"multistream","fid":"s","title":"Drama","request":{"cmd":"show","fid":"s"}},
                        {"type":"next","request":{"offset":1}}]}""")
                    else text("""{"type":"category","count":2,"items":[
                        {"type":"multistream","fid":"t","title":"Drama 2","request":{"cmd":"show","fid":"t"}}]}""")
                }
                return text("""{"type":"videoportal","items":[{"type":"category","title":"Series","request":{"cmd":"shows"}}],
                    "controls":{"filters":[{"title":"Genres","items":[
                    {"title":"Drama","request":{"filter":"genre","genre":"drama"}},
                    {"title":"Unsafe","request":{"genre":"unsafe","key":"forbidden"}},
                    {"title":"Unrelated","request":{"filter":"year"}},
                    {"title":"Play","request":{"genre":"bad","cmd":"play"}}]}]}}""")
            }
        }
        val p = playlist()
        val remote = requireNotNull(library.openRemoteCatalogue(p))
        val root = remote.root()
        assertEquals(listOf("Drama"), root.genreFilters.map { it.title })
        assertEquals(1, h.server.requestCount)
        val cursor = root.genreFilters.single().cursor
        val first = remote.page(cursor)
        assertEquals(2, h.server.requestCount)
        val title = first.entries.filterIsInstance<VodCatalogEntry.Title>().single()
        assertNull(title.membershipId)
        assertTrue(cursor.search)
        val preview = remote.select(title, persist = false) as app.tiviate.data.catalog.RemoteVodSelection.Series
        assertEquals("Drama", preview.row.name)
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        val reconstructed = app.tiviate.data.catalog.VodCatalogCursor(cursor.owner, cursor.route,
            cursor.categoryKey, cursor.categoryPath, cursor.search, cursor.inheritedMetadata)
        assertSame(first, remote.page(reconstructed))
        assertEquals(2, h.server.requestCount)
        val second = remote.page(requireNotNull(first.next))
        assertEquals(3, h.server.requestCount)
        assertNull(second.entries.filterIsInstance<VodCatalogEntry.Title>().single().membershipId)
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
    }

    @Test fun remotePageCacheIsBoundedAndExpires() = runBlocking {
        var time = 0L
        var requests = 0
        val source = object : app.tiviate.data.catalog.VodCatalogSource {
            override suspend fun root(): app.tiviate.data.catalog.VodCatalogPage = search("root")
            override suspend fun page(cursor: app.tiviate.data.catalog.VodCatalogCursor): app.tiviate.data.catalog.VodCatalogPage = search("page")
            override suspend fun search(query: String): app.tiviate.data.catalog.VodCatalogPage {
                requests++
                return app.tiviate.data.catalog.VodCatalogPage(
                    listOf(VodCatalogEntry.Title(query, VodCatalogKind.MOVIE, null, emptySet(), null,
                        null, null, emptyMap(), "route")), null, null, false)
            }
        }
        val cache = app.tiviate.data.catalog.CachedVodCatalogSource(source, now = { time },
            maxPages = 2, maxEntries = 2, maxChars = 100, ttlMs = 50)
        cache.root()
        cache.search("one")
        cache.root() // keep root most recently used
        assertEquals(2, requests)
        cache.search("two") // evicts one
        cache.root()
        assertEquals(3, requests)
        cache.search("one")
        assertEquals(4, requests)
        time = 51
        cache.root()
        assertEquals(5, requests)
        val large = "x".repeat(150)
        cache.search(large)
        cache.search(large) // over budget, never retained
        assertEquals(7, requests)
    }

    @Test fun categoryCountsPersistWithoutImportAndRetainLastSnapshotOnFailure() = runBlocking {
        var failCategory = false
        var rootContinuation = false
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                return when (body.optString("cmd")) {
                    "" -> {
                        assertEquals(100, body.getInt("limit"))
                        val items = org.json.JSONArray()
                            .put(JSONObject("""{"type":"category","title":"Films","request":{"cmd":"films"}}"""))
                            .put(JSONObject("""{"type":"category","title":"Shows","request":{"cmd":"shows"}}"""))
                        if (rootContinuation) items.put(JSONObject("""{"type":"next","request":{"offset":2}}"""))
                        text(JSONObject().put("type", "videoportal").put("items", items).toString())
                    }
                    "films" -> {
                        assertEquals(10, body.getInt("limit"))
                        assertEquals(0, body.optInt("offset"))
                        text("""{"type":"category","count":13196,"items":[
                            {"type":"stream","fid":"a","title":"Private film","url":"https://example.test/temporary.mp4"},
                            {"type":"next","request":{"offset":1}}]}""")
                    }
                    "shows" -> {
                        assertEquals(10, body.getInt("limit"))
                        if (failCategory) text("unavailable", 404)
                        else text("""{"type":"category","count":4928,"items":[
                            {"type":"multistream","fid":"s","title":"Private show","request":{"cmd":"show","fid":"s"}},
                            {"type":"next","request":{"offset":1}}]}""")
                    }
                    else -> text("unexpected", 400)
                }
            }
        }
        val p = playlist()
        val repo = h.repo()
        assertTrue(repo.refreshVPortalCategorySnapshot(p.id))
        assertEquals(3, h.server.requestCount)
        val snapshot = requireNotNull(h.repo().vportalCategorySnapshot(p.id))
        assertEquals(18124L, snapshot.membershipSum)
        assertEquals(listOf("Films", "Shows"), snapshot.categories.map { it.name })
        assertEquals(1, snapshot.categories[0].sampleMovies)
        assertEquals(1, snapshot.categories[1].sampleSeries)
        val stored = requireNotNull(h.db.vod().cached(app.tiviate.data.catalog.VodCategorySnapshotStore.KIND, p.id.toString()))
        assertFalse(stored.json.contains("Private film"))
        assertFalse(stored.json.contains("temporary.mp4"))
        assertFalse(stored.json.contains(key))
        assertFalse(stored.json.contains("cmd"))
        assertEquals(0, h.db.vod().libraryCount(p.id).first())
        failCategory = true
        assertFalse(repo.refreshVPortalCategorySnapshot(p.id))
        assertEquals(18124L, repo.vportalCategorySnapshot(p.id)?.membershipSum)
        failCategory = false
        rootContinuation = true
        val before = h.server.requestCount
        assertFalse(repo.refreshVPortalCategorySnapshot(p.id))
        assertEquals(before + 1, h.server.requestCount)
        assertEquals(18124L, repo.vportalCategorySnapshot(p.id)?.membershipSum)
        repo.delete(p.id)
        assertNull(h.db.vod().cached(app.tiviate.data.catalog.VodCategorySnapshotStore.KIND, p.id.toString()))
    }

    @Test fun categorySnapshotUnknownCountDoesNotBecomeSampleSize() = runBlocking {
        val store = app.tiviate.data.catalog.VodCategorySnapshotStore(h.db)
        val rows = listOf(
            app.tiviate.data.catalog.VodCategoryCount("one", "Films", 10L, 1, 0, 0),
            app.tiviate.data.catalog.VodCategoryCount("two", "Shows", null, 0, 1, 0))
        val snapshot = app.tiviate.data.catalog.VodCategorySnapshot(rows, 123L)
        store.write(7L, snapshot)
        assertNull(store.read(7L)?.membershipSum)
        assertEquals(123L, store.read(7L)?.fetchedAt)
        assertNull(store.read(8L))
    }

    @Test fun cabinetLinkValidationAndRedaction() {
        val c = requireNotNull(VPortalLink.parse("portal::[key:secret]https\\://example.test/api"))
        assertEquals("https://example.test/api/", c.endpoint)
        assertFalse(c.toString().contains("secret"))
        assertFalse(Logs.clean("portal::[key:secret]https://example.test/api").contains("secret"))
        assertNull(VPortalLink.parse("portal::[key:a b]https://example.test/"))
        assertNull(VPortalLink.parse("portal::[key:a]https://user:pass@example.test/"))
        assertNull(VPortalLink.parse("portal::[key:a]https://example.test/?x=1"))
        assertNull(VPortalLink.of("https://example.test/", "a]"))
    }

    @Test fun catalogueIncludesRootNestedAndPagedTitlesAndResolvesFreshLinks() = runBlocking {
        serve()
        val p = playlist()
        VPortalLibrary(h.http).validate(p)
        assertEquals(4, syncer.sync(p.id))
        assertEquals(4, h.db.vod().libraryCount(p.id).first())
        val items = ArrayList<VPortalClient.Item>()
        VPortalClient(connection, h.http).catalogue { items.addAll(it) }
        val movieItem = items.first { it.title == "Film A" }
        val movieId = app.tiviate.data.stalker.StalkerLibrary.stableId("vportal-movie", movieItem.id)
        val movie = requireNotNull(h.db.vod().movie(p.id, movieId))
        assertEquals("Films", movie.category)
        assertEquals("Plot", library.movieDetails(p, movieId).plot)
        assertTrue(LibraryRepository.supportsLibrary(p))
        val playable = library.moviePlay(p, movie, 321L)
        val ref = requireNotNull(VPortalLinks.parse(playable.url))
        assertEquals(321L, playable.startAtMs)
        assertFalse(playable.url.contains(key))
        assertFalse(ref.locator.contains(key))
        val first = VPortalLibrary(h.http).resolve(p, ref.locator)
        val second = VPortalLibrary(h.http).resolve(p, ref.locator)
        assertNotEquals(first, second)
        val direct = items.first { it.title == "Film B" }
        assertFalse(direct.locator.contains("expiring.mp4"))
        assertEquals("https://example.test/expiring.mp4", VPortalLibrary(h.http).resolve(p, direct.locator))

        val seriesItem = items.first { it.title == "Show" }
        val seriesId = app.tiviate.data.stalker.StalkerLibrary.stableId("vportal-series", seriesItem.id)
        val info = library.seriesInfo(p, seriesId)
        assertEquals(listOf(2, 2), info.episodes.map { it.season })
        assertEquals(listOf(7, 8), info.episodes.map { it.episode })
        val ep = library.episodePlay(p, seriesId, "Show", info.episodes.first(), null, 0)
        assertNotNull(VPortalLinks.parse(ep.url))
    }

    @Test fun missingCategoryPageKeepsOldCatalogueAndOtherCategories() = runBlocking {
        serve()
        val p = playlist()
        assertEquals(4, syncer.sync(p.id))
        val completedAt = h.db.playlists().get(p.id)?.lastSyncAt
        incomplete = true
        h.now += 1000
        assertTrue(runCatching { syncer.sync(p.id) }.isFailure)
        assertEquals(4, h.db.vod().libraryCount(p.id).first())
        assertNotNull(syncer.problems.value[p.id])
        assertEquals(completedAt, h.db.playlists().get(p.id)?.lastSyncAt)
        assertNotNull(h.db.playlists().get(p.id)?.lastError)
    }

    @Test fun refreshAddsOnlyNewIdentityAndPreservesFirstSeenDate() = runBlocking {
        serve()
        val p = playlist()
        h.playlistSyncer().sync(p.id)
        assertNull(h.db.playlists().get(p.id)?.lastSyncAt)
        val initial = h.now
        assertEquals(4, syncer.sync(p.id))
        val old = h.db.vod().findMovies(p.id, "Root film").single()
        assertEquals(initial, old.addedAt)
        newTitle = true
        h.now += 60_000L
        assertEquals(5, syncer.sync(p.id))
        assertEquals(5, h.db.vod().libraryCount(p.id).first())
        val again = h.db.vod().findMovies(p.id, "Root film").single()
        assertEquals(old.streamId, again.streamId)
        assertEquals(initial, again.addedAt)
        assertEquals(h.now, h.db.vod().findMovies(p.id, "New film").single().addedAt)
        assertEquals(h.now, h.db.playlists().get(p.id)?.lastSyncAt)
        assertNull(h.db.playlists().get(p.id)?.lastError)
    }

    @Test fun localCategoryPagingCanReadPastTwentyWithoutPortalRequests() = runBlocking {
        serve()
        val p = playlist()
        syncer.sync(p.id)
        val vod = h.db.vod()
        val seed = vod.findMovies(p.id, "Film A").single()
        val records = (1..105).map { i ->
            seed.copy(streamId = 100000L + i, name = "Local $i", category = "Large group", sortIndex = i)
        }
        vod.upsertMoviesBlocking(records)
        val requestsBefore = h.server.requestCount
        val source = vod.movies(p.id, false, "Large group", "", app.tiviate.data.db.VodSort.PROVIDER)
        val first = source.load(androidx.paging.PagingSource.LoadParams.Refresh(null, 40, true))
                as androidx.paging.PagingSource.LoadResult.Page<Int, app.tiviate.data.db.MovieEntity>
        assertEquals(40, first.data.size)
        assertEquals("Local 1", first.data.first().name)
        val second = source.load(androidx.paging.PagingSource.LoadParams.Append(requireNotNull(first.nextKey), 40, true))
                as androidx.paging.PagingSource.LoadResult.Page<Int, app.tiviate.data.db.MovieEntity>
        assertEquals("Local 41", second.data.first().name)
        val last = source.load(androidx.paging.PagingSource.LoadParams.Append(requireNotNull(second.nextKey), 40, true))
                as androidx.paging.PagingSource.LoadResult.Page<Int, app.tiviate.data.db.MovieEntity>
        assertEquals("Local 105", last.data.last().name)
        assertNull(last.nextKey)
        assertEquals(105, (first.data + second.data + last.data).map { it.streamId }.toSet().size)
        assertEquals(requestsBefore, h.server.requestCount)
        source.invalidate()
    }

    @Test fun quickCheckAddsNewTitlesWithoutReadingLaterPagesOrRewritingOldRows() = runBlocking {
        serve()
        val p = playlist()
        assertEquals(4, syncer.sync(p.id))
        val old = h.db.vod().findMovies(p.id, "Film A").single()
        val later = h.db.vod().findMovies(p.id, "Film B").single()
        val completeAt = h.db.playlists().get(p.id)?.lastSyncAt
        h.now += 60_000L
        val before = h.server.requestCount
        assertEquals(4, syncer.sync(p.id))
        val fullRequests = h.server.requestCount - before
        assertEquals(old, h.db.vod().findMovies(p.id, "Film A").single())
        assertEquals(later, h.db.vod().findMovies(p.id, "Film B").single())
        val fullStamp = h.db.playlists().get(p.id)?.lastSyncAt
        assertNotEquals(completeAt, fullStamp)
        newTitle = true
        incomplete = true // page 2 is unavailable but quick mode must not request it
        h.now += 60_000L
        val next = h.server.requestCount
        assertEquals(4, syncer.sync(p.id, full = false))
        assertTrue(h.server.requestCount - next < fullRequests)
        assertEquals(5, h.db.vod().libraryCount(p.id).first())
        assertEquals(old, h.db.vod().findMovies(p.id, "Film A").single())
        assertEquals(later, h.db.vod().findMovies(p.id, "Film B").single())
        assertEquals(h.now, h.db.vod().findMovies(p.id, "New film").single().addedAt)
        assertEquals(fullStamp, h.db.playlists().get(p.id)?.lastSyncAt)
    }
}
