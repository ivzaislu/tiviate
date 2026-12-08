package app.tiviate.data

import android.util.AtomicFile
import app.tiviate.data.SportsGameJson.game
import app.tiviate.data.SportsGameJson.side
import app.tiviate.data.SportsGameJson.string
import app.tiviate.core.sports.Game
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Side
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Only parsed public sporting metadata. Bounded by age, entry size, total bytes and file count.
 * No channel data, raw HTTP response, provider URLs, or user credentials are persisted here.
 */
internal class SportsPublicCache(root: File, private val clock: () -> Long) {
    private val dir = root.resolve("public")
    private fun maxAge(kind: String) = if (kind in setOf("champclubs", "matchclubs", "clubindex")) 30L * 86_400_000L else SPORTS_WEEK
    private fun maxEntry(kind: String) = if (kind == "aggregate") 2 * 1024 * 1024 else 512 * 1024
    private fun file(kind: String, key: String): AtomicFile {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return AtomicFile(dir.resolve("$kind-$hash.json"))
    }
    @Synchronized private fun read(kind: String, key: String): JSONObject? = try {
        val f = file(kind, key)
        if (!f.baseFile.exists() || f.baseFile.length() > maxEntry(kind)) null else {
            val o = JSONObject(f.readFully().toString(Charsets.UTF_8))
            o.takeIf { it.optInt("v") == 1 && it.optString("key") == key && clock() - it.optLong("at") in 0 until maxAge(kind) }
        }
    } catch (_: Exception) { null }

    @Synchronized private fun write(kind: String, key: String, at: Long, values: JSONArray, logo: String? = null, leagueLogos: Map<String, String> = emptyMap()) {
        try {
            dir.mkdirs()
            val f = file(kind, key)
            if ((read(kind, key)?.optLong("at") ?: 0L) > at) return
            val bytes = JSONObject().put("v", 1).put("key", key).put("at", at).put("rows", values)
                .put("logo", logo).put("leagueLogos", JSONObject(leagueLogos)).toString().toByteArray(Charsets.UTF_8)
            if (bytes.size > maxEntry(kind)) return
            val stream = f.startWrite()
            try { stream.write(bytes); f.finishWrite(stream) } catch (e: Exception) { f.failWrite(stream); throw e }
            val now = clock()
            val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }.orEmpty()
                .sortedByDescending { it.lastModified() }
            var used = 0L
            for ((i, entry) in files.withIndex()) {
                used += entry.length()
                if (i >= 384 || used > 32L * 1024 * 1024 || now - entry.lastModified() > maxAge(entry.name.substringBefore('-'))) AtomicFile(entry).delete()
            }
        } catch (e: Exception) { SportsDiagnostics.failure("public cache", kind, e) }
    }
    fun readGames(key: String): Pair<Long, List<Game>>? = try {
        read("scores", key)?.let { o ->
            val rows = o.getJSONArray("rows")
            check(rows.length() <= 500)
            o.getLong("at") to (0 until rows.length()).map { game(rows.getJSONObject(it)) }
                .filter { it.league == key.substringBefore('|') }
        }
    } catch (_: Exception) { null }
    fun writeGames(key: String, at: Long, games: List<Game>) {
        if (games.size <= 500) write("scores", key, at, JSONArray(games.map(::game)))
    }
    /** One compact file per sport/day rather than hundreds of empty league files. */
    fun readAggregate(key: String): Pair<Long, app.tiviate.core.sports.EspnJson.Aggregate>? = try {
        read("aggregate", key)?.let { o ->
            val rows = o.getJSONArray("rows"); check(rows.length() <= 2000)
            o.getLong("at") to app.tiviate.core.sports.EspnJson.Aggregate(
                (0 until rows.length()).map { game(rows.getJSONObject(it)) },
                o.optJSONObject("leagueLogos")?.optString("unmapped")?.toIntOrNull() ?: 0,
                o.optJSONObject("leagueLogos")?.optString("events")?.toIntOrNull() ?: rows.length())
        }
    } catch (_: Exception) { null }
    fun writeAggregate(key: String, at: Long, data: app.tiviate.core.sports.EspnJson.Aggregate) {
        if (data.games.size <= 2000) write("aggregate", key, at, JSONArray(data.games.map(::game)),
            leagueLogos = mapOf("unmapped" to data.unmapped.toString(), "events" to data.events.toString()))
    }

    fun readMatchTvDay(key: String): Pair<Long, MatchTvDay>? = try {
        read("matchtv", key)?.let { o ->
            val rows = o.getJSONArray("rows"); check(rows.length() <= 1000)
            val logos = o.optJSONObject("leagueLogos") ?: JSONObject()
            o.getLong("at") to MatchTvDay((0 until rows.length()).map { game(rows.getJSONObject(it)) },
                logos.keys().asSequence().mapNotNull { id ->
                    SportsArtwork.httpsImage(string(logos, id))?.let { id to it }
                }.toMap())
        }
    } catch (_: Exception) { null }
    fun writeMatchTvDay(key: String, at: Long, day: MatchTvDay) {
        if (day.games.size <= 1000) write("matchtv", key, at, JSONArray(day.games.map(::game)), leagueLogos = day.logos)
    }

    fun readClubIndex(key: String): Pair<Long, LeagueArtwork>? = try {
        read("clubindex", key)?.let { o ->
            val rows = o.getJSONArray("rows"); check(rows.length() in 1..500)
            o.getLong("at") to LeagueArtwork((0 until rows.length()).map { side(rows.getJSONObject(it)) },
                SportsArtwork.httpsImage(string(o, "logo")))
        }
    } catch (_: Exception) { null }

    fun writeClubIndex(key: String, at: Long, value: LeagueArtwork) {
        if (value.teams.size in 1..500) write("clubindex", key, at, JSONArray(value.teams.map(::side)), value.logoUrl)
    }

    fun readDirectory(key: String, longLived: Boolean = false, matchTv: Boolean = false): Pair<Long, LeagueArtwork>? = try {
        read(if (matchTv) "matchclubs" else if (longLived) "champclubs" else "clubs", key)?.let { o ->
            val rows = o.getJSONArray("rows"); check(rows.length() in 1..500)
            o.getLong("at") to LeagueArtwork((0 until rows.length()).map { side(rows.getJSONObject(it)) },
                SportsArtwork.httpsImage(string(o, "logo")))
        }
    } catch (_: Exception) { null }
    fun writeDirectory(key: String, at: Long, value: LeagueArtwork, longLived: Boolean = false, matchTv: Boolean = false) {
        if (value.teams.size in 1..500) write(if (matchTv) "matchclubs" else if (longLived) "champclubs" else "clubs", key, at, JSONArray(value.teams.map(::side)), value.logoUrl)
    }
}
