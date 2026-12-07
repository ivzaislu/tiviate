package app.tiviate.data

import android.util.AtomicFile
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
    private fun maxEntry(kind: String) = if (kind == "aggregate") 2 * 1024 * 1024 else 512 * 1024
    private fun file(kind: String, key: String): AtomicFile {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return AtomicFile(dir.resolve("$kind-$hash.json"))
    }
    private fun string(o: JSONObject, key: String): String? =
        if (o.isNull(key)) null else o.optString(key).takeIf { it.isNotBlank() }
    private fun strings(a: JSONArray): List<String> = (0 until a.length()).map { a.getString(it) }
    private fun side(s: Side): JSONObject = JSONObject().put("id", s.id).put("name", s.name).put("short", s.short)
        .put("names", JSONArray(s.names)).put("score", s.score).put("winner", s.winner).put("logo", s.logoUrl)
    private fun side(o: JSONObject): Side = Side(string(o, "id"), o.getString("name"), o.getString("short"),
        strings(o.getJSONArray("names")), string(o, "score"), o.optBoolean("winner"), SportsArtwork.httpsImage(string(o, "logo")))
    private fun game(g: Game): JSONObject = JSONObject().put("id", g.id).put("league", g.league)
        .put("start", g.startMs).put("end", g.endMs).put("allDay", g.allDay).put("state", g.state.name)
        .put("status", g.status).put("title", g.title).put("home", g.home?.let(::side)).put("away", g.away?.let(::side))
        .put("networks", JSONArray(g.networks)).put("timeValid", g.timeValid)
    private fun game(o: JSONObject): Game = Game(o.getString("id"), o.getString("league"), o.getLong("start"),
        o.optLong("end", -1).takeIf { it >= 0 }, o.getBoolean("allDay"), GameState.valueOf(o.getString("state")),
        string(o, "status"), o.getString("title"), o.optJSONObject("home")?.let(::side), o.optJSONObject("away")?.let(::side),
        strings(o.getJSONArray("networks")), o.optBoolean("timeValid", true))

    @Synchronized private fun read(kind: String, key: String): JSONObject? = try {
        val f = file(kind, key)
        if (!f.baseFile.exists() || f.baseFile.length() > maxEntry(kind)) null else {
            val o = JSONObject(f.readFully().toString(Charsets.UTF_8))
            o.takeIf { it.optInt("v") == 1 && it.optString("key") == key && clock() - it.optLong("at") in 0 until SPORTS_WEEK }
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
                if (i >= 384 || used > 32L * 1024 * 1024 || now - entry.lastModified() > SPORTS_WEEK) AtomicFile(entry).delete()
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

    fun readDirectory(key: String): Pair<Long, LeagueArtwork>? = try {
        read("clubs", key)?.let { o ->
            val rows = o.getJSONArray("rows"); check(rows.length() in 1..500)
            o.getLong("at") to LeagueArtwork((0 until rows.length()).map { side(rows.getJSONObject(it)) },
                SportsArtwork.httpsImage(string(o, "logo")))
        }
    } catch (_: Exception) { null }
    fun writeDirectory(key: String, at: Long, value: LeagueArtwork) {
        if (value.teams.size in 1..500) write("clubs", key, at, JSONArray(value.teams.map(::side)), value.logoUrl)
    }
}
