package app.tiviate.data

import android.util.AtomicFile
import app.tiviate.core.sports.EspnCatalogue
import app.tiviate.core.sports.Leagues
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Refresh public league IDs, not thousands of ontology records. Offline seed remains available. */
internal class EspnDiscovery(private val http: OkHttpClient, private val clock: () -> Long, root: File?) {
    private val file = root?.let { AtomicFile(it.resolve("espn-catalogue.json")) }
    private val lock = Mutex()
    private val dates = HashMap<String, Long>()
    private val failures = HashMap<String, Long>()
    private val ids = LinkedHashSet<String>()
    private var loaded = false
    private val _revision = MutableStateFlow(0)
    val revision = _revision.asStateFlow()

    private fun register(values: Collection<String>) {
        ids.addAll(values.filter { EspnCatalogue.league(it) != null }.take((1000 - ids.size).coerceAtLeast(0)))
        if (Leagues.registerEspn(ids)) _revision.value++
    }

    private fun restore() {
        if (loaded) return
        loaded = true
        try {
            val f = file ?: return
            if (!f.baseFile.exists() || f.baseFile.length() > 256 * 1024) return
            val data = JSONObject(f.readFully().toString(Charsets.UTF_8))
            val rows = data.getJSONArray("ids"); check(rows.length() <= 1000)
            register((0 until rows.length()).map { rows.getString(it) })
            val times = data.getJSONObject("dates")
            for (sport in EspnCatalogue.sports) dates[sport] = times.optLong(sport)
        } catch (_: Exception) { /* corrupted catalogue: retain bundled seed */ }
    }

    private fun persist() {
        val f = file ?: return
        try {
            f.baseFile.parentFile?.mkdirs()
            val bytes = JSONObject().put("ids", JSONArray(ids.toList())).put("dates", JSONObject(dates))
                .toString().toByteArray(Charsets.UTF_8)
            check(bytes.size <= 256 * 1024)
            val out = f.startWrite()
            try { out.write(bytes); f.finishWrite(out) } catch (e: Exception) { f.failWrite(out); throw e }
        } catch (e: Exception) { SportsDiagnostics.failure("ESPN catalogue", "save", e) }
    }

    suspend fun refreshOne() = withContext(Dispatchers.IO) {
        lock.withLock {
            restore()
            val now = clock()
            val sport = EspnCatalogue.sports.sortedBy { dates[it] ?: 0L }.firstOrNull {
                now - (dates[it] ?: 0L) >= SPORTS_WEEK && now - (failures[it] ?: 0L) >= 15 * 60_000L
            } ?: return@withLock
            try {
                val url = "${SportsEndpoints.espnCore.trimEnd('/')}/$sport/leagues?limit=500"
                val list = http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    check(r.isSuccessful) { "HTTP ${r.code}" }
                    val src = r.body.source()
                    check(!src.request(512L * 1024 + 1)) { "ESPN catalogue too large" }
                    parse(src.readUtf8(), sport)
                }
                register(list)
                dates[sport] = now
                failures.remove(sport)
                persist()
                SportsDiagnostics.info("ESPN catalogue $sport ids=${list.size} total=${Leagues.ALL.size}")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failures[sport] = now; SportsDiagnostics.failure("ESPN catalogue", sport, e) }
        }
    }

    companion object {
        private val path = Regex("""^/v2/sports/([a-z-]+)/leagues/([a-z0-9._-]+)$""")
        fun parse(body: String, sport: String): List<String> {
            val root = JSONObject(body)
            val rows = root.getJSONArray("items")
            check(root.getInt("count") == rows.length() && root.getInt("pageCount") <= 1 && rows.length() <= 500)
            return (0 until rows.length()).map { i ->
                val uri = java.net.URI(rows.getJSONObject(i).getString("\$ref"))
                check(uri.host == "sports.core.api.espn.com" && uri.userInfo == null && uri.scheme in setOf("http", "https"))
                val parts = checkNotNull(path.matchEntire(uri.path))
                check(parts.groupValues[1] == sport)
                val id = "$sport/${parts.groupValues[2]}"
                check(EspnCatalogue.league(id) != null)
                id
            }.distinct()
        }
    }
}
