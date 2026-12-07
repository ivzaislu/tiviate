package app.tiviate.data.vportal

import app.tiviate.data.stalker.StalkerLibrary
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keep a previously allocated numeric library key, including on an unambiguous category move.
 * Multiple memberships of the same provider title are deliberately not collapsed.
 * Legacy direct-link rows have no recoverable raw ID; upgrade them on an unchanged scan first.
 */
object VPortalIdentity {
    data class Stored(val localId: Long, val portalId: String?, val portalCommand: String?)
    private const val VERSION = "v2"
    private val hashPattern = Regex("[0-9a-f]{64}")
    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        null, JSONObject.NULL -> "null"
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    private fun id(row: JSONObject, field: String): String? =
        row.opt(field)?.takeUnless { it == JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotEmpty() }

    fun aliases(row: JSONObject): Set<String> = buildSet {
        (id(row, "id") ?: id(row, "fid"))?.let { add(digest("provider:$it")) }
        row.optJSONObject("request")?.let { addAll(routeAliases(it)) }
    }

    private fun routeAliases(route: JSONObject): Set<String> = buildSet {
        add(digest("route:" + canonical(route)))
        (id(route, "fid") ?: id(route, "id"))?.let { add(digest("provider:$it")) }
    }

    /** Search has no category membership. A series/season's exact provider episode request
     * plus title identifies it without inventing a category or merging provider-ID aliases. */
    internal fun searchSeriesMembership(title: String, locator: String?): String? {
        if (locator == null) return null
        return try {
            val route = JSONObject(locator)
            if (route.length() == 0) null
            else digest("search-series:" + title.trim().lowercase(java.util.Locale.ROOT) + "\u0000" + canonical(route))
        } catch (_: org.json.JSONException) { null }
    }

    /** A movie request identifies the playback operation. A direct-link row has only a
     * container/row locator: keep that exact scope rather than guessing a global provider ID. */
    internal fun searchMovieMembership(title: String, locator: String?): String? {
        if (locator == null) return null
        return try {
            val ref = JSONObject(locator)
            val request = ref.optJSONObject("request")
            val container = ref.optJSONObject("container")
            val identity = ref.optString("identity")
            val usable = request != null && request.length() > 0 ||
                container != null && container.length() > 0 && hashPattern.matches(identity) && ref.has("category")
            if (!usable) null
            else digest("search-movie:" + title.trim().lowercase(java.util.Locale.ROOT) + "\u0000" + canonical(ref))
        } catch (_: org.json.JSONException) { null }
    }

    internal fun isSearchMembership(portalId: String?, membership: String): Boolean =
        portalId?.split(':')?.let { it.size >= 2 && it[0] == VERSION && it[1] == membership } == true

    fun encode(legacy: String, aliases: Set<String>): String =
        (listOf(VERSION, legacy) + aliases.sorted()).joinToString(":")

    private fun legacy(stored: Stored): String? {
        val value = stored.portalId ?: return null
        return (if (value.startsWith("$VERSION:")) value.split(':').getOrNull(1) else value)
            ?.takeIf { hashPattern.matches(it) }
    }

    private fun knownAliases(stored: Stored, series: Boolean): Set<String> {
        val value = stored.portalId.orEmpty()
        if (value.startsWith("$VERSION:")) return value.split(':').drop(2).filter { hashPattern.matches(it) }.toSet()
        // Only actual item requests can be recovered, not the page route of a direct link.
        val command = stored.portalCommand ?: return emptySet()
        return try {
            val root = JSONObject(command)
            val route = if (series) root else root.optJSONObject("request")
            if (route == null) emptySet() else routeAliases(route)
        } catch (_: org.json.JSONException) { emptySet() }
    }

    class Index(old: List<Stored>, private val series: Boolean) {
        private val prefix = if (series) "vportal-series" else "vportal-movie"
        private val exact = old.mapNotNull { row -> legacy(row)?.let { it to row.localId } }
            .groupBy({ it.first }, { it.second })
        private val byAlias = old.flatMap { row -> knownAliases(row, series).map { it to row.localId } }
            .groupBy({ it.first }, { it.second })
        private val reserved = old.map { it.localId }.toHashSet()
        private val used = HashSet<Long>()
        private val seen = HashMap<String, Int>()

        /** null means defer the possible move until the complete catalogue proves uniqueness. */
        fun offer(legacy: String, aliases: Set<String>): Long? {
            aliases.forEach { seen[it] = (seen[it] ?: 0) + 1 }
            exact[legacy]?.singleOrNull()?.let { if (used.add(it)) return it }
            if (aliases.any { !byAlias[it].isNullOrEmpty() }) return null
            return allocate(legacy)
        }

        fun finish(legacy: String, aliases: Set<String>): Long {
            val candidates = aliases.flatMap { byAlias[it].orEmpty() }.toSet()
            val candidate = candidates.singleOrNull()
            // Never move an old identity if that identity also exists elsewhere in the new list.
            if (candidate != null && candidate !in used &&
                aliases.filter { candidate in byAlias[it].orEmpty() }.all { seen[it] == 1 }) {
                used.add(candidate)
                return candidate
            }
            return allocate(legacy)
        }

        private fun allocate(legacy: String): Long {
            var salt = 0
            while (true) {
                val key = StalkerLibrary.stableId(prefix, if (salt == 0) legacy else "$legacy:$salt")
                if (key !in reserved && used.add(key)) return key
                salt++
            }
        }
    }
}
