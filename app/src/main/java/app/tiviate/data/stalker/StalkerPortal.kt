package app.tiviate.data.stalker

import app.tiviate.core.stalker.StalkerChannel
import app.tiviate.core.stalker.StalkerJson
import app.tiviate.core.stalker.StalkerUrls
import app.tiviate.core.stalker.StalkerVodJson
import app.tiviate.core.stalker.StalkerVodPage
import app.tiviate.data.sync.SyncException
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okio.BufferedSource

/**
 * A Stalker (Ministra) portal, spoken to the way a MAG set-top box does: a handshake gives a token, then come the
 * groups and channels, and each play asks for a fresh link (portals put short-lived tokens in them). One session per
 * portal and MAC; an expired token gets one new handshake.
 */
internal class StalkerHttpException(val status: Int, val retryAfterMs: Long?) : IOException("HTTP $status")
internal class StalkerCatalogueResponseException : IOException("The portal returned an invalid catalogue response")

class StalkerPortal(private val http: OkHttpClient, private val zone: () -> String = { java.util.TimeZone.getDefault().id }) {

    data class Lineup(val groups: Map<String, String>, val channels: List<StalkerChannel>)

    private class Session(val endpoint: String, val token: String)

    private val sessions = ConcurrentHashMap<String, Session>()

    /** The portal's groups and channels; throws [SyncException] with a reason the viewer can act on. */
    fun lineup(portal: String, mac: String, userAgent: String?): Lineup {
        val channels = call(portal, mac, userAgent, "type=itv&action=get_all_channels") { StalkerJson.channels(it).ifEmpty { null } }
            ?: throw SyncException("The portal sent no channels for this MAC address. Check the MAC your provider registered.")
        val groups = runCatching { call(portal, mac, userAgent, "type=itv&action=get_genres") { StalkerJson.genres(it).ifEmpty { null } } }.getOrNull()
        return Lineup(groups.orEmpty(), channels)
    }

    /** A playable link for the portal command [cmd]: create_link's, else the command's own (when it isn't a placeholder). */
    fun link(portal: String, mac: String, cmd: String, userAgent: String?): String? {
        val made = runCatching {
            call(portal, mac, userAgent, "type=itv&action=create_link&cmd=${enc(cmd)}&series=&forced_storage=undefined&disable_ad=0&download=0") {
                StalkerJson.link(it)
            }
        }.getOrNull()
        return made ?: StalkerUrls.streamUrl(cmd)?.takeUnless { "//localhost" in it }
    }

    /** VOD and series categories; kept separate from the live-TV catalogue. */
    fun vodCategories(portal: String, mac: String, userAgent: String?, type: String): Map<String, String> {
        require(type == "vod" || type == "series")
        return call(portal, mac, userAgent, "type=$type&action=get_categories", catalogue = true, read = StalkerVodJson::categories)
            ?: throw StalkerCatalogueResponseException()
    }

    /** Fetch a single catalogue, season or episode page, preserving portal IDs. */
    fun vodPage(
        portal: String, mac: String, userAgent: String?, type: String, page: Int = 1,
        categoryId: String? = null, movieId: String? = null, seasonId: String? = null,
        search: String? = null, sortBy: String = "added",
    ): StalkerVodPage {
        require(type == "vod" || type == "series")
        require(page > 0)
        val params = linkedMapOf("type" to type, "action" to "get_ordered_list", "p" to page.toString())
        if (movieId == null) {
            params["category"] = categoryId ?: "*"
            params["genre"] = "*"
            require(sortBy in setOf("added", "name"))
            params["sortby"] = sortBy
            params["fav"] = "0"
            if (!search.isNullOrBlank()) params["search"] = search
        } else {
            params["movie_id"] = movieId
            if (type == "series") {
                params["season_id"] = seasonId ?: "0"
                params["episode_id"] = "0"
            }
        }
        val query = params.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
        return call(portal, mac, userAgent, query, catalogue = true, read = StalkerVodJson::page)
            ?: throw StalkerCatalogueResponseException()
    }

    /** Resolve artwork relative to the API actually selected by the handshake. */
    fun artwork(portal: String, mac: String, path: String?): String? {
        if (path.isNullOrBlank()) return null
        val endpoint = sessions["$portal|$mac"]?.endpoint ?: StalkerUrls.endpoints(portal).firstOrNull() ?: return null
        val base = endpoint.substringBeforeLast('/').removeSuffix("/server") + "/"
        return base.toHttpUrlOrNull()?.resolve(path)?.toString()
    }

    /** Resolve at play time; old portals use the series parameter for numbered episodes. */
    fun vodLink(portal: String, mac: String, cmd: String, userAgent: String?, episode: Int? = null): String? {
        require(episode == null || episode > 0)
        val query = "type=vod&action=create_link&cmd=${enc(cmd)}&series=${episode ?: ""}" +
            "&forced_storage=undefined&disable_ad=0&download=0"
        return call(portal, mac, userAgent, query, read = StalkerVodJson::link)
    }

    /** [query] with the session's token; when the answer reads as nothing (an expired token), once more after a new handshake. */
    private fun <T> call(portal: String, mac: String, userAgent: String?, query: String, catalogue: Boolean = false, read: (BufferedSource) -> T?): T? {
        val first = session(portal, mac, userAgent)
        get(first.endpoint, query, portal, mac, userAgent, first.token, read = read)?.let { return it }
        val again = session(portal, mac, userAgent, stale = first)
        return get(again.endpoint, query, portal, mac, userAgent, again.token, failOnAuth = catalogue, read = read)
    }

