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

    @Test fun readyCardRestoresWithoutProgrammeQueryAndNeverStoresPlaybackSecrets() = runBlocking {
        val store = SportsCardStore(folder.root) { now }
        val expected = page()
        store.write(scope, "TODAY", expected)
        val file = folder.root.resolve("cards-v1/today.json")
        assertTrue(file.exists())
        assertFalse(file.readText().contains("secret-token"))
        assertFalse(file.readText().contains("secret-archive"))
        val restored = store.read(scope, "TODAY") { ids ->
            assertEquals(listOf(1L, 2L), ids)
            listOf(channel(1), channel(2)).associateBy { it.id }
        }
        assertEquals(expected, restored)
    }

    @Test fun hiddenAndReusedSourcesAreRemovedButOtherVisibleSourcesRemain() = runBlocking {
        val store = SportsCardStore(folder.root) { now }
        store.write(scope, "TODAY", page())
        val restored = store.read(scope, "TODAY") { mapOf(1L to channel(1), 2L to channel(2, "replacement")) }!!
        assertEquals(listOf(1L), restored.events.single().channels.map { it.id })
        assertTrue(store.read(scope, "TODAY") { emptyMap() }!!.events.isEmpty())
        assertNull(store.read(scope.copy(stamp = "new-guide"), "TODAY") { error("must not resolve stale scope") })
        assertNull(store.read(scope.copy(date = "20261130"), "TODAY") { error("must not resolve stale day") })
        val other = scope.copy(key = scope.key.copy(profile = 2))
        assertNull(store.read(other, "TODAY") { error("must not resolve another profile") })
    }

    @Test fun expiredGuideCardsAreNotRestoredAsLive() = runBlocking {
        val store = SportsCardStore(folder.root) { now + 120_000 }
        store.write(scope, "TODAY", page())
        assertTrue(store.read(scope, "TODAY") { listOf(channel(1), channel(2)).associateBy { it.id } }!!.events.isEmpty())
    }
}
