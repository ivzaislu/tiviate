package app.tiviate.data.vportal

import app.tiviate.data.sync.SyncException
import app.tiviate.data.catalog.VodCatalogSource
import app.tiviate.data.catalog.VodCatalogCursor
import app.tiviate.data.catalog.VodCatalogEntry
import app.tiviate.data.catalog.VodCatalogKind
import app.tiviate.data.catalog.VodCatalogPage
import java.io.IOException
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * VPortal JSON protocol, adapted from the owner's LunaTV Java VPortalClient.
 * A catalogue is a queue of routes, not an Xtream or Stalker page number.
 * Never persist a resolved video URL or include the cabinet key in a locator.
 */
internal class VPortalClient(private val connection: VPortalLink, http: OkHttpClient) : VodCatalogSource {
    private val http = http.newBuilder().followRedirects(false).followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS).build()

    enum class Kind { MOVIE, SERIES, EPISODE }
    class Item(val id: String, val title: String, val category: String?, val poster: String?,
               val plot: String?, val metadata: Map<String, String>, val kind: Kind,
               val locator: String, val season: Int = 0, val episode: Int = 0,
               val aliases: Set<String> = emptySet()) {
        override fun toString() = "VPortalItem(redacted)"
    }
    private class Task(val route: JSONObject, val category: String, val path: String, val depth: Int,
                       val season: Int = 0, val meta: Map<String, String> = emptyMap())
    internal class Failure(val retryable: Boolean, val retryAfter: Long = 0L, message: String, val stopScan: Boolean = false, val status: Int? = null) : IOException(message)

    private fun invalid(): Nothing = throw SyncException("VPortal returned an invalid or incomplete catalogue")
    private fun checkedRoute(route: JSONObject): JSONObject {
        // Routing fields originate from the provider. Credentials are only supplied by transport.
        fun check(value: Any?, depth: Int) {
            if (depth > 32) invalid()
            when (value) {
                is JSONObject -> for (k in value.keys()) {
                    if (k.equals("key", true) || k.equals("app", true)) invalid()
                    check(value.opt(k), depth + 1)
                }
                is JSONArray -> for (i in 0 until value.length()) check(value.opt(i), depth + 1)
            }
        }
        check(route, 0)
        if (route.toString().length > 32_768) invalid()
        return JSONObject(route.toString())
    }

    private fun request(route: JSONObject): JSONObject {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val body = checkedRoute(route).put("app", "LunaTV").put("key", connection.key)
        val req = Request.Builder().url(connection.endpoint)
            .header("User-Agent", "LunaTV").header("Accept", "application/json")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        val call = http.newCall(req)
        // The JVM interruptible wrapper can interrupt a blocked reader; also cancel OkHttp promptly.
        val owner = Thread.currentThread()
        val watcher = CANCEL.scheduleAtFixedRate({ if (owner.isInterrupted) call.cancel() }, 100, 100, TimeUnit.MILLISECONDS)
        try {
            call.execute().use { response ->
                val code = response.code
                if (code == 401 || code == 403) throw Failure(false, message = "VPortal access denied", stopScan = true, status = code)
                if (!response.isSuccessful) {
                    val retry = code == 408 || code == 429 || code in 500..599
                    val after = response.header("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(0, 86400)?.times(1000) ?: 0L
                    throw Failure(retry && after <= 60_000, after, "VPortal HTTP $code", stopScan = code in 300..399 || (code == 429 && after > 60_000), status = code)
                }
                val reader = response.body.charStream()
                val out = StringBuilder()
                val chars = CharArray(8192)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val n = reader.read(chars)
                    if (n < 0) break
                    if (out.length + n > 8 * 1024 * 1024) throw Failure(false, message = "VPortal response too large")
                    out.append(chars, 0, n)
                }
                val data = try { JSONObject(out.toString()) }
                catch (_: org.json.JSONException) { throw Failure(true, message = "VPortal invalid JSON response") }
                if (data.optString("type") == "error") throw Failure(false, message = "VPortal rejected the request", stopScan = true)
                return data
            }
        } catch (e: Failure) { throw e }
        catch (e: InterruptedException) { throw e }
        catch (_: IOException) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            throw Failure(true, message = "VPortal network error")
        } finally { watcher.cancel(false) }
    }
    private suspend fun read(route: JSONObject): JSONObject {
        for (i in 0..2) {
            currentCoroutineContext().ensureActive()
            try { return runInterruptible(Dispatchers.IO) { request(route) } }
            catch (e: CancellationException) { throw e }
            catch (e: Failure) {
                if (!e.retryable || i == 2) throw e
                delay(maxOf(if (i == 0) 500L else 1500L, e.retryAfter))
            }
        }
        error("unreachable")
    }

    suspend fun validateAccess() {
        val root = read(JSONObject())
        if (root.optString("type") != "videoportal" || root.optJSONArray("items") == null || root.optBoolean("truncated")) invalid()
    }

    /**
     * Manual capability probe. No retries, catalogue writes, playback requests or raw response logs.
     * Report only allowlisted field names, booleans and numeric counts; never titles/routes/URLs.
     */
    suspend fun diagnose(): List<String> {
        val report = mutableListOf<String>()
        var attempts = 0
        var sampleTitle: String? = null
        var stopped = false
        val countFields = listOf("total", "total_items", "count", "movies_count", "series_count",
            "movie_count", "film_count", "total_movies", "total_series", "total_count", "max_page_items")
        val routeFields = listOf("cmd", "id", "fid", "category", "genre", "type", "sort", "sortby",
            "order", "year", "offset", "page", "cursor", "limit", "query", "filter", "updated", "since")
        val types = listOf("videoportal", "category", "multistream", "stream", "next", "search", "filter")
        fun counts(obj: JSONObject): String = countFields.mapNotNull { name ->
            obj.opt(name)?.toString()?.toLongOrNull()?.takeIf { it >= 0 }?.let { "$name=$it" }
        }.joinToString(",").ifEmpty { "none" }
        fun flag(obj: JSONObject, field: String): String = (obj.opt(field) as? Boolean)?.toString() ?: "absent"
        fun keys(obj: JSONObject?): String = routeFields.filter { obj?.has(it) == true }.joinToString(",").ifEmpty { "none" }
        fun rows(data: JSONObject): List<JSONObject> {
            val a = data.optJSONArray("items") ?: return emptyList()
            return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
        }
        suspend fun probe(label: String, route: JSONObject, query: String? = null): JSONObject? {
            if (stopped || attempts >= 7) return null
            currentCoroutineContext().ensureActive()
            attempts++
            val data = try {
                runInterruptible(Dispatchers.IO) { request(checkedRoute(route).put("limit", 10)) }
            } catch (e: CancellationException) { throw e }
            catch (e: Failure) {
                val status = e.status?.let { "http=$it" } ?: "no-http-status"
                report += "$label failed $status retryable=${e.retryable} stop=${e.stopScan}"
                if (e.stopScan || e.status == 429 || e.retryable) stopped = true
                return null
            } catch (_: Exception) {
                report += "$label failed invalid-or-network-response"
                stopped = true
                return null
            }
            val items = rows(data)
            val controls = data.optJSONObject("controls")
            val filters = controls?.optJSONArray("filters")
            val type = data.optString("type").takeIf { it in types } ?: "other"
            val tally = types.joinToString(",") { kind -> "$kind=${items.count { it.optString("type") == kind }}" }
            val unknown = items.count { it.optString("type") !in types }
            val nextRow = items.firstOrNull { it.optString("type") == "next" }
            report += "$label type=$type items=${data.optJSONArray("items")?.length() ?: -1} $tally other=$unknown counts=${counts(data)} controlsCounts=${controls?.let { counts(it) } ?: "none"}"
            report += "$label flags has_more=${flag(data, "has_more")} hasMore=${flag(data, "hasMore")} truncated=${flag(data, "truncated")} search=${controls?.let { flag(it, "search") } ?: "absent"} filters=${filters?.length() ?: 0} nextFields=${keys(nextRow?.optJSONObject("request"))}"
            val filterRoutes = if (filters == null) emptyList() else (0 until filters.length()).flatMap { i ->
                val options = filters.optJSONObject(i)?.optJSONArray("items")
                if (options == null) emptyList() else (0 until options.length()).mapNotNull { n -> options.optJSONObject(n)?.optJSONObject("request") }
            }
            val fields = routeFields.filter { field -> filterRoutes.any { it.has(field) } }
            report += "$label filterFields=${fields.joinToString(",").ifEmpty { "none" }} categoryFields=${routeFields.filter { field -> items.any { it.optString("type") == "category" && it.optJSONObject("request")?.has(field) == true } }.joinToString(",").ifEmpty { "none" }}"
            if (query != null) {
                val matches = items.count { it.optString("title").contains(query, ignoreCase = true) }
                report += "$label titleMatches=$matches"
            } else if (sampleTitle == null) {
                sampleTitle = items.firstNotNullOfOrNull { item ->
                    if (item.optString("type") in setOf("stream", "multistream"))
                        item.optString("title").trim().takeIf { it.length in 3..120 && !it.contains(connection.key) && !it.contains("://") }
                    else null
                }
            }
            return data
        }
        val completed = kotlinx.coroutines.withTimeoutOrNull(45_000L) {
            val root = probe("root", JSONObject()) ?: return@withTimeoutOrNull true
            if (root.optString("type") != "videoportal" || root.optJSONArray("items") == null || root.optBoolean("truncated")) {
                report += "root not a complete portal response"
                return@withTimeoutOrNull true
            }
            val categories = rows(root).filter { it.optString("type") == "category" }.take(3)
            var checkedNext = false
            for ((i, category) in categories.withIndex()) {
                val route = category.optJSONObject("request") ?: continue
                report += "category${i + 1} advertisedCounts=${counts(category)} routeFields=${keys(route)}"
                val page = probe("category${i + 1}", route) ?: continue
                val nextRow = rows(page).firstOrNull { it.optString("type") == "next" }
                if (!checkedNext && nextRow != null) {
                    checkedNext = true
                    val supplied = nextRow.optJSONObject("request")
                    if (supplied != null) {
                        val current = checkedRoute(route).put("limit", 10)
                        val following = try { next(current, supplied, rows(page).count { it.optString("type") !in setOf("next", "search", "filter") }) }
                            catch (_: Exception) { null }
                        if (following != null) probe("categoryNext", following)
                        else report += "categoryNext invalid continuation"
                    }
                }
            }
            val query = sampleTitle ?: "Matrix"
            probe("searchPositive", JSONObject().put("cmd", "search").put("query", query), query)
            val negative = "tiviate-probe-no-match-93f1c8"
            probe("searchNegative", JSONObject().put("cmd", "search").put("query", negative), negative)
            true
        }
        report += "finished attempts=$attempts timedOut=${completed == null} stopped=$stopped"
        return report
    }


    /**
     * Second-stage sample: all advertised root categories within a fixed budget, independent
     * movie/series search, and overlap checks. A sample is not a full catalogue or proof of
     * uniqueness. Only fixed labels, counts and booleans leave this method.
     */
    suspend fun diagnoseExtended(): List<String> {
        val report = mutableListOf<String>()
        val maxRequests = 32
        var attempts = 0
        var stopped = false
        var movieTitle: String? = null
        var seriesTitle: String? = null
        data class Sample(val label: String, val ids: Set<String>, val titles: Set<String>, val playable: Int)
        val samples = mutableListOf<Sample>()
        val countFields = listOf("count", "total", "total_items", "total_count", "movies_count", "series_count",
            "total_movies", "total_series", "movie_count", "film_count")
        val itemTypes = listOf("category", "stream", "multistream", "next", "search", "filter", "channel", "live", "tv", "iptv")
        fun rows(data: JSONObject): List<JSONObject> {
            val a = data.optJSONArray("items") ?: return emptyList()
            return (0 until minOf(a.length(), 300)).mapNotNull { a.optJSONObject(it) }
        }
        fun counts(obj: JSONObject): String = countFields.mapNotNull { k ->
            obj.opt(k)?.toString()?.toLongOrNull()?.takeIf { it >= 0 }?.let { "$k=$it" }
        }.joinToString(",").ifEmpty { "none" }
        fun titleHint(title: String): String {
            val t = title.lowercase(java.util.Locale.ROOT)
            val movie = listOf("film", "movie", "фильм", "кино").any { t.contains(it) }
            val series = listOf("series", "serial", "сериал", "tv show").any { t.contains(it) }
            val all = listOf("all ", "все ", "весь ", "alle ").any { t.contains(it) }
            val live = listOf("live tv", "tv channel", "телеканал", "каналы", "iptv", "fernsehen").any { t.contains(it) }
            return when {
                live -> "live-hint"
                movie && series -> "mixed-hint"
                movie -> if (all) "all-movies-hint" else "movies-hint"
                series -> if (all) "all-series-hint" else "series-hint"
                else -> "other"
            }
        }
        fun sample(label: String, data: JSONObject): Sample {
            val media = rows(data).filter { it.optString("type") in setOf("stream", "multistream", "channel", "live", "tv", "iptv") }
            val ids = media.mapNotNull { item ->
                val request = item.optJSONObject("request")
                val id = text(item, "fid") ?: text(request ?: JSONObject(), "fid")
                    ?: text(item, "id") ?: text(request ?: JSONObject(), "id")
                id?.let { digest(item.optString("type") + ":" + it) }
            }.toSet()
            val titles = media.mapNotNull { item ->
                text(item, "title")?.let { digest(item.optString("type") + ":" + it.lowercase(java.util.Locale.ROOT)) }
            }.toSet()
            return Sample(label, ids, titles, media.size)
        }
        fun compare(label: String, first: Sample, second: Sample) {
            report += "$label firstPlayable=${first.playable} secondPlayable=${second.playable} firstIds=${first.ids.size} secondIds=${second.ids.size} sharedIds=${first.ids.intersect(second.ids).size} sharedTitles=${first.titles.intersect(second.titles).size} sameIdSet=${first.ids.isNotEmpty() && first.ids == second.ids} sameTitleSet=${first.titles.isNotEmpty() && first.titles == second.titles}"
        }
        suspend fun probe(label: String, route: JSONObject, limit: Int = 10, query: String? = null): JSONObject? {
            if (stopped || attempts >= maxRequests) return null
            currentCoroutineContext().ensureActive()
            attempts++
            val data = try {
                runInterruptible(Dispatchers.IO) { request(checkedRoute(route).put("limit", limit)) }
            } catch (e: CancellationException) { throw e }
            catch (e: Failure) {
                report += "$label failed http=${e.status ?: -1} retryable=${e.retryable} stop=${e.stopScan}"
                if (e.stopScan || e.status == 429 || e.retryable) stopped = true
                return null
            } catch (_: Exception) {
                report += "$label failed invalid-or-network-response"
                stopped = true
                return null
            }
            val items = rows(data)
            val rawSize = data.optJSONArray("items")?.length() ?: -1
            val type = data.optString("type").takeIf { it in listOf("videoportal", "category", "multistream") } ?: "other"
            val tally = itemTypes.joinToString(",") { kind -> "$kind=${items.count { it.optString("type") == kind }}" }
            val counts = counts(data)
            val nextCount = items.count { it.optString("type") == "next" }
            report += "$label type=$type items=$rawSize sampled=${items.size} $tally counts=$counts nextCount=$nextCount truncated=${data.optBoolean("truncated")} liveHints=${items.count { titleHint(it.optString("title")) == "live-hint" || it.optBoolean("live") || it.optBoolean("is_live") }}"
            if (type == "other" || rawSize < 0 || data.optBoolean("truncated") || rawSize > 300) {
                report += "$label unusable-or-oversized-sample"
                return null
            }
            if (query != null) {
                report += "$label titleMatches=${items.count { it.optString("title").contains(query, ignoreCase = true) }} seriesMatches=${items.count { it.optString("type") == "multistream" && it.optString("title").contains(query, ignoreCase = true) }}"
            } else {
                fun find(kind: String): String? = items.firstNotNullOfOrNull { item ->
                    if (item.optString("type") == kind) item.optString("title").trim().takeIf {
                        it.length in 3..120 && !it.contains(connection.key) && !it.contains("://")
                    } else null
                }
                if (movieTitle == null) movieTitle = find("stream")
                if (seriesTitle == null) seriesTitle = find("multistream")
            }
            return data
        }
        suspend fun continuation(label: String, route: JSONObject, data: JSONObject, limit: Int = 10, query: String? = null): JSONObject? {
            val items = rows(data)
            val links = items.filter { it.optString("type") == "next" }
            if (links.isEmpty()) { report += "$label no-continuation"; return null }
            if (links.size != 1) { report += "$label invalid-continuation"; return null }
            val supplied = links.single().optJSONObject("request") ?: JSONObject()
            val following = try {
                next(checkedRoute(route).put("limit", limit), supplied,
                    items.count { it.optString("type") !in setOf("next", "filter", "search") })
            } catch (_: Exception) { report += "$label invalid-continuation"; return null }
            val page = probe(label, following, limit, query) ?: return null
            compare("$label overlap", sample("first", data), sample("next", page))
            return page
        }
        val completed = kotlinx.coroutines.withTimeoutOrNull(90_000L) {
            val root = probe("root", JSONObject(), 100) ?: return@withTimeoutOrNull true
            if (root.optString("type") != "videoportal") return@withTimeoutOrNull true
            val categories = rows(root).filter { it.optString("type") == "category" }
            val rootHasNext = rows(root).any { it.optString("type") == "next" }
            report += "root categories=${categories.size} rootHasNext=$rootHasNext categoryBudget=20"
            val controls = root.optJSONObject("controls")
            val filters = controls?.optJSONArray("filters")
            val allowed = listOf("genre", "filter", "sort", "sortby", "order", "year", "type", "category")
            for (i in 0 until minOf(filters?.length() ?: 0, 20)) {
                val filter = filters?.optJSONObject(i) ?: continue
                val options = filter.optJSONArray("items")
                val keys = allowed.filter { field -> (0 until minOf(options?.length() ?: 0, 100)).any { n ->
                    options?.optJSONObject(n)?.optJSONObject("request")?.has(field) == true
                } }
                report += "root filter${i + 1} options=${options?.length() ?: 0} fields=${keys.joinToString(",").ifEmpty { "none" }}"
            }
            var movieNext = false
            var seriesNext = false
            for ((i, category) in categories.take(20).withIndex()) {
                if (stopped) break
                val label = "category${i + 1}"
                report += "$label titleHint=${titleHint(category.optString("title"))} advertisedCounts=${counts(category)}"
                val route = category.optJSONObject("request") ?: continue
                val page = probe(label, route) ?: continue
                val current = sample(label, page)
                // Report every observed intersection, not the unobserved remainder of a category.
                for (other in samples) {
                    if (current.ids.intersect(other.ids).isNotEmpty() || current.titles.intersect(other.titles).isNotEmpty())
                        compare("$label vs ${other.label}", other, current)
                }
                samples += current
                val items = rows(page)
                val hasNext = items.any { it.optString("type") == "next" }
                if (hasNext && !movieNext && items.any { it.optString("type") == "stream" }) {
                    movieNext = true
                    continuation("movieNext", route, page)
                }
                if (hasNext && !seriesNext && items.any { it.optString("type") == "multistream" }) {
                    seriesNext = true
                    continuation("seriesNext", route, page)
                }
            }
            report += "categorySamples=${samples.size} advertised=${categories.size} rootHasNext=$rootHasNext"
            suspend fun search(label: String, query: String, paged: Boolean = false) {
                val route = JSONObject().put("cmd", "search").put("query", query)
                val page = probe(label, route, if (paged) 2 else 10, query) ?: return
                if (paged) continuation("${label}Next", route, page, 2, query)
            }
            movieTitle?.let { search("searchMovie", it) } ?: run { report += "searchMovie no-sample" }
            seriesTitle?.let { search("searchSeries", it) } ?: run { report += "searchSeries no-sample" }
            val broad = listOfNotNull(movieTitle, seriesTitle).flatMap { title ->
                Regex("[\\p{L}]{3,}").findAll(title).map { it.value }.toList()
            }.firstOrNull { !it.contains(connection.key) }
            if (broad != null) search("searchBroad", broad, true) else report += "searchBroad no-sample"
            true
        }
        report += "extended finished attempts=$attempts timedOut=${completed == null} stopped=$stopped budgetReached=${attempts >= maxRequests}"
        return report
    }

    private fun canonical(value: Any?, depth: Int = 0): String {
        if (depth > 32) invalid()
        return when (value) {
            is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
                JSONObject.quote(it) + ":" + canonical(value.get(it), depth + 1)
            }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it), depth + 1) }
            null, JSONObject.NULL -> "null"
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }
    }
    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun text(row: JSONObject, key: String): String? =
        row.opt(key)?.takeUnless { it == JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    private fun route(row: JSONObject): JSONObject = row.optJSONObject("request")?.takeIf { it.length() > 0 }?.let(::checkedRoute) ?: invalid()
    private fun identity(row: JSONObject, category: String): String {
        val id = text(row, "id") ?: text(row, "fid")
        return digest(category + "/" + (id?.let { "id:$it" } ?: row.optJSONObject("request")?.let { canonical(it) } ?: text(row, "title") ?: invalid()))
    }
    private fun normalize(route: JSONObject): JSONObject {
        val out = checkedRoute(route)
        val value = text(out, "limit")
        val n = value?.toLongOrNull()
        if (value != null && (n == null || n < -1)) invalid()
        if (n == null || n <= 0 || n > 300) out.put("limit", 300)
        return out
    }
    private fun next(current: JSONObject, supplied: JSONObject, count: Int): JSONObject {
        if (count <= 0) invalid()
        val out = checkedRoute(current)
        val fields = checkedRoute(supplied)
        for (k in fields.keys()) {
            if (k !in setOf("offset", "limit", "page", "cursor") && current.has(k) &&
                canonical(current.get(k)) != canonical(fields.get(k))) invalid()
            out.put(k, fields.get(k))
        }
        for (k in listOf("offset", "page")) if (fields.has(k)) {
            val n = text(fields, k)?.toLongOrNull() ?: invalid()
            if (n <= current.optLong(k, 0) || n > 999_999_999L) invalid()
        }
        if (fields.has("cursor")) {
            val cursor = text(fields, "cursor") ?: invalid()
            if (cursor == text(current, "cursor")) invalid()
        } else if (!fields.has("offset") && !fields.has("page")) out.put("offset", current.optLong("offset", 0) + count)
        return out
    }
    private fun metadata(row: JSONObject, parent: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap(parent)
        for (k in listOf("year", "duration", "agelimit", "country", "genre", "rating", "director", "actors", "fhd", "4k", "hdr")) {
            val v = row.opt(k)
            if (v is String || v is Number || v is Boolean) text(row, k)?.let { out[k] = it.take(1000) }
        }
        return out
    }
    private fun positive(row: JSONObject, vararg fields: String): Int? =
        fields.firstNotNullOfOrNull { text(row, it)?.toIntOrNull()?.takeIf { n -> n > 0 } }
    private fun season(row: JSONObject, title: String, fallback: Int): Int =
        positive(row, "season", "season_number") ?: SEASON.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: fallback
    private fun episode(row: JSONObject, title: String, fallback: Int): Int =
        positive(row, "episode", "episode_number") ?: EPISODE.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: fallback
    private fun safeUrl(value: String?): String? = value?.toHttpUrlOrNull()?.takeIf {
        it.username.isEmpty() && it.password.isEmpty()
    }?.toString()
    private fun poster(row: JSONObject, page: JSONObject): String? {
        val value = listOf("img","imglr","image","poster","icon").firstNotNullOfOrNull { text(row, it) }
            ?: text(page, "img") ?: text(page, "imglr")
        return value?.let { connection.endpoint.toHttpUrlOrNull()?.resolve(it)?.toString() }?.let(::safeUrl)
    }

    private val cursorOwner = Any()

    internal fun owns(entry: VodCatalogEntry.Title): Boolean = entry.owner === cursorOwner

    override suspend fun root(): VodCatalogPage = browse(
        VodCatalogCursor(cursorOwner, JSONObject().put("limit", 100).toString(), "", null), root = true
    )

    override suspend fun page(cursor: VodCatalogCursor): VodCatalogPage {
        require(cursor.owner === cursorOwner) { "Catalogue cursor belongs to another source" }
        return browse(cursor)
    }

    override suspend fun search(query: String): VodCatalogPage {
        val q = query.trim()
        require(q.isNotEmpty() && q.length <= 256) { "Invalid catalogue search" }
        return browse(VodCatalogCursor(cursorOwner,
            JSONObject().put("cmd", "search").put("query", q).put("limit", 100).toString(),
            null, null, search = true))
    }

    /** Single response only. No child traversal, database mutations or playback resolution. */
    private suspend fun browse(cursor: VodCatalogCursor, root: Boolean = false): VodCatalogPage {
        try {
            val request = normalize(JSONObject(cursor.route))
            val data = read(request)
            if (root && data.optString("type") != "videoportal") invalid()
            if (data.optString("type") !in setOf("videoportal", "category", "multistream") ||
                data.optBoolean("truncated")) invalid()
            val items = data.optJSONArray("items") ?: invalid()
            // Search may ignore limit (observed on a live provider). Fail explicitly, not silently truncate.
            if (items.length() > 5_000) throw SyncException("VPortal page too large; narrow the search")
            val entries = ArrayList<VodCatalogEntry>()
            val pageMeta = metadata(data, cursor.inheritedMetadata)
            var supplied: JSONObject? = null
            var mediaRows = 0
            for (i in 0 until items.length()) {
                val row = items.optJSONObject(i) ?: invalid()
                val type = row.optString("type")
                if (type in setOf("search", "filter")) continue
                if (type == "next") {
                    if (supplied != null) invalid()
                    supplied = checkedRoute(row.optJSONObject("request") ?: invalid())
                    continue
                }
                mediaRows++
                val title = text(row, "title") ?: invalid()
                val id = identity(row, cursor.categoryKey.orEmpty())
                if (type == "category") {
                    val child = route(row).put("limit", 50)
                    val path = cursor.categoryPath?.let { "$it / $title" } ?: title
                    entries += VodCatalogEntry.Category(title, id,
                        VodCatalogCursor(cursorOwner, child.toString(), id, path, cursor.search, metadata(row, pageMeta)),
                        reportedCount(row))
                } else if (type == "stream" || type == "multistream") {
                    val series = type == "multistream"
                    val locator = if (series) route(row).toString()
                    else if (row.optJSONObject("request") != null) JSONObject().put("request", route(row)).toString()
                    else {
                        if (safeUrl(text(row, "url")) == null && row.optJSONObject("variants") == null) invalid()
                        JSONObject().put("container", request).put("identity", id)
                            .put("category", cursor.categoryKey.orEmpty()).toString()
                    }
                    entries += VodCatalogEntry.Title(title,
                        if (series) VodCatalogKind.SERIES else VodCatalogKind.MOVIE,
                        if (cursor.search) null else id, VPortalIdentity.aliases(row),
                        cursor.categoryPath, poster(row, data), text(row, "description") ?: text(data, "description"),
                        metadata(row, pageMeta), locator, cursorOwner)
                } else invalid()
            }
            val count = reportedCount(data)
            val following = supplied?.let {
                val route = next(request, it, mediaRows)
                // Never let a continuation change the search query or route scope.
                if (canonical(route) == canonical(request)) invalid()
                VodCatalogCursor(cursorOwner, route.toString(), cursor.categoryKey, cursor.categoryPath, cursor.search, pageMeta)
            }
            val remaining = count?.let { total -> total > request.optLong("offset", 0) + mediaRows } == true
            // A search with no total or explicit completion flag may be silently capped.
            val explicitEnd = data.opt("has_more") == false || data.opt("hasMore") == false
            val endKnown = following == null && !remaining && !data.optBoolean("has_more") && !data.optBoolean("hasMore") &&
                (!cursor.search || count != null || explicitEnd)
            return VodCatalogPage(entries, count, following, endKnown, if (root) genreFilters(data) else emptyList())
        } catch (_: org.json.JSONException) { invalid() }
    }

    /** Preserve complete provider-advertised genre requests. They are unscoped, like search:
     * do not invent category membership or merge request fields into other routes. */
    private fun genreFilters(data: JSONObject): List<app.tiviate.data.catalog.VodGenreFilter> {
        val groups = data.optJSONObject("controls")?.optJSONArray("filters") ?: return emptyList()
        val out = ArrayList<app.tiviate.data.catalog.VodGenreFilter>()
        var chars = 0
        for (i in 0 until minOf(groups.length(), 20)) {
            val options = groups.optJSONObject(i)?.optJSONArray("items") ?: continue
            for (j in 0 until minOf(options.length(), 100)) {
                if (out.size >= 100) return out
                val option = options.optJSONObject(j) ?: continue
                val raw = option.optJSONObject("request") ?: continue
                if (!raw.has("genre") || raw.isNull("genre")) continue
                val title = text(option, "title")?.takeIf { it.length <= 120 } ?: continue
                val request = try { checkedRoute(raw) } catch (_: SyncException) { continue }
                if (request.optString("cmd").lowercase() in setOf("play", "create_link", "delete", "remove", "set", "update")) continue
                request.put("limit", 50)
                val route = request.toString()
                if (chars + route.length + title.length > 128_000) return out
                chars += route.length + title.length
                out += app.tiviate.data.catalog.VodGenreFilter(title,
                    VodCatalogCursor(cursorOwner, route, null, null, search = true))
            }
        }
        // Identical labels with distinct requests are ambiguous in the existing genre chip UI.
        return out.groupBy { it.title }.values.mapNotNull { options ->
            options.first().takeIf { options.all { it.cursor.route == options.first().cursor.route } }
        }
    }

    /**
     * Read only root and one sample response per advertised root category. No continuation,
     * episode or playback requests. A missing count remains unknown, not the sample size.
     */
    suspend fun categorySnapshot(now: () -> Long): app.tiviate.data.catalog.VodCategorySnapshot {
        return kotlinx.coroutines.withTimeout(60_000L) {
            val root = root()
            val categories = root.entries.filterIsInstance<VodCatalogEntry.Category>()
            if (root.next != null || !root.endKnown || categories.size != root.entries.size ||
                categories.size > app.tiviate.data.catalog.VodCategorySnapshotStore.MAX_CATEGORIES ||
                categories.map { it.key }.distinct().size != categories.size) {
                throw SyncException("VPortal root is not a complete bounded category list")
            }
            val counts = categories.map { category ->
                currentCoroutineContext().ensureActive()
                val cursor = category.cursor
                // Sample enough entries to distinguish mixed movie/series groups without scanning pages.
                val route = JSONObject(cursor.route).put("limit", 10)
                val page = page(VodCatalogCursor(cursor.owner, route.toString(), cursor.categoryKey,
                    cursor.categoryPath, cursor.search, cursor.inheritedMetadata))
                val titles = page.entries.filterIsInstance<VodCatalogEntry.Title>()
                app.tiviate.data.catalog.VodCategoryCount(category.key, category.title,
                    page.reportedCount ?: category.advertisedCount,
                    titles.count { it.kind == VodCatalogKind.MOVIE },
                    titles.count { it.kind == VodCatalogKind.SERIES },
                    page.entries.count { it is VodCatalogEntry.Category })
            }
            app.tiviate.data.catalog.VodCategorySnapshot(counts, now())
        }
    }

    private fun reportedCount(data: JSONObject): Long? {
        val values = listOf("count", "total", "total_items", "total_count").mapNotNull { name ->
            text(data, name)?.toLongOrNull()?.takeIf { it >= 0 }
        }.distinct()
        return values.singleOrNull()
    }

    /** Publish one server response at a time; series are kept as routes and opened on demand. */
    suspend fun catalogue(full: Boolean = true, onPage: (List<Item>) -> Unit) {
        try { walk(JSONObject(), false, full, onPage) } catch (_: org.json.JSONException) { invalid() }
    }
    suspend fun episodes(locator: String): List<Item> {
        val out = ArrayList<Item>()
        try { walk(JSONObject(locator), true, true) { out.addAll(it) } } catch (_: org.json.JSONException) { invalid() }
        return out
    }
    private suspend fun walk(initial: JSONObject, episodes: Boolean, full: Boolean, onPage: (List<Item>) -> Unit) {
        val queue = ArrayDeque<Task>()
        queue.add(Task(initial, "", "", 0))
        val visited = HashSet<String>()
        val ids = HashMap<String, String>()
        val sequence = HashMap<Int, Int>()
        val deferred = ArrayDeque<Task>()
        var recovering = false
        var failed = 0
        var characters = 0L
        var pages = 0
        var rows = 0L
        while (queue.isNotEmpty() || deferred.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            if (queue.isEmpty()) {
                recovering = true
                queue.addAll(deferred)
                deferred.clear()
                delay(1000L)
            }
            if (!full && pages >= 256) break
            val task = queue.removeFirst()
            if (++pages > 12_000 || task.depth > 32 || queue.size > 100_000) throw SyncException("VPortal catalogue limit reached; existing titles kept")
            val request = normalize(task.route)
            // Distinct category paths can intentionally point at the same provider route.
            val visit = task.category + ":" + canonical(request)
            if (!visited.add(visit)) invalid()
            val data = try { read(request) } catch (e: Failure) {
                if (e.stopScan || task.depth == 0 && task.category.isEmpty() && task.route.length() == 0) throw e
                if (!recovering && e.retryable) { visited.remove(visit); deferred.addLast(task) } else failed++
                continue
            }
            characters += data.toString().length
            if (characters > 256L * 1024 * 1024) throw SyncException("VPortal catalogue size limit reached; existing titles kept")
            if (!episodes && task.depth == 0 && task.category.isEmpty() && task.route.length() == 0 && data.optString("type") != "videoportal") invalid()
            if (data.optString("type") !in setOf("videoportal", "category", "multistream") || data.optBoolean("truncated")) invalid()
            val items = data.optJSONArray("items") ?: invalid()
            rows += items.length()
            if (rows > 250_000) throw SyncException("VPortal catalogue row limit reached; existing titles kept")
            val pageMeta = metadata(data, task.meta)
            val pageSeason = season(data, text(data, "title").orEmpty(), task.season)
            val batch = ArrayList<Item>()
            var nextSeen = false
            for (i in 0 until items.length()) {
                val row = items.optJSONObject(i) ?: invalid()
                val kind = row.optString("type")
                if (kind == "search" || kind == "filter") continue
                if (kind == "next") {
                    if (nextSeen) invalid()
                    nextSeen = true
                    val count = (0 until items.length()).count { n -> items.optJSONObject(n)?.optString("type") !in setOf("next","search","filter") }
                    if (full) queue.addFirst(Task(next(request, route(row), count), task.category, task.path, task.depth, pageSeason, pageMeta))
                    continue
                }
                val title = text(row, "title") ?: invalid()
                val id = identity(row, task.category)
                val meta = metadata(row, pageMeta)
                when {
                    kind == "category" || (kind == "multistream" && episodes) -> {
                        val path = if (task.path.isEmpty()) title else task.path + " / " + title
                        val category = if (kind == "category") id else task.category
                        queue.addLast(Task(route(row), category, path, task.depth + 1, season(row, title, pageSeason), meta))
                    }
                    kind == "multistream" || kind == "stream" -> {
                        val itemKind = if (kind == "multistream") Kind.SERIES else if (episodes) Kind.EPISODE else Kind.MOVIE
                        val locator = if (itemKind == Kind.SERIES) route(row).toString()
                        else if (row.optJSONObject("request") != null) JSONObject().put("request", route(row)).toString()
                        else {
                            if (safeUrl(text(row, "url")) == null && row.optJSONObject("variants") == null) invalid()
                            JSONObject().put("container", request).put("identity", id).put("category", task.category).toString()
                        }
                        val previous = ids.putIfAbsent("$itemKind:$id", locator)
                        if (previous != null) {
                            // Identical catalogue rows are harmless overlaps; conflicting identities are not.
                            if (previous != locator) invalid()
                            continue
                        }
                        val s = if (episodes) season(row, title, pageSeason.coerceAtLeast(1)) else 0
                        val e = if (episodes) episode(row, title, (sequence[s] ?: 0) + 1) else 0
                        if (episodes) sequence[s] = maxOf(sequence[s] ?: 0, e)
                        batch += Item(id, title, task.path.takeIf { it.isNotEmpty() }, poster(row, data),
                            text(row, "description") ?: text(data, "description"), meta, itemKind, locator, s, e, VPortalIdentity.aliases(row))
                    }
                    else -> invalid()
                }
            }
            if (batch.isNotEmpty()) onPage(batch)
        }
        if (failed > 0) throw SyncException("VPortal: $failed routes remained unavailable; existing titles kept")
    }

    /** Resolve at play time, including direct rows whose URLs expire. Never send the cabinet key to a stream host. */
    fun resolve(locator: String): String {
        val ref = try { JSONObject(locator) } catch (_: org.json.JSONException) { invalid() }
        val row = if (ref.has("request")) request(ref.optJSONObject("request") ?: invalid())
        else {
            val page = request(ref.optJSONObject("container") ?: invalid())
            val items = page.optJSONArray("items") ?: invalid()
            val matches = (0 until items.length()).mapNotNull { items.optJSONObject(it) }.filter {
                it.optString("type") == "stream" && identity(it, ref.optString("category")) == ref.optString("identity")
            }
            matches.singleOrNull() ?: invalid()
        }
        safeUrl(text(row, "url"))?.let { return it }
        val variants = row.optJSONObject("variants") ?: invalid()
        // Auto uses the original direct URL when available; otherwise highest named resolution.
        return variants.keys().asSequence().mapNotNull { key -> safeUrl(text(variants, key))?.let { key to it } }
            .sortedWith(compareByDescending<Pair<String,String>> { Regex("[0-9]+").find(it.first)?.value?.toIntOrNull() ?: 0 }.thenBy { it.first })
            .firstOrNull()?.second ?: invalid()
    }

    companion object {
        private val CANCEL = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "vportal-cancel").apply { isDaemon = true }
        }
        private val SEASON = Regex("(?i)(?:season|сезон|staffel|\\bS)\\s*[:._-]?\\s*(\\d+)")
        private val EPISODE = Regex("(?i)(?:episode|эпизод|серия|folge|\\bE)\\s*[:._-]?\\s*(\\d+)")
    }
}
