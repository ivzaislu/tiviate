package app.tiviate.data

import app.tiviate.core.sports.Game
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Leagues
import app.tiviate.core.sports.Side
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Experimental metadata-only adapter for the KHL mobile service. No account, device IDs,
 * video links, betting data or playlist data are sent or consumed. The public-facing
 * service is not a documented third-party contract; keep opt-in and fail closed.
 * Date keys use the same Eastern-day buckets as SportsScores so local day tabs still work.
 */
internal class KhlScores(private val http: OkHttpClient) {
    private data class Stage(val endpoint: String, val id: Long, val atMs: Long)
    private var cachedStage: Stage? = null

    @Synchronized
    private fun stage(endpoint: String, now: Long): Long {
        cachedStage?.takeIf { it.endpoint == endpoint && now >= it.atMs && now - it.atMs < 6 * 3_600_000L }?.let { return it.id }
        val body = JSONObject(get("$endpoint/data.json", listOf("locale" to "ru")))
        val id = body.optLong("current_stage_id", -1)
        check(id > 0) { "KHL current stage unavailable" }
        cachedStage = Stage(endpoint, id, now)
        SportsDiagnostics.info("KHL stage=$id")
        return id
    }

    /** Current stage club metadata, independent of the dates of games shown in a TV guide. */
    fun teams(now: Long): List<Side> {
        val endpoint = SportsEndpoints.khl.trimEnd('/')
        val stageId = stage(endpoint, now)
        val rows = JSONArray(get("$endpoint/teams_v2.json", listOf("locale" to "ru", "stage_id" to stageId.toString())))
        check(rows.length() in 1..100) { "Unexpected KHL team directory" }
        return (0 until rows.length()).mapNotNull { i ->
            val t = rows.optJSONObject(i)?.optJSONObject("team") ?: return@mapNotNull null
            teamSide(t, null, false)
        }.distinctBy { it.id }.also { check(it.isNotEmpty()) }
    }

    fun fetch(date: String, now: Long): List<Game> {
        val format = SimpleDateFormat("yyyyMMdd", Locale.US).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("America/New_York")
        }
        check(date.length == 8 && date.all(Char::isDigit)) { "Invalid KHL day" }
        val from = checkNotNull(format.parse(date)).time
        val to = Calendar.getInstance(format.timeZone).apply {
            timeInMillis = from
            add(Calendar.DAY_OF_MONTH, 1)
        }.timeInMillis
        val endpoint = SportsEndpoints.khl.trimEnd('/')
        val stageId = stage(endpoint, now)
        val out = LinkedHashMap<String, Game>()
        // 16 rows per page. Never fetch the whole season or silently accept a repeated/incomplete page.
        val seen = HashSet<Long>()
        for (page in 1..4) {
            val rows = JSONArray(get("$endpoint/events_v2.json", listOf(
                "locale" to "ru",
                "stage_id" to stageId.toString(),
                "q[start_at_gt_time_from_unixtime]" to (from / 1000 - 1).toString(),
                "q[start_at_lt_time_from_unixtime]" to (to / 1000).toString(),
                "order_direction" to "asc",
                "page" to page.toString(),
            )))
            check(rows.length() <= 16) { "Unexpected KHL page size" }
            val types = (0 until rows.length()).map { rows.optJSONObject(it)?.optJSONObject("event")?.optInt("type_id", -1) ?: -1 }
                .groupingBy { it }.eachCount().toSortedMap()
            SportsDiagnostics.info("KHL day=$date stage=$stageId from=${from / 1000 - 1} to=${to / 1000} page=$page rows=${rows.length()} types=$types")
            for (i in 0 until rows.length()) {
                val event = rows.getJSONObject(i).getJSONObject("event")
                val id = event.getLong("id")
                check(id > 0 && seen.add(id)) { "Repeated KHL event" }
                if (event.optInt("type_id", -1) != 24) continue
                val start = event.getLong("start_at")
                check(start in from until to && event.optLong("stage_id", -1) == stageId) { "KHL returned another day or stage" }
                val game = parseGame(event, start)
                check(out.put(game.id, game) == null) { "Duplicate KHL game" }
            }
            if (rows.length() < 16) return out.values.toList()
        }
        error("KHL day exceeds bounded paging limit")
    }

    private fun get(path: String, query: List<Pair<String, String>>): String {
        val url = path.toHttpUrl().newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        return try {
            http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                SportsDiagnostics.info("KHL ${url.encodedPath.substringAfterLast('/')} HTTP ${r.code}")
                check(r.isSuccessful) { "KHL HTTP ${r.code}" }
                val source = r.body.source()
                check(!source.request(2L * 1024 * 1024 + 1)) { "KHL answer too large" }
                source.readUtf8()
            }
        } catch (e: javax.net.ssl.SSLException) {
            // Fixed operation names, no endpoint/query or exception body.
            val operation = when (url.encodedPath.substringAfterLast('/')) {
                "data.json" -> "stage"
                "teams_v2.json" -> "teams"
                "events_v2.json" -> "events"
                else -> "request"
            }
            SportsDiagnostics.failure("KHL TLS", operation, e)
            throw e
        }
    }

    companion object {
        internal fun teamSide(team: JSONObject, score: String?, winner: Boolean): Side {
            val name = team.getString("name").trim()
            check(name.isNotEmpty()) { "Missing KHL team name" }
            val clubId = team.optLong("khl_id", -1).takeIf { it > 0 }
            val id = clubId?.let { "khl:club:$it" } ?: team.getLong("id").let { "khl:team:$it" }
            val city = team.optString("location").takeIf { it.isNotBlank() && it != "null" }
            val qualified = if (name.equals("Динамо", true) && city != null) "$name $city" else name
            val names = listOfNotNull(qualified, city?.takeIf { !qualified.contains(it, true) }?.let { "$qualified $it" }).distinct()
            return Side(id, qualified, qualified, names, score, winner, SportsArtwork.httpsImage(team.optString("image")))
        }

        internal fun parseGame(event: JSONObject, start: Long): Game {
            val gameId = event.optLong("khl_id", -1).takeIf { it > 0 } ?: event.getLong("id")
            val state = when (event.getString("game_state_key")) {
                "not_yet_started" -> GameState.PRE
                "in_progress" -> GameState.LIVE
                "finished" -> GameState.POST
                else -> error("Unknown KHL game state")
            }
            val score = Regex("""(\d+)\s*:\s*(\d+)""").matchEntire(event.optString("score").trim())
                ?.groupValues?.drop(1)?.takeIf { state != GameState.PRE }
            val homeScore = score?.get(0)
            val awayScore = score?.get(1)
            fun side(team: JSONObject, value: String?, opponent: String?): Side {
                val a = value?.toIntOrNull()
                val b = opponent?.toIntOrNull()
                return teamSide(team, value, state == GameState.POST && a != null && b != null && a > b)
            }
            val home = side(event.getJSONObject("team_a"), homeScore, awayScore)
            val away = side(event.getJSONObject("team_b"), awayScore, homeScore)
            val status = when (state) {
                GameState.PRE -> null
                GameState.LIVE -> null
                GameState.POST -> "Final"
            }
            return Game("khl:$gameId", Leagues.KHL, start, event.optLong("end_at", -1).takeIf { it > start },
                false, state, status, "${home.name} — ${away.name}", home, away, emptyList())
        }
    }
}
