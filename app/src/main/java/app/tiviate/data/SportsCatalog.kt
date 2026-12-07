package app.tiviate.data

import android.content.Context
import android.util.AtomicFile
import app.tiviate.core.catchup.Catchup
import app.tiviate.core.sports.Leagues
import app.tiviate.data.db.ChannelEntity
import app.tiviate.data.db.TiviateDatabase
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

internal const val SPORTS_WEEK = 7 * 86_400_000L

internal data class SportsCatalogSnapshot(
    val playlistId: Long, val profileId: Long?, val stamp: String, val visibility: String,
    val games: List<SportsGame>, val complete: Boolean, val builtAt: Long,
) {
    fun at(now: Long, guess: Boolean): SportsNow = SportsNow(
        games.filter { it.programme.startMs <= now && it.programme.stopMs > now }.sortedBy { it.programme.startMs },
        games.filter { it.programme.startMs > now && it.programme.startMs < now + 12 * 3_600_000L }.sortedBy { it.programme.startMs },
        games.asSequence().filter { it.programme.stopMs <= now && it.programme.startMs >= now - SPORTS_WEEK }
            .mapNotNull { g ->
                val playable = g.channels.filter { c -> sportsArchiveAvailable(c, g.programme.startMs, g.programme.stopMs, now, guess) }
                if (playable.isEmpty()) null else g.copy(channels = playable)
            }.sortedByDescending { it.programme.startMs }.toList(),
    )
}

internal fun sportsArchiveAvailable(c: ChannelEntity, start: Long, stop: Long, now: Long, guess: Boolean): Boolean =
    start < stop && start >= now - SPORTS_WEEK && Catchup.available(Catchup.effectiveType(c.catchupType, c.catchupSource, guess),
        c.catchupSource, c.catchupDays, start, stop, now)

