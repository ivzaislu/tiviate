package app.tiviate.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tiviate.core.sports.GameState
import app.tiviate.data.db.ChannelEntity
import app.tiviate.data.db.ProgrammeEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SportsCardStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val now = 1_795_964_400_000L
    private fun channel(id: Long, stable: String = "channel-" + id) = ChannelEntity(
        id = id, playlistId = 1, stableKey = stable, number = id.toInt(), name = "ZDF",
        groupName = "Germany", logoUrl = null, streamUrl = "https://private.example/secret-token",
        tvgId = null, tvgName = null, userAgent = null, referrer = null, epgRef = "1:zdf",
        logoFallback = null, catchupDays = 7, sortIndex = 0, syncStamp = 1,
        catchupType = "default", catchupSource = "https://private.example/secret-archive",
    )
    private val scope = SportsCardsState(SportsCardKey.of(AppSettings(activePlaylistId = 1)), "stamp", "20261129")
    private fun page(): PreparedSportsPage {
        val programme = ProgrammeEntity(id = 9, sourceId = 1, epgRef = "1:zdf",
            startMs = now - 60_000, stopMs = now + 60_000, title = "Football",
            category = "Sport", generation = 1)
        return PreparedSportsPage(listOf(EventTile("guide:9", "Sports on now", "soccer", GameState.LIVE,
            guide = SportsGame(programme, listOf(channel(1), channel(2))))), emptyList())
    }

    @Test fun sportsModesNeverMixMatchesShowsOrFavoriteRows() {
        val match = page().events.single()
        val g = match.guide!!
        val show = match.copy(key = "guide:10", sport = "shows", guide = g.copy(
            programme = g.programme.copy(id = 10, title = "Premier League Review Show")))
        val mixed = listOf(match, show)
        fun cards(shows: Boolean, archive: Boolean) =
            app.tiviate.ui.search.homeCells(mixed, true, false, false, archive, showsMode = shows)
        for (archive in listOf(false, true)) {
            assertEquals(listOf(match.key), cards(false, archive).mapNotNull { it.event?.key })
            assertEquals(listOf(show.key), cards(true, archive).mapNotNull { it.event?.key })
            assertFalse(cards(true, archive).any { it.favoriteRow })
        }
        assertEquals("Shows on air", cards(true, false).first().heading)
        assertTrue(app.tiviate.ui.search.sportsModeMatches(match, false))
        assertFalse(app.tiviate.ui.search.sportsModeMatches(show, false))
    }

    @Test fun sportsShowsRetainGuideAndArchiveButNeverScoreOrCrests() = runBlocking {
        val original = page().events.single().guide!!
        val show = original.copy(programme = original.programme.copy(title = "Premier League Review Show"), leagueId = null)
        assertTrue(show.isShow)
        val live = sportsEvents(null, SportsNow(listOf(show), emptyList()), 0).single()
        assertEquals("shows", live.sport)
        assertTrue(live.playable(now))
        assertTrue(live.displayTeams.isEmpty())
        assertNull(live.board)
        assertNull(live.guideCompetition)
        assertTrue(sportsStartupLeagues(listOf(live)).isEmpty())
        val finished = show.copy(programme = show.programme.copy(startMs = now - 7_200_000, stopMs = now - 3_600_000))
        val snapshot = SportsCatalogSnapshot(1, null, "stamp", "visible", listOf(finished), true, now)
        val archive = snapshot.at(now, false).archive
        assertEquals(1, archive.size)
        val tile = sportsEvents(null, SportsNow(emptyList(), emptyList(), archive), 0, true).single()
        assertTrue(tile.archive)
        assertEquals("shows", tile.sport)
        assertNull(tile.visibleSources(emptyMap(), now, false))
        val store = SportsCardStore(folder.root) { now }
        val prepared = PreparedSportsPage(listOf(tile), emptyList())
        store.write(scope, SportsCalendar.ARCHIVE, prepared)
        val restored = store.read(scope, SportsCalendar.ARCHIVE) { mapOf(1L to channel(1), 2L to channel(2)) }!!
        assertEquals("shows", restored.events.single().sport)
        assertTrue(restored.events.single().guide!!.isShow)
        assertTrue(restored.events.single().displayTeams.isEmpty())
    }

    @Test fun readyCardRestoresWithoutProgrammeQueryAndNeverStoresPlaybackSecrets() = runBlocking {
        val store = SportsCardStore(folder.root) { now }
        val expected = page()
        store.write(scope, "20261129", expected)
        val file = folder.root.resolve("cards-v2/20261129.json")
        assertTrue(file.exists())
        assertTrue(store.hasCurrentPage(scope, "20261129"))
        assertFalse(store.hasCurrentPage(scope.copy(stamp = "other"), "20261129"))
        assertFalse(file.readText().contains("secret-token"))
        assertFalse(file.readText().contains("secret-archive"))
        val restored = store.read(scope, "20261129") { ids ->
            assertEquals(listOf(1L, 2L), ids)
            listOf(channel(1), channel(2)).associateBy { it.id }
        }
        assertEquals(expected, restored)
    }

    @Test fun hiddenAndReusedSourcesAreRemovedButOtherVisibleSourcesRemain() = runBlocking {
        val store = SportsCardStore(folder.root) { now }
        store.write(scope, "20261129", page())
        val restored = store.read(scope, "20261129") { mapOf(1L to channel(1), 2L to channel(2, "replacement")) }!!
        assertEquals(listOf(1L), restored.events.single().channels.map { it.id })
        assertTrue(store.read(scope, "20261129") { emptyMap() }!!.events.isEmpty())
        assertNull(store.read(scope.copy(stamp = "new-guide"), "20261129") { error("must not resolve stale scope") })
        assertTrue(store.read(scope.copy(stamp = "new-guide"), "20261129", publicFallback = true) { error("old guide must not resolve channels") }!!.events.isEmpty())
        assertEquals(restored, store.read(scope.copy(date = "20261130"), "20261129") { mapOf(1L to channel(1), 2L to channel(2, "replacement")) })
        assertNull(store.read(scope, "20261130") { error("must not resolve absent day") })
        val other = scope.copy(key = scope.key.copy(profile = 2))
        assertNull(store.read(other, "20261129") { error("must not resolve another profile") })
    }

    @Test fun retentionRemovesDatesOutsideConfiguredWindow() = runBlocking {
        val store = SportsCardStore(folder.root) { now }
        val limited = scope.copy(key = scope.key.copy(pastDays = 1, futureDays = 1))
        store.write(limited, "20261127", page())
        store.write(limited, "20261129", page())
        store.write(limited, "20261201", page())
        store.prune(limited)
        assertFalse(folder.root.resolve("cards-v2/20261127.json").exists())
        assertFalse(folder.root.resolve("cards-v2/20261201.json").exists())
        assertTrue(folder.root.resolve("cards-v2/20261129.json").exists())
    }

    @Test fun calendarRespectsMonthBoundaryAndDst() {
        assertEquals("20261201", SportsCalendar.day("20261129", 2))
        assertEquals("20261130", SportsCalendar.day("20261201", -1))
        assertEquals(listOf(0, -1, 1, 2, 3), SportsCalendar.offsets(1, 3))
        val zone = java.util.TimeZone.getTimeZone("Europe/Berlin")
        val noon = java.util.Calendar.getInstance(zone).apply {
            clear(); set(2026, java.util.Calendar.MARCH, 29, 12, 0)
        }.timeInMillis
        assertEquals(23 * 3_600_000L, SportsCalendar.start(noon, 1, zone) - SportsCalendar.start(noon, 0, zone))
    }

    @Test fun persistentClubIndexReusesOnlyPublicMetadataWithinProviderScope() {
        val league = "soccer/eng.1"
        val cup = "soccer/uefa.champions"
        val settings = AppSettings(sportsArtwork = true, sportsChampionat = true)
        val side = app.tiviate.core.sports.Side("123", "Arsenal", "Arsenal", listOf("Arsenal"), "3", true, "https://example.test/arsenal.png")
        val disk = SportsPublicCache(folder.root) { now }
        val index = SportsClubIndex(disk) { now }
        val first = index.enrich(settings, listOf(league, cup), mapOf(league to LeagueArtwork(listOf(side)),
            cup to LeagueArtwork(listOf(side.copy(logoUrl = null)))), false)
        assertEquals(side.logoUrl, first.getValue(cup).teams.single().logoUrl)
        assertNull(first.getValue(league).teams.single().score)
        assertFalse(first.getValue(league).teams.single().winner)
        val restored = SportsClubIndex(disk) { now }
        assertEquals(side.logoUrl, restored.enrich(settings, listOf(league), emptyMap(), true).getValue(league).teams.single().logoUrl)
        assertTrue(restored.enrich(settings.copy(sportsChampionat = false), listOf(league), emptyMap(), true).isEmpty())
        val changed = side.copy(name = "Different club", short = "Different club", logoUrl = null)
        assertNull(restored.enrich(settings, listOf(league), mapOf(league to LeagueArtwork(listOf(changed))), false)
            .getValue(league).teams.single().logoUrl)
    }

    @Test fun khlSwitchDoesNotChangeOtherLeagueSelections() {
        val all = AppSettings(sportsAllLeagues = true)
        val off = SportsScores.toggleKhl(all, "DE")
        assertTrue(off.sportsAllLeagues)
        assertFalse(app.tiviate.core.sports.Leagues.KHL in SportsScores.leagues(off, "DE"))
        assertEquals(SportsScores.leagues(all, "DE") - app.tiviate.core.sports.Leagues.KHL, SportsScores.leagues(off, "DE"))
        assertEquals(all, SportsScores.toggleKhl(off, "DE"))
        val selected = AppSettings(sportsLeagues = setOf("soccer/eng.1"))
        val on = SportsScores.toggleKhl(selected, "DE")
        assertEquals(setOf("soccer/eng.1", app.tiviate.core.sports.Leagues.KHL), SportsScores.leagues(on, "DE"))
    }

    @Test fun liveCardsStayInPlaceWhenArtworkArrives() {
        val a = page().events.single()
        val b = a.copy(key = "guide:10", guide = a.guide!!.copy(programme = a.guide.programme.copy(id = 10)))
        val old = app.tiviate.ui.search.homeCells(listOf(a, b), false, false, false, false)
        val side = app.tiviate.core.sports.Side("a", "Arsenal", "Arsenal", emptyList(), null, false, "https://example.test/a.png")
        val enriched = b.copy(guideArt = GuideArtwork("soccer/eng.1", side, side.copy(id = "b", name = "Chelsea")))
        val next = app.tiviate.ui.search.homeCells(listOf(enriched, a), false, false, false, false, old)
        assertEquals(old.map { it.key }, next.map { it.key })
        assertEquals(enriched, next.first { it.key == b.key }.event)
        val fresh = app.tiviate.ui.search.homeCells(listOf(a, enriched), false, false, false, false)
        assertTrue(fresh.any { it.heading == "Live and on air" })
        val removed = app.tiviate.ui.search.homeCells(listOf(a), false, false, false, false, next)
        assertFalse(removed.any { it.key == b.key })
        val finished = a.copy(state = GameState.POST)
        val changed = app.tiviate.ui.search.homeCells(listOf(finished, enriched), false, false, false, false, next)
        assertTrue(changed.any { it.heading == "Finished games" })
        assertEquals(GameState.POST, changed.first { it.key == a.key }.event?.state)
    }

    @Test fun partialGuideCardCanBeEnrichedWithoutBuildingTheScheduleAgain() {
        val initial = page()
        val g = initial.events.single().guide!!
        val league = "hockey/nhl"
        val card = initial.events.single().copy(sport = "hockey",
            guide = g.copy(programme = g.programme.copy(title = "Eishockey: NHL – Colorado Avalanche @ New York Islanders"), leagueId = league))
        val partial = initial.copy(events = listOf(card), pending = true)
        val teams = listOf(
            app.tiviate.core.sports.Side("col", "Colorado Avalanche", "Avalanche", listOf("Colorado Avalanche"), null, false, "https://example.test/col.png"),
            app.tiviate.core.sports.Side("nyi", "New York Islanders", "Islanders", listOf("New York Islanders"), null, false, "https://example.test/nyi.png"))
        val builder = SportsCardBuilder()
        assertEquals(listOf(league), sportsStartupLeagues(partial.events))
        val enriched = builder.decorate(AppSettings(sportsArtwork = true), "0", partial,
            mapOf(league to LeagueArtwork(teams)), emptyMap())
        assertEquals(card.key, enriched.events.single().key)
        assertEquals(card.channels, enriched.events.single().channels)
        assertEquals("https://example.test/col.png", enriched.events.single().guideArt?.first?.logoUrl)
        assertTrue(enriched.pending)
    }

    @Test fun countryArtworkEnrichesUnclassifiedCardsAndInvalidatesOnDirectoryChange() {
        val initial = page()
        val g = initial.events.single().guide!!
        val title = "Футбол. Германия. Айнтрахт Франкфурт – Вердер Бремен"
        val card = initial.events.single().copy(guide = g.copy(programme = g.programme.copy(title = title)))
        val partial = initial.copy(events = listOf(card))
        val a = app.tiviate.core.sports.Side("101", "Eintracht Frankfurt", "Eintracht Frankfurt", emptyList(), null, false, "https://example.test/a.png")
        val b = app.tiviate.core.sports.Side("102", "Werder Bremen", "Werder Bremen", emptyList(), null, false, "https://example.test/b.png")
        val directory = mapOf("soccer/ger.1" to LeagueArtwork(listOf(a, b)))
        val builder = SportsCardBuilder()
        val settings = AppSettings(sportsArtwork = true)
        val enriched = builder.decorate(settings, "0", partial, directory, emptyMap())
        val result = enriched.events.single()
        assertEquals(card.key, result.key)
        assertNull(result.guide?.leagueId)
        assertNull(result.board)
        assertNull(result.leagueLogo)
        assertEquals(SportsCountryArtwork.UNKNOWN_COMPETITION, result.guideArt?.league)
        assertEquals(emptyList<String>(), sportsStartupLeagues(enriched.events))
        val removed = builder.decorate(settings, "0", enriched, emptyMap(), emptyMap())
        assertNull(removed.events.single().guideArt)
        val disabled = builder.decorate(settings.copy(sportsArtwork = false), "0", enriched, directory, emptyMap())
        assertNull(disabled.events.single().guideArt)
    }

    @Test fun expiredGuideCardsAreNotRestoredAsLive() = runBlocking {
        val store = SportsCardStore(folder.root) { now + 120_000 }
        store.write(scope, "20261129", page())
        assertTrue(store.read(scope, "20261129") { listOf(channel(1), channel(2)).associateBy { it.id } }!!.events.isEmpty())
    }
}
