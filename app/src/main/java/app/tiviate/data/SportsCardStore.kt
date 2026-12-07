package app.tiviate.data

import android.util.AtomicFile
import app.tiviate.core.match.Seen
import app.tiviate.core.sports.GameState
import app.tiviate.core.sports.Leagues
import app.tiviate.data.db.ChannelEntity
import app.tiviate.data.db.ProgrammeEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException

/** Four bounded atomic materialized pages. No channel objects, playback URLs or credentials are serialized. */
internal class SportsCardStore(private val root: File, private val clock: () -> Long = System::currentTimeMillis) {
    private val dir = root.resolve("cards-v1")
    private val maxBytes = 8 * 1024 * 1024
    private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    private fun file(page: String): AtomicFile {
        require(page in setOf("TODAY", "YESTERDAY", "TOMORROW", "ARCHIVE"))
        return AtomicFile(dir.resolve(page.lowercase(java.util.Locale.ROOT) + ".json"))
    }
    private fun objects(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it) }
    private fun strings(a: JSONArray) = (0 until a.length()).map { a.getString(it) }
    private fun ref(c: ChannelEntity) = JSONObject().put("id", c.id).put("key", hash(c.stableKey))
    private fun channel(o: JSONObject, visible: Map<Long, ChannelEntity>) =
        visible[o.getLong("id")]?.takeIf { hash(it.stableKey) == o.getString("key") }
    private fun programme(p: ProgrammeEntity) = JSONObject().put("id", p.id).put("source", p.sourceId)
        .put("ref", p.epgRef).put("start", p.startMs).put("stop", p.stopMs).put("title", p.title)
        .put("subtitle", p.subtitle).put("category", p.category).put("generation", p.generation)
    private fun programme(o: JSONObject) = ProgrammeEntity(id = o.getLong("id"), sourceId = o.getLong("source"),
        epgRef = o.getString("ref"), startMs = o.getLong("start"), stopMs = o.getLong("stop"), title = o.getString("title"),
        subtitle = SportsGameJson.string(o, "subtitle"), category = SportsGameJson.string(o, "category"),
        generation = o.getInt("generation"))
    private fun tile(e: EventTile): JSONObject {
        val obj = JSONObject().put("key", e.key).put("section", e.section).put("sport", e.sport)
            .put("state", e.state.name).put("index", e.guideIndex).put("archive", e.archive).put("logo", e.leagueLogo)
        e.board?.let { b -> obj.put("board", JSONObject().put("game", SportsGameJson.game(b.game))
            .put("day", b.dayMs).put("followed", JSONArray(b.followed.toList()))
            .put("channels", JSONArray(b.channels.map { c -> JSONObject().put("channel", ref(c.channel))
                .put("seen", c.seen.name).put("programme", c.programme?.let(::programme)) }))) }
        e.guide?.let { g -> obj.put("guide", JSONObject().put("programme", programme(g.programme))
            .put("league", g.leagueId).put("channels", JSONArray(g.channels.map(::ref)))) }
        e.guideArt?.let { a -> obj.put("art", JSONObject().put("league", a.league)
            .put("first", SportsGameJson.side(a.first)).put("second", SportsGameJson.side(a.second))
            .put("previous", a.previousGameId)) }
        return obj
    }
    private fun tile(o: JSONObject, visible: Map<Long, ChannelEntity>): EventTile? {
        val b = o.optJSONObject("board")?.let { x ->
            val g = SportsGameJson.game(x.getJSONObject("game"))
            val l = Leagues.byId(g.league) ?: return null
            BoardGame(g, l, objects(x.getJSONArray("channels")).mapNotNull { c ->
                channel(c.getJSONObject("channel"), visible)?.let {
                    GameChannel(it, Seen.valueOf(c.getString("seen")), c.optJSONObject("programme")?.let(::programme))
                }
            }, strings(x.getJSONArray("followed")).toSet(), x.getLong("day"))
        }
        val g = o.optJSONObject("guide")?.let { x ->
            val channels = objects(x.getJSONArray("channels")).mapNotNull { channel(it, visible) }
            if (channels.isEmpty()) return null
            SportsGame(programme(x.getJSONObject("programme")), channels, SportsGameJson.string(x, "league"))
        }
        if (b == null && g == null) return null
        val art = o.optJSONObject("art")?.let { x -> GuideArtwork(x.getString("league"),
            SportsGameJson.side(x.getJSONObject("first")), SportsGameJson.side(x.getJSONObject("second")),
            SportsGameJson.string(x, "previous")) }
        return EventTile(o.getString("key"), o.getString("section"), o.getString("sport"),
            GameState.valueOf(o.getString("state")), b, g, o.getInt("index"), art,
            SportsArtwork.httpsImage(SportsGameJson.string(o, "logo")), o.getBoolean("archive"))
    }

    suspend fun read(scope: SportsCardsState, page: String,
        visible: suspend (List<Long>) -> Map<Long, ChannelEntity>): PreparedSportsPage? = try {
        val f = file(page)
        if (!f.baseFile.exists() || f.baseFile.length() > maxBytes) null else {
            val o = JSONObject(f.readFully().toString(Charsets.UTF_8))
            if (o.getInt("v") != 1 || o.getString("key") != hash(scope.key.toString()) ||
                o.getString("stamp") != scope.stamp || o.getString("date") != scope.date) null else {
                val ids = o.getJSONArray("channels")
                check(ids.length() <= 100_000)
                val allowed = visible((0 until ids.length()).map { ids.getLong(it) })
                val rows = o.getJSONArray("rows")
                check(rows.length() <= 12_000)
                val favorites = objects(o.getJSONArray("favorites")).map { x ->
                    FavoriteTile(FollowedTeam(x.getString("league"), x.getString("id"), x.getString("name")),
                        x.optJSONObject("side")?.let(SportsGameJson::side))
                }
                val now = clock()
                val age = now - o.optLong("writtenAt")
                val cards = objects(rows).mapNotNull { tile(it, allowed) }
                    .mapNotNull { it.visibleSources(allowed, now, scope.key.catchupGuess) }
                    .filter { e -> e.board == null || age in 0..120_000L ||
                        e.state == GameState.POST || (e.state == GameState.PRE && (!e.timeValid || e.startMs >= now)) }
                PreparedSportsPage(cards, favorites, o.optBoolean("pending"), o.optBoolean("failed"))
            }
        }
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { SportsDiagnostics.failure("cards", "restore", e); null }

    fun write(scope: SportsCardsState, page: String, data: PreparedSportsPage) {
        try {
            if (data.events.size > 12_000) return
            val obj = JSONObject().put("v", 1).put("key", hash(scope.key.toString()))
                .put("stamp", scope.stamp).put("date", scope.date).put("writtenAt", clock())
                .put("channels", JSONArray(data.events.flatMap { it.channels }.map { it.id }.distinct()))
                .put("rows", JSONArray(data.events.map(::tile)))
                .put("favorites", JSONArray(data.favorites.map { f -> JSONObject().put("league", f.team.league)
                    .put("id", f.team.teamId).put("name", f.team.name).put("side", f.side?.let(SportsGameJson::side)) }))
                .put("pending", data.pending).put("failed", data.failed)
            val bytes = obj.toString().toByteArray(Charsets.UTF_8)
            if (bytes.size > maxBytes) return
            dir.mkdirs()
            val f = file(page)
            val stream = f.startWrite()
            try { stream.write(bytes); f.finishWrite(stream) } catch (e: Exception) { f.failWrite(stream); throw e }
        } catch (e: Exception) { SportsDiagnostics.failure("cards", "save", e) }
    }
}
