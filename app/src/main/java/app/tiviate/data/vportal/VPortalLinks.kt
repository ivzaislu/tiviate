package app.tiviate.data.vportal

import java.net.URLDecoder
import java.net.URLEncoder

/** Only playlist ID + opaque routing data travel through playback; the cabinet key stays in the source. */
object VPortalLinks {
    const val SCHEME = "vportal"
    class Ref(val playlistId: Long, val locator: String) {
        override fun toString() = "VPortalRef(redacted)"
    }

    fun of(playlistId: Long, locator: String): String =
        "$SCHEME://$playlistId/video?ref=" + URLEncoder.encode(locator, "UTF-8")

    fun parse(link: String): Ref? {
        if (!link.startsWith("$SCHEME://") || link.length > 200_000) return null
        val rest = link.removePrefix("$SCHEME://")
        val id = rest.substringBefore('/').toLongOrNull()?.takeIf { it > 0 } ?: return null
        if (!rest.substringAfter('/').startsWith("video?ref=")) return null
        val raw = rest.substringAfter("?ref=").takeIf { it.isNotBlank() && '&' !in it } ?: return null
        val locator = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrNull() ?: return null
        return Ref(id, locator)
    }

    @Volatile var resolve: (String) -> String? = { null }
}
