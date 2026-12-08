package app.tiviate.data

import android.content.Context
import android.util.AtomicFile
import app.tiviate.core.catchup.Catchup
import app.tiviate.core.match.SportsDetector
import app.tiviate.core.sports.Leagues
import app.tiviate.data.db.ChannelEntity
import app.tiviate.data.db.TiviateDatabase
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
    val excluded: List<ExcludedSportsProgramme> = emptyList(),
    val excludedObserved: Boolean = false,
) {
    fun at(now: Long, guess: Boolean, pastDays: Int = 7): SportsNow {
        val floor = SportsCalendar.start(now, -pastDays.coerceIn(1, 14))
        return SportsNow(
        games.filter { it.programme.startMs <= now && it.programme.stopMs > now }.sortedBy { it.programme.startMs },
        games.filter { it.programme.startMs > now && it.programme.startMs < now + 12 * 3_600_000L }.sortedBy { it.programme.startMs },
        games.asSequence().filter { it.programme.stopMs <= now && it.programme.startMs >= floor }
            .mapNotNull { g ->
                val playable = g.channels.filter { c -> sportsArchiveAvailable(c, g.programme.startMs, g.programme.stopMs, now, guess, pastDays) }
                if (playable.isEmpty()) null else g.copy(channels = playable)
            }.sortedByDescending { it.programme.startMs }.toList(),
        )
    }
}

internal fun sportsArchiveAvailable(c: ChannelEntity, start: Long, stop: Long, now: Long, guess: Boolean, pastDays: Int = 7): Boolean =
    start < stop && start >= now - pastDays.coerceIn(1, 14) * 86_400_000L && Catchup.available(Catchup.effectiveType(c.catchupType, c.catchupSource, guess),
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
    private data class Key(val pid: Long?, val profile: Long?, val offsets: Set<String>, val past: Int, val future: Int)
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
                Key(s.activePlaylistId.takeIf { used || s.sportsScores || s.sportsArtwork == true }, s.activeProfileId, s.guideOffsets, s.sportsPastDays.coerceIn(1, 14), s.sportsFutureDays.coerceIn(1, 14))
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
        // v5 includes editorial shows: one normal rebuild is required for old match-only indexes.
        val stamp = hash(listOf("sports-catalog-v5", pid.toString(), visibility, guideVersion().toString(), key.past.toString(), key.future.toString()) + key.offsets.sorted()) + ":names9"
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
            if (g.isShow) return@map g.copy(leagueId = null)
            val p = g.programme
            val old = recognized[p.id]
            val id = if (old != null && old.first == g.channels.size) old.second else {
                SportsArtwork.guideLeague(p.title, p.subtitle, p.category, g.channels.map { it.name }).also {
                    recognized[p.id] = g.channels.size to it
                }
            }
            g.copy(leagueId = id)
        }
        val excluded = LinkedHashMap<Pair<String, Long>, ExcludedSportsProgramme>()
        val games = finder.catalogue(pid, now, rows, idle = {
            while (syncBusy()) delay(1_000)
            currentCoroutineContext().ensureActive()
        }, publish = { partial ->
            val old = _state.value?.takeIf { it.playlistId == pid && it.visibility == visibility }
            if (old?.complete != true) publish(SportsCatalogSnapshot(pid, key.profile, stamp, visibility, prepare(partial), false, now, excluded.values.toList(), true))
        }, pastDays = key.past, futureDays = key.future, onExcluded = { p, ids ->
            if (excluded.size < 500 && ids.isNotEmpty()) {
                val title = SportsReport.clean(p.title)
                val k = title to p.startMs
                val before = excluded[k]
                excluded[k] = ExcludedSportsProgramme(title, p.startMs,
                    (before?.channelIds.orEmpty() + ids).distinct().take(64))
            }
        })
        currentCoroutineContext().ensureActive()
        val final = SportsCatalogSnapshot(pid, key.profile, stamp, visibility, prepare(games), true, now, excluded.values.toList(), true)
        publish(final)
        persist(final)
        SportsDiagnostics.info("catalogue ready games=${games.size} elapsedMs=${android.os.SystemClock.elapsedRealtime() - start}")
    }

    private fun persist(snapshot: SportsCatalogSnapshot) {
        try {
            dir.mkdirs()
            val rows = JSONArray()
            for (g in snapshot.games.take(14_000)) rows.put(JSONObject().put("p", g.programme.id)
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
            val oldStamp = obj.getString("stamp")
            val originalStamp = stamp.removeSuffix(":names9")
            val migrateNames = oldStamp == originalStamp || (2..8).any { oldStamp == originalStamp + ":names$it" }
            if (obj.getInt("v") != 2 || (oldStamp != stamp && !migrateNames) || now - at !in 0 until SPORTS_WEEK) return null
            val rows = obj.getJSONArray("rows")
            check(rows.length() <= 14_000)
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
                if (SportsDetector.isNonMatchProgramme(programme.title)) {
                    val showChannels = matched.filter { channel ->
                        // Stored source IDs are still checked against the current visible channel set.
                        SportsDetector.isSportsShow(programme.title, programme.category?.split(app.tiviate.core.xmltv.XmltvProgramme.CATEGORY_SEPARATOR).orEmpty(),
                            SportsDetector.isSportsChannel(channel.name, channel.groupName))
                    }
                    return@mapNotNull if (showChannels.isEmpty()) null else SportsGame(programme, showChannels)
                }
                if (matched.isEmpty()) null else SportsGame(programme, matched, if (migrateNames)
                    SportsArtwork.guideLeague(programme.title, programme.subtitle, programme.category, matched.map { it.name }) else league)
            }
            SportsCatalogSnapshot(pid, profile, stamp, visibility, games, true, at).also {
                if (migrateNames) persist(it)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { SportsDiagnostics.failure("catalogue", "restore", e); null }
    }

    /** Discovery is independent; the card repository owns the rolling score/artwork warm-up. */
    private suspend fun warm() {
        if (!syncBusy()) scores.refreshCatalogue()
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
        if (c.stableKey != channel.stableKey || !sportsArchiveAvailable(c, p.startMs, p.stopMs, now, guess, settings.settings.first().sportsPastDays)) return null
        val ref = c.epgRef ?: return null
        val actual = db.epg().programmesFor(listOf(ref), p.startMs, p.stopMs).any {
            it.startMs == p.startMs && it.stopMs == p.stopMs &&
                app.tiviate.core.match.SportsDetector.gameKey(it.title) == app.tiviate.core.match.SportsDetector.gameKey(p.title)
        }
        return c.takeIf { actual }
    }
}