/** One bounded, private index of actual EPG row/channel IDs. Not a second EPG database; no playback URLs on disk. */
internal class SportsCatalog(
    private val db: TiviateDatabase, private val settings: SettingsStore, private val scores: SportsScores,
    private val guideVersion: suspend () -> Long, private val dir: File, private val syncBusy: () -> Boolean,
    private val context: Context,
) {
    private val finder = SportsFinder(db, System::currentTimeMillis, guideVersion)
    private val file = AtomicFile(dir.resolve("guide-index.json"))
    private val _state = MutableStateFlow<SportsCatalogSnapshot?>(null)
    private fun publish(snapshot: SportsCatalogSnapshot?) {
        scores.catalogueSnapshot = snapshot
        _state.value = snapshot
    }
    val state: StateFlow<SportsCatalogSnapshot?> = _state.asStateFlow()
    private var job: Job? = null
    private var warmJob: Job? = null
    private val preferences = context.getSharedPreferences("sports-catalogue", Context.MODE_PRIVATE)
    private val requested = MutableStateFlow(preferences.getBoolean("used", false))
    @Volatile var screenOpen = false
    fun request() {
        if (!requested.value) {
            requested.value = true
            preferences.edit().putBoolean("used", true).apply()
        }
    }
    private val prefetched = LinkedHashSet<String>()
    private data class Key(val pid: Long?, val profile: Long?, val offsets: Set<String>)
    private fun hash(values: Iterable<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (v in values) {
            digest.update(v.length.toString().toByteArray(Charsets.UTF_8)); digest.update(0.toByte())
            digest.update(v.toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @OptIn(FlowPreview::class)
    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            val keys = combine(settings.settings, requested) { s, used ->
                Key(s.activePlaylistId.takeIf { used || s.sportsScores || s.sportsArtwork == true }, s.activeProfileId, s.guideOffsets)
            }.distinctUntilChanged()
            combine(keys, db.invalidationTracker.createFlow("channel", "group_pref", "kids_group", "epg_source", "playlist")) { key, _ -> key }
                .debounce(750).collectLatest { key ->
                    try { update(key) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { SportsDiagnostics.failure("catalogue", "refresh", e) }
                }
        }
        warmJob = scope.launch(Dispatchers.IO) {
            delay(3_000)
            while (isActive) {
                try { warm() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { SportsDiagnostics.failure("catalogue", "warm", e) }
                delay(30_000)
            }
        }
    }

    fun stop() { job?.cancel(); warmJob?.cancel(); job = null; warmJob = null }

    private suspend fun update(key: Key) {
        val pid = key.pid
        if (pid == null || db.playlists().get(pid)?.enabled != true) { publish(null); return }
        val before = _state.value
        if (before == null || before.playlistId != pid || before.profileId != key.profile) publish(null)
        val rows = db.channels().sportsStamps(pid)
        val visibility = hash(rows.map { it.toString() } + listOf(key.profile.toString()))
        val stamp = hash(listOf("sports-catalog-v3", pid.toString(), visibility, guideVersion().toString()) + key.offsets.sorted())
        val now = System.currentTimeMillis()
        if (before != null && before.stamp == stamp && before.complete && now - before.builtAt in 0 until SPORTS_WEEK) return
        if (before?.visibility != visibility) publish(null)
        val restored = restore(pid, key.profile, stamp, visibility, now)
        if (restored != null) {
            publish(restored)
            SportsDiagnostics.info("catalogue disk games=${restored.games.size}")
            return
        }
        val start = android.os.SystemClock.elapsedRealtime()
        val recognized = HashMap<Long, Pair<Int, String?>>()
        fun prepare(games: List<SportsGame>): List<SportsGame> = games.map { g ->
            val p = g.programme
            val old = recognized[p.id]
            val id = if (old != null && old.first == g.channels.size) old.second else {
                SportsArtwork.guideLeague(p.title, p.subtitle, p.category, g.channels.map { it.name }).also {
                    recognized[p.id] = g.channels.size to it
                }
            }
            g.copy(leagueId = id)
        }
        val games = finder.catalogue(pid, now, rows, idle = {
            while (syncBusy()) delay(1_000)
            currentCoroutineContext().ensureActive()
        }, publish = { partial ->
            val old = _state.value?.takeIf { it.playlistId == pid && it.visibility == visibility }
            if (old?.complete != true) publish(SportsCatalogSnapshot(pid, key.profile, stamp, visibility, prepare(partial), false, now))
        })
        currentCoroutineContext().ensureActive()
        val final = SportsCatalogSnapshot(pid, key.profile, stamp, visibility, prepare(games), true, now)
        publish(final)
        persist(final)
        SportsDiagnostics.info("catalogue ready games=${games.size} elapsedMs=${android.os.SystemClock.elapsedRealtime() - start}")
    }

    private fun persist(snapshot: SportsCatalogSnapshot) {
        try {
            dir.mkdirs()
            val rows = JSONArray()
            for (g in snapshot.games.take(12_000)) rows.put(JSONObject().put("p", g.programme.id)
                .put("c", JSONArray(g.channels.take(64).map { it.id })).put("league", g.leagueId))
            val bytes = JSONObject().put("v", 2).put("stamp", snapshot.stamp).put("at", snapshot.builtAt)
                .put("rows", rows).toString().toByteArray(Charsets.UTF_8)
            check(bytes.size <= 8 * 1024 * 1024)
            val stream = file.startWrite()
            try { stream.write(bytes); file.finishWrite(stream) } catch (e: Exception) { file.failWrite(stream); throw e }
        } catch (e: Exception) { SportsDiagnostics.failure("catalogue", "save", e) }
    }

    private suspend fun restore(pid: Long, profile: Long?, stamp: String, visibility: String, now: Long): SportsCatalogSnapshot? {
        return try {
            if (!file.baseFile.exists() || file.baseFile.length() > 8 * 1024 * 1024) return null
            val obj = JSONObject(file.readFully().toString(Charsets.UTF_8))
            val at = obj.getLong("at")
            if (obj.getInt("v") != 2 || obj.getString("stamp") != stamp || now - at !in 0 until SPORTS_WEEK) return null
            val rows = obj.getJSONArray("rows")
            check(rows.length() <= 12_000)
            val entries = (0 until rows.length()).map { i ->
                val row = rows.getJSONObject(i)
                val c = row.getJSONArray("c"); check(c.length() <= 64)
                Triple(row.getLong("p"), (0 until c.length()).map { c.getLong(it) },
                    row.optString("league").takeIf { Leagues.byId(it) != null })
            }
            val programmes = entries.map { it.first }.distinct().chunked(800).flatMap { db.epg().sportsProgrammes(it) }.associateBy { it.id }
            val channels = entries.flatMap { it.second }.distinct().chunked(800).flatMap { db.channels().sportsChannels(pid, it) }.associateBy { it.id }
            // A changed/missing programme is not served from an obsolete archive index.
            if (entries.isNotEmpty() && programmes.isEmpty()) return null
            val games = entries.mapNotNull { (p, ids, league) ->
                val programme = programmes[p] ?: return@mapNotNull null
                val matched = ids.mapNotNull(channels::get)
                if (matched.isEmpty()) null else SportsGame(programme, matched, league)
            }
            SportsCatalogSnapshot(pid, profile, stamp, visibility, games, true, at)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { SportsDiagnostics.failure("catalogue", "restore", e); null }
    }

    /** While the activity is foreground, keep a small rolling public-data cache warm, independently of SportsScreen. */
    private suspend fun warm() {
        if (syncBusy()) return
        scores.refreshCatalogue()
        if (screenOpen) return
        val s = settings.settings.first()
        val art = s.sportsArtwork ?: s.sportsScores
        if (!art && !s.sportsScores) return
        val snapshot = _state.value?.takeIf { it.playlistId == s.activePlaylistId && it.profileId == s.activeProfileId } ?: return
        val now = System.currentTimeMillis()
        val current = snapshot.at(now, s.catchupGuess)
        val guide = (current.onNow + current.later + current.archive.take(80)).distinctBy { it.programme.id }
        val ids = guide.mapNotNull { it.leagueId }.distinct()
        val preferred = listOf(Leagues.KHL, Leagues.RPL).filter { it in ids }
        val requested = (preferred + ids + SportsScores.followed(s).map { it.league }).distinct().take(96)
        if (art && requested.isNotEmpty()) {
            val directory = scores.teamArtwork(requested, open = false)
            // Preload only recognizable near-term pairs, at card size, not every club in every league.
            val matchers = directory.mapValues { (id, value) -> SportsArtwork.guideMatcher(id, value.teams) }
            val urls = (current.onNow + current.later.take(12) + current.archive.take(8)).flatMap { g ->
                val id = g.leagueId
                val m = id?.let { matchers[it]?.invoke(g.programme.title) ?: g.programme.subtitle?.let { sub -> matchers[it]?.invoke(sub) } }
                listOfNotNull(m?.first?.logoUrl, m?.second?.logoUrl, id?.let { directory[it]?.logoUrl })
            }.distinct().take(24)
            for (url in urls.filterNot { it in prefetched }.take(8)) {
                if (syncBusy() || screenOpen) break
                val result = SingletonImageLoader.get(context).execute(ImageRequest.Builder(context).data(url).size(128, 128).build())
                if (result is coil3.request.SuccessResult) {
                    prefetched += url
                    while (prefetched.size > 256) prefetched.remove(prefetched.first())
                }
                delay(100)
            }
            if (!screenOpen && !syncBusy()) scores.guideHistory(requested, open = false)
        }
        if (!syncBusy() && !screenOpen && (s.sportsScores || (art && s.sportsMatchTv))) scores.warmWindow(requested)
    }

    suspend fun visibleChannel(channel: ChannelEntity): ChannelEntity? {
        val s = settings.settings.first()
        if (s.activePlaylistId != channel.playlistId || db.playlists().get(channel.playlistId)?.enabled != true) return null
        return db.channels().sportsChannels(channel.playlistId, listOf(channel.id)).singleOrNull()
            ?.takeIf { it.stableKey == channel.stableKey }
    }

    /** At playback time, re-check current visibility, actual EPG row and channel archive depth. */
    suspend fun archiveChannel(playlistId: Long, channel: ChannelEntity, game: SportsGame, guess: Boolean): ChannelEntity? {
        val now = System.currentTimeMillis()
        val c = db.channels().sportsChannels(playlistId, listOf(channel.id)).singleOrNull() ?: return null
        val p = game.programme
        if (c.stableKey != channel.stableKey || !sportsArchiveAvailable(c, p.startMs, p.stopMs, now, guess)) return null
        val ref = c.epgRef ?: return null
        val actual = db.epg().programmesFor(listOf(ref), p.startMs, p.stopMs).any {
            it.startMs == p.startMs && it.stopMs == p.stopMs &&
                app.tiviate.core.match.SportsDetector.gameKey(it.title) == app.tiviate.core.match.SportsDetector.gameKey(p.title)
        }
        return c.takeIf { actual }
    }
}