    @Synchronized
    private fun session(portal: String, mac: String, userAgent: String?, stale: Session? = null): Session {
        val key = "$portal|$mac"
        // Concurrent movie and series requests reuse a renewed session instead of racing handshakes.
        sessions[key]?.let { if (it !== stale) return it }
        var reached = false
        for (endpoint in StalkerUrls.endpoints(portal)) {
            val token = try {
                get(endpoint, "type=stb&action=handshake&token=", portal, mac, userAgent, null) { StalkerJson.token(it) }.also { reached = true }
            } catch (e: IOException) {
                null
            } ?: continue
            // Most portals only accept the token once the box has sent its profile; the answer itself isn't needed.
            runCatching { get(endpoint, PROFILE, portal, mac, userAgent, token) { } }
            return Session(endpoint, token).also { sessions[key] = it }
        }
        throw SyncException(
            if (reached) "The portal didn't accept this MAC address. Check the MAC your provider registered."
            else "Couldn't reach the portal. Check its address (for example http://provider.example:8080/c/).",
        )
    }

    private fun <T> get(endpoint: String, query: String, portal: String, mac: String, userAgent: String?, token: String?, failOnAuth: Boolean = false, read: (BufferedSource) -> T?): T? {
        val request = Request.Builder()
            .url("$endpoint?$query&JsHttpRequest=1-xml")
            .header("User-Agent", userAgent ?: MAG_AGENT)
            .header("X-User-Agent", "Model: MAG250; Link: WiFi")
            .header("Cookie", "mac=$mac; stb_lang=en; timezone=${zone()}")
            .header("Referer", portal.trim())
            .apply { if (token != null) header("Authorization", "Bearer $token") }
            .build()
        val call = http.newCall(request)
        if (query.startsWith("type=vod&") || query.startsWith("type=series&")) {
            call.timeout().timeout(45, java.util.concurrent.TimeUnit.SECONDS)
        }
        call.execute().use { r ->
            if ((r.code == 401 || r.code == 403) && !failOnAuth) return null // renew once
            if (!r.isSuccessful) {
                val retryAfter = r.header("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(0L, 86400L)?.times(1000L)
                    ?: r.header("Retry-After")?.let { value ->
                        runCatching {
                            java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
                                .parse(value)?.time?.minus(System.currentTimeMillis())?.coerceAtLeast(0L)
                        }.getOrNull()
                    }
                throw StalkerHttpException(r.code, retryAfter)
            }
            return read(r.body.source())
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    companion object {
        private const val MAG_AGENT = "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 2 rev: 250 Safari/533.3"
        private const val PROFILE = "type=stb&action=get_profile&hd=1&num_banks=2&stb_type=MAG250&image_version=218&video_out=hdmi" +
            "&auth_second_step=1&hw_version=1.7-BD-00&not_valid_token=0&client_type=STB&api_signature=262&prehash=0"
    }
}

/**
 * How a Stalker channel's link is stored: its playlist and the portal command, made into a playable link only at play
 * time ([resolve], set by AppGraph; the player calls it on its loading thread, so every reconnect gets a fresh link).
 */
object StalkerLinks {
    const val SCHEME = "stalker"

    /** "stalker://12/live.m3u8?cmd=…": the name tells the player it's HLS when the command shows it (else it finds out). */
    fun of(playlistId: Long, cmd: String): String {
        val hls = StalkerUrls.streamUrl(cmd)?.substringBefore('?')?.endsWith(".m3u8") == true || "extension=m3u8" in cmd
        return "$SCHEME://$playlistId/${if (hls) "live.m3u8" else "live"}?cmd=" + URLEncoder.encode(cmd, "UTF-8")
    }

    /** The playlist id and the command of a stored link; null for any other link. */
    fun parse(link: String): Pair<Long, String>? {
        if (!link.startsWith("$SCHEME://")) return null
        val rest = link.removePrefix("$SCHEME://")
        val id = rest.substringBefore('/').toLongOrNull() ?: return null
        if (rest.substringAfter('/').substringBefore('?') !in listOf("live", "live.m3u8")) return null
        val cmd = link.substringAfter("?cmd=", "").ifEmpty { return null }
        return id to java.net.URLDecoder.decode(cmd, "UTF-8")
    }

    data class VodRef(val playlistId: Long, val command: String, val episode: Int?)

    /** Separate VOD path prevents a movie command being sent to the live-TV create_link API. */
    fun vodOf(playlistId: Long, command: String, episode: Int? = null): String {
        val hls = StalkerUrls.streamUrl(command)?.substringBefore('?')?.endsWith(".m3u8", true) == true || "extension=m3u8" in command
        return "$SCHEME://$playlistId/${if (hls) "vod.m3u8" else "vod"}?cmd=" + URLEncoder.encode(command, "UTF-8") +
            (episode?.let { "&episode=$it" } ?: "")
    }

    fun parseVod(link: String): VodRef? {
        if (!link.startsWith("$SCHEME://")) return null
        val rest = link.removePrefix("$SCHEME://")
        val id = rest.substringBefore('/').toLongOrNull() ?: return null
        if (rest.substringAfter('/').substringBefore('?') !in listOf("vod", "vod.m3u8")) return null
        val raw = link.substringAfter("?cmd=", "").substringBefore('&').takeIf { it.isNotBlank() } ?: return null
        val command = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrNull() ?: return null
        val episode = link.substringAfter("&episode=", "").toIntOrNull()?.takeIf { it > 0 }
        return VodRef(id, command, episode)
    }

    @Volatile var resolve: (String) -> String? = { null }
}
