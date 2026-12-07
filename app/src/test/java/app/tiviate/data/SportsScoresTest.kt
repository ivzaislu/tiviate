package app.tiviate.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tiviate.core.match.Seen
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Leagues
import app.tiviate.data.db.ChannelEntity
import app.tiviate.data.db.EpgOrigin
import app.tiviate.data.db.EpgSourceEntity
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.db.ProgrammeEntity
import app.tiviate.data.db.TiviateDatabase
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Scores from ESPN's scoreboards (a local server here) on a Sunday afternoon in London, matched to the viewer's channels. */
@RunWith(AndroidJUnit4::class)
class SportsScoresTest {

    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), TiviateDatabase::class.java)
        .allowMainThreadQueries().build()
    private val store = SettingsStore.forFile(
        File(ApplicationProvider.getApplicationContext<android.content.Context>().filesDir, "settings-scores-${System.nanoTime()}.preferences_pb"),
    )
    private val server = MockWebServer()
    /** What was asked, as "league|yyyyMMdd". */
    private val asked = CopyOnWriteArrayList<String>()
    /** Answers by "league|yyyyMMdd"; any other day has no games. */
    private val answers = HashMap<String, () -> MockResponse>()
    private var now = 1_795_964_400_000L // 2026-11-29T15:00:00Z, Sunday
    private var zone = TimeZone.getTimeZone("Europe/London")
    private val scores = SportsScores(db, OkHttpClient(), store, guideVersion = { 1L }, clock = { now }, zone = { zone }, country = { "GB" })
    private val espn = SportsEndpoints.espn
    private val cricket = SportsEndpoints.cricket
    private val khl = SportsEndpoints.khl
    private val nhl = SportsEndpoints.nhl
    private val nhlAsked = CopyOnWriteArrayList<String>()
    private var nhlAnswer: ((String) -> MockResponse)? = null
    private val matchTv = SportsEndpoints.matchTv
    private val matchTvAsked = CopyOnWriteArrayList<String>()
    private var matchTvAnswer: ((String) -> MockResponse)? = null
    private val khlAsked = CopyOnWriteArrayList<String>()
    private var khlAnswer: ((RecordedRequest) -> MockResponse)? = null

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                if (url.encodedPath == "/matchtv") {
                    val date = url.queryParameter("date").orEmpty()
                    matchTvAsked += date
                    return matchTvAnswer?.invoke(date) ?: MockResponse().setResponseCode(503)
                }
                if (url.encodedPath.startsWith("/nhl/")) {
                    nhlAsked += url.encodedPath
                    return nhlAnswer?.invoke(url.encodedPath.substringAfterLast('/')) ?: MockResponse().setResponseCode(503)
                }
                if (url.encodedPath.startsWith("/khl/")) {
                    khlAsked += url.encodedPath
                    return khlAnswer?.invoke(request) ?: MockResponse().setResponseCode(503)
                }
                val key = url.encodedPath.removePrefix("/espn/").removeSuffix("/scoreboard") + "|" + url.queryParameter("dates")
                asked += key
                return answers[key]?.invoke() ?: MockResponse().setBody("""{"events":[]}""")
            }
        }
        server.start()
        SportsEndpoints.espn = server.url("/espn").toString()
        SportsEndpoints.cricket = server.url("/espn/cricket/scorepanel").toString()
        SportsEndpoints.khl = server.url("/khl").toString()
        SportsEndpoints.nhl = server.url("/nhl").toString()
        SportsEndpoints.matchTv = server.url("/matchtv").toString()
    }

    @After
    fun tearDown() {
        SportsEndpoints.espn = espn
        SportsEndpoints.cricket = cricket
        SportsEndpoints.khl = khl
        SportsEndpoints.nhl = nhl
        SportsEndpoints.matchTv = matchTv
        server.shutdown()
        db.close()
    }

    @Test
    fun nhlOptInUsesOneSourcePerDateAndFallsBackToEspnOnFailure() = runBlocking {
        zone = TimeZone.getTimeZone("America/New_York")
        scoresOn(NhlJson.LEAGUE)
        val dateKey = "20261129"
        answers["${NhlJson.LEAGUE}|$dateKey"] = day(event("espn-nhl", now - 15 * MIN,
            Team("21", "Colorado Avalanche"), Team("2", "New York Islanders"), state = "in"))
        val before = scores.board(null, SportsDay.TODAY)!!
        assertTrue(nhlAsked.isEmpty())
        assertTrue(before.leagues.flatMap { it.second }.any { it.game.id == "espn-nhl" })
        store.update { it.copy(sportsNhl = true) }
        nhlAnswer = { date -> MockResponse().setBody("""{"currentDate":"$date","games":[{"id":2026020400,"gameDate":"$date","startTimeUTC":"2026-11-29T14:45:00Z","gameState":"LIVE","homeTeam":{"id":2,"name":{"default":"New York Islanders"},"abbrev":"NYI","score":1},"awayTeam":{"id":21,"name":{"default":"Colorado Avalanche"},"abbrev":"COL","score":2}}]}""") }
        val native = scores.board(null, SportsDay.TODAY)!!
        assertEquals(listOf("nhl:2026020400"), native.leagues.flatMap { it.second }.map { it.game.id })
        assertEquals(1, nhlAsked.size)
        now += 61_000
        nhlAnswer = { MockResponse().setResponseCode(503) }
        val fallback = scores.board(null, SportsDay.TODAY)!!
        assertEquals(listOf("espn-nhl"), fallback.leagues.flatMap { it.second }.map { it.game.id })
        assertEquals(2, nhlAsked.size)
        store.update { it.copy(sportsNhl = false) }
        scores.board(null, SportsDay.TODAY)
        assertEquals(2, nhlAsked.size)
    }

    @Test
    fun matchTvUsesOneDailyResponseForMultipleLeaguesAndFallsBack() = runBlocking {
        zone = TimeZone.getTimeZone("America/New_York")
        scoresOn(Leagues.RPL, Leagues.KHL, Leagues.VHL)
        store.update { it.copy(sportsMatchTv = true) }
        matchTvAnswer = { date -> MockResponse().setBody(MatchTvScoresTest.body(date, if (date == "20261129") listOf(
            MatchTvScoresTest.event("SOCCER", "rpl", "Зенит", "Балтика"),
            MatchTvScoresTest.event("HOCKEY", "khl", "Барыс", "Спартак"),
            MatchTvScoresTest.event("HOCKEY", "vhl", "Дизель", "СКА-ВМФ")) else emptyList())) }
        val b = scores.board(null, SportsDay.TODAY, progressive = true)!!
        assertEquals(2, matchTvAsked.size) // Eastern day overlaps two Moscow dates
        assertEquals(setOf(Leagues.RPL, Leagues.KHL, Leagues.VHL), b.leagues.map { it.first.id }.toSet())
        assertTrue(b.leagues.flatMap { it.second }.all { it.game.id.startsWith("matchtv:") })
        assertTrue(asked.isEmpty())
        assertTrue(khlAsked.isEmpty())
        scores.board(null, SportsDay.TODAY, progressive = true)
        assertEquals(2, matchTvAsked.size)
        store.update { it.copy(sportsMatchTv = false) }
        val fallback = scores.board(null, SportsDay.TODAY, progressive = true)!!
        assertFalse(fallback.leagues.any { it.first.id == Leagues.VHL })
        assertTrue(asked.any { it.startsWith(Leagues.RPL + "|") })
        assertEquals(2, matchTvAsked.size)
    }

    @Test
    fun aggregateSoccerReusesOneDayAcrossLeagueRows() = runBlocking {
        zone = TimeZone.getTimeZone("America/New_York")
        val ids = listOf("soccer/eng.1", "soccer/esp.1", "soccer/ger.1", "soccer/ita.1", "soccer/fra.1",
            "soccer/ned.1", "soccer/bel.1", "soccer/por.1", "soccer/eng.2", "soccer/ger.2", "soccer/esp.2", "soccer/ita.2")
        scoresOn(*ids.toTypedArray())
        fun withLeague(json: String, slug: String): String = org.json.JSONObject(json)
            .put("links", org.json.JSONArray().put(org.json.JSONObject().put("href", "https://www.espn.com/soccer/team-stats/_/gameId/1/league/$slug"))).toString()
        answers["soccer/all|20261129"] = day(
            withLeague(event("a", now - 15 * MIN, ARSENAL, CHELSEA, state = "in"), "eng.1"),
            withLeague(event("b", now - 15 * MIN, Team("11", "Real Madrid"), Team("12", "Barcelona"), state = "in"), "esp.1"))
        val board = scores.board(null, SportsDay.TODAY, progressive = true)!!
        assertEquals(1, asked.count { it == "soccer/all|20261129" })
        assertFalse(asked.contains("soccer/eng.1|20261129"))
        assertFalse(asked.contains("soccer/esp.1|20261129"))
        assertTrue(board.leagues.any { it.first.id == "soccer/eng.1" })
        assertTrue(board.leagues.any { it.first.id == "soccer/esp.1" })
        assertEquals(2, board.leagues.flatMap { it.second }.count { it.game.id in setOf("a", "b") })
    }

    @Test
    fun allLeaguesSelectionDoesNotChangeExistingManualChoice() = runBlocking {
        store.update { it.copy(sportsLeagues = setOf("soccer/eng.1"), sportsAllLeagues = true) }
        val s = store.settings.first()
        val picked = SportsScores.leagues(s, "GB")
        assertTrue("volleyball/mens-college-volleyball" in picked)
        assertTrue("basketball/wnba" in picked)
        assertFalse(Leagues.VHL in picked)
        assertEquals(setOf("soccer/eng.1"), SportsScores.leagues(s.copy(sportsAllLeagues = false), "GB"))
        assertNull(scores.board(null, SportsDay.TODAY))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun nothingIsAskedWhileScoresAreOff() = runBlocking {
        store.update { it.copy(sportsLeagues = setOf("soccer/eng.1"), sportsTeams = setOf("soccer/eng.1\u001F359\u001FArsenal")) }
        assertNull(scores.board(null, SportsDay.TODAY))
        assertNull(scores.board(null, SportsDay.TOMORROW))
        assertEquals("ESPN is never asked", 0, server.requestCount)
    }

    @Test
    fun progressiveBoardReturnsBeforeAllLeaguesAndCompletesWithoutLosingResults() = runBlocking {
        scoresOn("soccer/eng.1", "soccer/esp.1", "soccer/ger.1", "soccer/ita.1", "soccer/fra.1", Leagues.RPL)
        answers["${Leagues.RPL}|20261129"] = day(event("rpl1", now - 15 * MIN, Team("1", "Zenit St Petersburg"),
            Team("2", "Spartak Moscow"), state = "in"))
        val first = scores.board(null, SportsDay.TODAY, progressive = true)!!
        assertTrue(first.pending)
        assertFalse(first.failed)
        assertTrue(asked.size <= 8)
        assertTrue(first.leagues.any { it.first.id == Leagues.RPL })
        val second = scores.board(null, SportsDay.TODAY, progressive = true)!!
        assertFalse(second.pending)
        assertFalse(second.failed)
        assertTrue(second.leagues.any { it.first.id == Leagues.RPL })
    }

    @Test
    fun guidePublishesOnAirBeforeLaterAndReusesCompleteCache() = runBlocking {
        val (pid, source) = playlist()
        channels(pid, "Beacon Sports" to "$source:a", "General TV" to "$source:b")
        db.epg().insertProgrammes(listOf(
            programme("$source:a", "Arsenal v Chelsea", now - 30 * MIN),
            programme("$source:a", "Bayern Munich v Borussia Dortmund", now + HOUR),
            programme("$source:b", "Tennis final", now - 15 * MIN).copy(category = "Sports"),
            programme("$source:b", "News", now - 15 * MIN)))
        val finder = SportsFinder(db, { now }, { 1L })
        val partials = mutableListOf<SportsNow>()
        val full = finder.find(pid) { partials += it }
        assertEquals(1, partials.size)
        assertEquals(listOf("Arsenal v Chelsea"), partials.single().onNow.map { it.programme.title })
        assertTrue(partials.single().later.isEmpty())
        assertEquals(setOf("Arsenal v Chelsea", "Tennis final"), full.onNow.map { it.programme.title }.toSet())
        assertEquals(1, full.later.size)
        assertEquals(full, finder.find(pid) { error("Full cache should be reused") })
    }

    @Test
    fun catalogueIncludesExistingArchiveAndOrdinaryChannelSportButNotHiddenChannels() = runBlocking {
        val (pid, source) = playlist()
        channels(pid, "Beacon Sports" to "$source:a", "General TV" to "$source:b", "Hidden Sports" to "$source:c")
        val channelRows = db.channels().allInPlaylist(pid)
        db.channels().updateAllBlocking(channelRows.map { c ->
            c.copy(catchupType = "shift", catchupDays = 7, hidden = c.name == "Hidden Sports")
        })
        db.epg().insertProgrammes(listOf(
            programme("$source:a", "Arsenal v Chelsea", now - 3 * 24 * HOUR),
            programme("$source:b", "Tennis final", now - 2 * 24 * HOUR).copy(category = "Sports"),
            programme("$source:c", "Bayern v Dortmund", now - 24 * HOUR)))
        val finder = SportsFinder(db, { now }, { 1L })
        val games = finder.catalogue(pid, now, db.channels().sportsStamps(pid), {}, {})
        assertEquals(setOf("Arsenal v Chelsea", "Tennis final"), games.map { it.programme.title }.toSet())
        val snap = SportsCatalogSnapshot(pid, null, "stamp", "visible", games, true, now)
        assertEquals(2, snap.at(now, false).archive.size)
    }

    @Test
    fun sportsPublicCacheRestoresResultsWithoutNetwork() = runBlocking {
        scoresOn(Leagues.RPL)
        val dir = File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "sports-cache-${System.nanoTime()}")
        try {
            val first = SportsScores(db, OkHttpClient(), store, { 1L }, { now }, { zone }, { "GB" }, dir)
            answers["${Leagues.RPL}|20261129"] = day(event("rpl1", now - 15 * MIN, Team("1", "Zenit St Petersburg"),
                Team("2", "Spartak Moscow"), state = "in"))
            assertTrue(first.board(null, SportsDay.TODAY)!!.leagues.any { it.first.id == Leagues.RPL })
            val count = server.requestCount
            val second = SportsScores(db, OkHttpClient(), store, { 1L }, { now }, { zone }, { "GB" }, dir)
            assertTrue(second.board(null, SportsDay.TODAY, progressive = true, cachedOnly = true)!!.leagues.any { it.first.id == Leagues.RPL })
            assertEquals(count, server.requestCount)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun archiveWindowUsesEachChannelsActualDepth() = runBlocking {
        val (pid, source) = playlist()
        channels(pid, "Beacon Sports" to "$source:a")
        val c = db.channels().allInPlaylist(pid).single().copy(catchupType = "shift", catchupDays = 3)
        val old = programme("$source:a", "Arsenal v Chelsea", now - 4 * 24 * HOUR)
        val recent = programme("$source:a", "Arsenal v Chelsea", now - 2 * 24 * HOUR)
        assertFalse(sportsArchiveAvailable(c, old.startMs, old.stopMs, now, false))
        assertTrue(sportsArchiveAvailable(c, recent.startMs, recent.stopMs, now, false))
        val snapshot = SportsCatalogSnapshot(pid, null, "stamp", "visible", listOf(SportsGame(old, listOf(c)), SportsGame(recent, listOf(c))), true, now)
        assertEquals(listOf(recent), snapshot.at(now, false).archive.map { it.programme })
        assertFalse(sportsArchiveAvailable(c.copy(catchupType = null, catchupDays = null), recent.startMs, recent.stopMs, now, false))
    }

    @Test
    fun artworkOptInIsIndependentAndHistoryIsBounded() = runBlocking {
        store.update { it.copy(sportsScores = false, sportsArtwork = true, sportsLeagues = setOf(Leagues.RPL)) }
        assertNull(scores.board(null, SportsDay.TODAY))
        val history = scores.guideHistory(listOf(Leagues.RPL))
        assertTrue(Leagues.RPL in history)
        assertEquals(4, server.requestCount)
        assertTrue(asked.all { it.startsWith(Leagues.RPL + "|") })
        store.update { it.copy(sportsArtwork = false) }
        assertTrue(scores.guideHistory(listOf(Leagues.RPL)).isEmpty())
        assertTrue(scores.teamArtwork(listOf(Leagues.RPL)).isEmpty())
        assertEquals(4, server.requestCount)
    }

    @Test
    fun experimentalRplMatchesRussianGuideAndKhlFailureDoesNotHideIt() = runBlocking {
        scoresOn(Leagues.RPL, Leagues.KHL)
        val (pid, source) = playlist()
        channels(pid, "Матч Премьер" to "$source:football")
        db.epg().insertProgrammes(listOf(programme("$source:football", "РПЛ. Спартак — Зенит", now - 15 * MIN)))
        answers["${Leagues.RPL}|20261129"] = day(event("rpl1", now - 15 * MIN, Team("1", "Spartak Moscow"),
            Team("2", "Zenit St Petersburg"), state = "in"))
        val board = scores.board(pid, SportsDay.TODAY)!!
        assertTrue(board.failed)
        val game = board.leagues.single().second.single()
        assertEquals(Leagues.RPL, game.game.league)
        assertEquals("Матч Премьер", game.channels.single().channel.name)
        assertTrue(khlAsked.isNotEmpty())
    }

    @Test
    fun optInKhlAppearsOnTheBoardAndMatchesRussianGuide() = runBlocking {
        scoresOn(Leagues.KHL)
        val (pid, source) = playlist()
        channels(pid, "КХЛ HD" to "$source:hockey")
        db.epg().insertProgrammes(listOf(programme("$source:hockey", "КХЛ. СКА — ЦСКА", now - 15 * MIN)))
        khlAnswer = { request ->
            val url = request.requestUrl!!
            if (url.encodedPath.endsWith("/data.json")) {
                MockResponse().setBody("""{"current_stage_id":370}""")
            } else {
                val start = now - 15 * MIN
                val from = url.queryParameter("q[start_at_gt_time_from_unixtime]")!!.toLong()
                val to = url.queryParameter("q[start_at_lt_time_from_unixtime]")!!.toLong()
                val body = if (start / 1000 in (from + 1) until to)
                    """[{"event":{"id":42,"khl_id":123,"type_id":24,"stage_id":370,"start_at":$start,"game_state_key":"in_progress",
                        "team_a":{"id":1,"khl_id":100,"name":"СКА"},"team_b":{"id":2,"khl_id":200,"name":"ЦСКА"},"score":"2:1"}}]"""
                else "[]"
                MockResponse().setBody(body)
            }
        }
        val board = scores.board(pid, SportsDay.TODAY)!!
        assertFalse(board.failed)
        val game = board.leagues.single().second.single()
        assertEquals(Leagues.KHL, game.game.league)
        assertEquals("2", game.game.home!!.score)
        assertEquals("КХЛ HD", game.channels.single().channel.name)
        assertTrue(asked.isEmpty())
        assertEquals(1, khlAsked.count { it.endsWith("/data.json") })
    }

    @Test
    fun aDayAsksItsEasternDatesOnceWhileFresh() = runBlocking {
        scoresOn("soccer/eng.1")
        // London's Sunday is Saturday 7 pm to Sunday 7 pm in New York; a game spanning both (a Test, a race weekend) comes back twice.
        val game = event("1", at = now + 90 * MIN, home = ARSENAL, away = CHELSEA)
        answers["soccer/eng.1|20261128"] = day(game)
        answers["soccer/eng.1|20261129"] = day(game)
        val board = scores.board(null, SportsDay.TODAY)!!
        assertEquals(listOf("soccer/eng.1|20261128", "soccer/eng.1|20261129"), asked.sorted())
        assertEquals("one card, not one per date", listOf("1"), board.leagues.single().second.map { it.game.id })
        assertFalse(board.failed)

        now += 10 * MIN
        scores.board(null, SportsDay.TODAY)
        assertEquals("still fresh", 2, asked.size)
        now += 6 * MIN
        scores.board(null, SportsDay.TODAY)
        assertEquals("today's date again after 15 minutes; Saturday's keeps", listOf("soccer/eng.1|20261128", "soccer/eng.1|20261129", "soccer/eng.1|20261129"), asked.sorted())
    }

    @Test
    fun aLiveGameIsAskedAgainAfterAMinute() = runBlocking {
        scoresOn("soccer/eng.1")
        answers["soccer/eng.1|20261129"] = day(event("1", at = now - 30 * MIN, home = ARSENAL, away = CHELSEA, state = "in", detail = "30'"))
        val game = scores.board(null, SportsDay.TODAY)!!.leagues.single().second.single().game
        assertEquals(GameState.LIVE, game.state)
        assertEquals("30'", game.status)
        now += 30_000
        scores.board(null, SportsDay.TODAY)
        assertEquals(2, asked.size)
        now += 31_000
        scores.board(null, SportsDay.TODAY)
        assertEquals("only the day with the live game", listOf("soccer/eng.1|20261128", "soccer/eng.1|20261129", "soccer/eng.1|20261129"), asked.sorted())
    }

    @Test
    fun theChannelWhoseGuideNamesBothTeamsShowsIt() = runBlocking {
        scoresOn("soccer/eng.1")
        val (pid, src) = playlist()
        channels(pid, "Beacon Sports" to "$src:b", "Aurora News" to "$src:a", "Cobalt Movies" to "$src:c")
        db.epg().insertProgrammes(
            listOf(
                programme("$src:b", "Premier League", now - 40 * MIN, subtitle = "Arsenal v Chelsea"),
                programme("$src:a", "Arsenal v Chelsea - Highlights", now - 40 * MIN),
                programme("$src:c", "Arsenal v Chelsea", now - 14 * HOUR), // ended long ago
            ),
        )
        answers["soccer/eng.1|20261129"] = day(event("1", at = now - 30 * MIN, home = ARSENAL, away = CHELSEA, state = "in"))
        val board = scores.board(pid, SportsDay.TODAY)!!
        val game = board.leagues.single().second.single()
        assertEquals(listOf("Beacon Sports" to Seen.SURE), game.channels.map { it.channel.name to it.seen })
        assertEquals("the guide row leaves it out", setOf(game.channels.single().programme!!.id), board.seenProgrammes)
    }

    /** Tevium idea (0.7.4, on by default since 0.7.7): "Best quality first" lists a game's channels 4K, FHD, HD, untagged, SD. */
    @Test
    fun bestQualityFirstListsAGamesChannelsFrom4kDown() = runBlocking {
        scoresOn("soccer/eng.1")
        val (pid, src) = playlist()
        channels(pid, "Beacon Sports SD" to "$src:s", "Beacon Sports HD" to "$src:h", "Beacon Sports 4K" to "$src:k")
        db.epg().insertProgrammes(listOf("s", "h", "k").map { programme("$src:$it", "Premier League", now - 40 * MIN, subtitle = "Arsenal v Chelsea") })
        answers["soccer/eng.1|20261129"] = day(event("1", at = now - 30 * MIN, home = ARSENAL, away = CHELSEA, state = "in"))
        suspend fun names() = scores.board(pid, SportsDay.TODAY)!!.leagues.single().second.single().channels.map { it.channel.name }
        assertEquals("on by default since 0.7.7", listOf("Beacon Sports 4K", "Beacon Sports HD", "Beacon Sports SD"), names())
        store.update { it.copy(sportsBestQuality = false) }
        assertEquals("off: the list's own order, at once, not after the 10-minute cache", listOf("Beacon Sports SD", "Beacon Sports HD", "Beacon Sports 4K"), names())
    }

    @Test
    fun aNetworkChannelShowingAnotherGameIsLeftOut() = runBlocking {
        scoresOn("football/nfl")
        val (pid, src) = playlist()
        channels(pid, "US: CBS (WCBS) New York" to "$src:ny", "CBS Miami" to "$src:mia", "CBS Sports Network" to "$src:cbssn")
        val kickoff = now + 60 * MIN
        db.epg().insertProgrammes(
            listOf(
                programme("$src:ny", "NFL Football", kickoff - 10 * MIN),
                // US guides put the matchup in the sub-title: this station has another game.
                programme("$src:mia", "NFL Football", kickoff - 10 * MIN, subtitle = "Jets at Dolphins"),
                programme("$src:cbssn", "NFL Football", kickoff - 10 * MIN),
            ),
        )
        answers["football/nfl|20261129"] = day(event("2", at = kickoff, home = CHARGERS, away = PATRIOTS, networks = listOf("CBS")))
        val game = scores.board(pid, SportsDay.TODAY)!!.leagues.single().second.single()
        assertEquals(listOf("US: CBS (WCBS) New York" to Seen.MAYBE), game.channels.map { it.channel.name to it.seen })
    }

    @Test
    fun aFailedRefreshKeepsTheLastScores() = runBlocking {
        scoresOn("soccer/eng.1")
        answers["soccer/eng.1|20261129"] = day(event("1", at = now - 30 * MIN, home = ARSENAL, away = CHELSEA, state = "in", detail = "30'"))
        assertFalse(scores.board(null, SportsDay.TODAY)!!.failed)
        answers["soccer/eng.1|20261129"] = { MockResponse().setResponseCode(503) }
        now += 61_000
        val board = scores.board(null, SportsDay.TODAY)!!
        assertTrue(board.failed)
        assertEquals("30'", board.leagues.single().second.single().game.status)
    }

    @Test
    fun aDayThatFailedIsAskedAgainAfterAMinute() = runBlocking {
        scoresOn("soccer/eng.1")
        answers["soccer/eng.1|20261128"] = { MockResponse().setResponseCode(503) }
        assertTrue(scores.board(null, SportsDay.TODAY)!!.failed)
        answers.remove("soccer/eng.1|20261128")
        now += 61_000
        assertFalse("not 6 hours later, as for a past day that loaded", scores.board(null, SportsDay.TODAY)!!.failed)
    }

    @Test
    fun whenESPNCantBeReachedTheRestOfTheRoundIsLeftOut() = runBlocking {
        scoresOn("soccer/eng.1", "soccer/esp.1", "soccer/ger.1")
        listOf("eng.1", "esp.1").forEach { l ->
            listOf("20261128", "20261129").forEach { d -> answers["soccer/$l|$d"] = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) } }
        }
        val board = scores.board(null, SportsDay.TODAY)!!
        assertTrue(board.failed)
        assertTrue("no long wait for the other leagues", asked.none { it.startsWith("soccer/ger.1|") })
    }

    @Test
    fun aFollowedTeamsGamesComeFirstFromEveryDay() = runBlocking {
        scoresOn("soccer/esp.1") // Arsenal's own league isn't even picked
        store.update { it.copy(sportsTeams = setOf("soccer/eng.1\u001F359\u001FArsenal")) }
        answers["soccer/eng.1|20261128"] = day(event("10", at = now - 24 * HOUR, home = ARSENAL, away = CHELSEA, state = "post", detail = "FT"))
        answers["soccer/eng.1|20261129"] = day(event("11", at = now + 2 * HOUR, home = CITY, away = BOURNEMOUTH))
        answers["soccer/uefa.champions|20261130"] = day(event("12", at = now + 24 * HOUR, home = BAYERN, away = ARSENAL))
        val board = scores.board(null, SportsDay.TODAY)!!
        assertEquals("tomorrow's Champions League game, then yesterday's result", listOf("12", "10"), board.mine.map { it.game.id })
        assertEquals(setOf("359"), board.mine.first().followed)
        assertTrue("its cups and Europe are asked too", asked.any { it.startsWith("soccer/eng.fa|") } && asked.any { it.startsWith("soccer/uefa.europa|") })
        assertEquals("rows are for the leagues picked", emptyList<String>(), board.leagues.map { it.first.id })

        val champions = board.mine.first()
        assertFalse("one follow covers every competition", scores.toggleFollow(champions.game, champions.game.away!!))
        assertEquals(emptySet<String>(), store.settings.first().sportsTeams)
        assertTrue(scores.toggleFollow(champions.game, champions.game.home!!))
        assertEquals(listOf(FollowedTeam("soccer/uefa.champions", "132", "Bayern Munich")), SportsScores.followed(store.settings.first()))
    }

    @Test
    fun aGameWithNoSetTimeKeepsItsEasternDayAndIsNotLookedUp() = runBlocking {
        zone = TimeZone.getTimeZone("America/Los_Angeles") // 07:00 on Sunday
        scoresOn("football/nfl")
        val (pid, src) = playlist()
        channels(pid, "Beacon Sports" to "$src:b")
        // Dated midnight in New York on Monday: 9 pm on Sunday in Los Angeles.
        val dated = now + 14 * HOUR
        db.epg().insertProgrammes(listOf(programme("$src:b", "Patriots at Chargers", dated - 30 * MIN)))
        answers["football/nfl|20261130"] = day(event("3", at = dated, home = CHARGERS, away = PATRIOTS, detail = "TBD", timeValid = false))
        assertEquals(emptyList<String>(), scores.board(pid, SportsDay.TODAY)!!.leagues.map { it.first.id })
        val game = scores.board(pid, SportsDay.TOMORROW)!!.leagues.single().second.single()
        assertEquals("TBD", game.game.status)
        assertEquals("not matched by a made-up time", emptyList<GameChannel>(), game.channels)
    }

    /** Review: a tournament is "in" all week, with nothing to update by the minute: its day keeps the usual 15 minutes. */
    @Test
    fun aTennisTournamentIsNotAskedAgainEveryMinute() = runBlocking {
        scoresOn("tennis/atp")
        answers["tennis/atp|20261129"] = day(tournament("339", from = now - 3 * 24 * HOUR, state = "in"))
        assertEquals(GameState.LIVE, scores.board(null, SportsDay.TODAY)!!.leagues.single().second.single().game.state)
        val first = asked.size
        now += 2 * MIN
        scores.board(null, SportsDay.TODAY)
        assertEquals("not again after a minute", first, asked.size)
    }

    /** Review: a tournament starts on a date (midnight in New York), which west of New York is still that day, not the evening before. */
    @Test
    fun aTournamentStartingTomorrowIsTomorrowsWestOfNewYork() = runBlocking {
        zone = TimeZone.getTimeZone("America/Los_Angeles") // 07:00 on Sunday
        scoresOn("tennis/atp")
        answers["tennis/atp|20261130"] = day(tournament("8013", from = now + 14 * HOUR)) // Monday 05:00Z: Sunday 21:00 here
        assertEquals(emptyList<String>(), scores.board(null, SportsDay.TODAY)!!.leagues.flatMap { it.second }.map { it.game.id })
        assertEquals(listOf("8013"), scores.board(null, SportsDay.TOMORROW)!!.leagues.single().second.map { it.game.id })
    }

    private fun tournament(id: String, from: Long, state: String = "pre") =
        """{"id":"$id","date":"${iso(from)}","endDate":"${iso(from + 6 * 24 * HOUR)}","name":"ATP Finals","status":{"type":{"state":"$state"}}}"""

    private suspend fun scoresOn(vararg leagues: String) = store.update { it.copy(sportsScores = true, sportsLeagues = leagues.toSet()) }

    private suspend fun playlist(): Pair<Long, Long> =
        db.playlists().insert(PlaylistEntity(name = "P", type = PlaylistType.M3U_URL, url = "u")) to
            db.epg().insertSource(EpgSourceEntity(url = "e", name = "E", origin = EpgOrigin.MANUAL))

    private suspend fun channels(pid: Long, vararg named: Pair<String, String>) = db.channels().insertAll(
        named.mapIndexed { i, (name, ref) ->
            ChannelEntity(
                playlistId = pid, stableKey = name, number = i + 1, name = name, groupName = null, logoUrl = null, streamUrl = "s$i",
                tvgId = null, tvgName = null, userAgent = null, referrer = null, epgRef = ref, logoFallback = null,
                catchupDays = null, sortIndex = i + 1, syncStamp = 1,
            )
        },
    )

    /** Two hours from [start]. */
    private fun programme(ref: String, title: String, start: Long, subtitle: String? = null) = ProgrammeEntity(
        sourceId = ref.substringBefore(':').toLong(), epgRef = ref, startMs = start, stopMs = start + 2 * HOUR, title = title,
        subtitle = subtitle, generation = 0,
    )

    private class Team(val id: String, val name: String, val short: String = name)

    /** One game as a scoreboard has it, trimmed to what Tiviate reads. */
    private fun event(
        id: String, at: Long, home: Team, away: Team, state: String = "pre", detail: String = "Scheduled",
        networks: List<String> = emptyList(), timeValid: Boolean = true,
    ) = """{"id":"$id","date":"${iso(at)}","name":"${away.name} at ${home.name}",
        "competitions":[{"timeValid":$timeValid,"status":{"type":{"state":"$state","shortDetail":"$detail"}},
        "competitors":[${side(home, "home")},${side(away, "away")}],
        "broadcasts":[{"market":"national","names":[${networks.joinToString { "\"$it\"" }}]}]}]}"""

    private fun side(t: Team, at: String) =
        """{"homeAway":"$at","score":"0","team":{"id":"${t.id}","displayName":"${t.name}","shortDisplayName":"${t.short}"}}"""

    private fun day(vararg events: String): () -> MockResponse = { MockResponse().setBody("""{"events":[${events.joinToString(",")}]}""") }

    private fun iso(ms: Long) = SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

    private companion object {
        const val MIN = 60_000L
        const val HOUR = 3_600_000L
        val ARSENAL = Team("359", "Arsenal")
        val CHELSEA = Team("363", "Chelsea")
        val CITY = Team("382", "Manchester City", "Man City")
        val BOURNEMOUTH = Team("349", "AFC Bournemouth", "Bournemouth")
        val BAYERN = Team("132", "Bayern Munich")
        val CHARGERS = Team("24", "Los Angeles Chargers", "Chargers")
        val PATRIOTS = Team("17", "New England Patriots", "Patriots")
    }
}
