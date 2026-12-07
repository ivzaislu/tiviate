package app.tiviate.data

import app.tiviate.core.sports.Game
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Side
import org.json.JSONArray
import org.json.JSONObject

/** Shared normalized public sporting metadata codec. */
internal object SportsGameJson {
    fun string(o: JSONObject, key: String): String? =
        if (o.isNull(key)) null else o.optString(key).takeIf { it.isNotBlank() }
    fun strings(a: JSONArray): List<String> = (0 until a.length()).map { a.getString(it) }
    fun side(s: Side): JSONObject = JSONObject().put("id", s.id).put("name", s.name).put("short", s.short)
        .put("names", JSONArray(s.names)).put("score", s.score).put("winner", s.winner).put("logo", s.logoUrl)
    fun side(o: JSONObject): Side = Side(string(o, "id"), o.getString("name"), o.getString("short"),
        strings(o.getJSONArray("names")), string(o, "score"), o.optBoolean("winner"), SportsArtwork.httpsImage(string(o, "logo")))
    fun game(g: Game): JSONObject = JSONObject().put("id", g.id).put("league", g.league)
        .put("start", g.startMs).put("end", g.endMs).put("allDay", g.allDay).put("state", g.state.name)
        .put("status", g.status).put("title", g.title).put("home", g.home?.let(::side)).put("away", g.away?.let(::side))
        .put("networks", JSONArray(g.networks)).put("timeValid", g.timeValid)
    fun game(o: JSONObject): Game = Game(o.getString("id"), o.getString("league"), o.getLong("start"),
        o.optLong("end", -1).takeIf { it >= 0 }, o.getBoolean("allDay"), GameState.valueOf(o.getString("state")),
        string(o, "status"), o.getString("title"), o.optJSONObject("home")?.let(::side), o.optJSONObject("away")?.let(::side),
        strings(o.getJSONArray("networks")), o.optBoolean("timeValid", true))
}
