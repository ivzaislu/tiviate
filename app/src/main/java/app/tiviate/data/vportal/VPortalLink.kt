package app.tiviate.data.vportal

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Cabinet link syntax from LunaTV Java (VPortalLink.java). Do not log the original link. */
class VPortalLink private constructor(val endpoint: String, val key: String) {
    override fun toString() = "VPortalLink(redacted)"
    companion object {
        fun parse(input: String): VPortalLink? {
            if (input.length > 8192) return null
            val prefix = "portal::[key:"
            val text = input.replace('\u00a0', ' ').trim().replace("http\\://", "http://").replace("https\\://", "https://")
            if (!text.startsWith(prefix)) return null
            val close = text.indexOf(']', prefix.length)
            if (close < 0) return null
            val key = text.substring(prefix.length, close)
            val address = text.substring(close + 1)
            if (key.isEmpty() || key.length > 1024 || key.any { it == '[' || it.isWhitespace() || it.isISOControl() }) return null
            if (address.any { it.isWhitespace() || it.isISOControl() }) return null
            val url = address.toHttpUrlOrNull() ?: return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) return null
            val endpoint = if (url.encodedPath.endsWith('/')) url else url.newBuilder().addPathSegment("").build()
            return VPortalLink(endpoint.toString(), key)
        }
        fun of(endpoint: String?, key: String?): VPortalLink? =
            if (endpoint == null || key == null || ']' in key) null else parse("portal::[key:$key]$endpoint")?.takeIf { it.key == key }
    }
}
