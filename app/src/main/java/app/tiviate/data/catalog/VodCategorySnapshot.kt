package app.tiviate.data.catalog

import app.tiviate.data.db.MetaCacheEntity
import app.tiviate.data.db.TiviateDatabase
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

/** Counts describe category memberships, never unique titles or inferred global media-type totals. */
internal class VodCategoryCount(
    val key: String,
    val name: String,
    val reportedCount: Long?,
    val sampleMovies: Int,
    val sampleSeries: Int,
    val sampleFolders: Int,
) {
    override fun toString() = "VodCategoryCount(redacted)"
}

/**
 * VPortal exposes one root for both media types. Classify a bounded sample, not the
 * entire category. Mixed/nested/unknown groups stay available in both tabs.
 * A clear root title can guide initial placement until a contradictory sample arrives.
 */
internal object VPortalCategoryKind {
    private val movieNames = setOf("movie", "movies", "film", "films", "фильм", "фильмы", "кино",
        "мультфильм", "мультфильмы", "анимационные фильмы", "animated movies", "animated films",
        "filme", "spielfilme", "animationsfilme")
    private val seriesNames = setOf("series", "serials", "shows", "сериал", "сериалы", "serien", "tv series", "tv shows",
        "мультсериал", "мультсериалы", "анимационные сериалы", "animated series", "zeichentrickserien")

    private fun hint(name: String): VodCatalogKind? {
        val normalized = name.trim().lowercase(java.util.Locale.ROOT)
            .replace(Regex("^(all|все|alle)\\s+"), "")
        return when (normalized) {
            in movieNames -> VodCatalogKind.MOVIE
            in seriesNames -> VodCatalogKind.SERIES
            else -> null
        }
    }

    fun sampledKind(name: String, sample: VodCategoryCount?): VodCatalogKind? {
        if (sample == null) return hint(name)
        if (sample.sampleFolders > 0 || (sample.sampleMovies > 0 && sample.sampleSeries > 0)) return null
        val observed = when {
            sample.sampleMovies > 0 -> VodCatalogKind.MOVIE
            sample.sampleSeries > 0 -> VodCatalogKind.SERIES
            else -> return hint(name)
        }
        val count = sample.sampleMovies.toLong() + sample.sampleSeries
        val complete = sample.reportedCount == count
        if (complete) return observed
        // Explicit category labels and a meaningful homogeneous sample can guide placement.
        // Old one-item summaries alone are not sufficient for an unlabeled category.
        return observed.takeIf { hint(name) == observed || (hint(name) == null && count >= 10) }
    }

    fun includes(name: String, sample: VodCategoryCount?, kind: VodCatalogKind): Boolean =
        sampledKind(name, sample)?.let { it == kind } ?: true
}

internal class VodCategorySnapshot(
    val categories: List<VodCategoryCount>,
    val fetchedAt: Long,
    val vodEndpointCount: Long? = null,
    val seriesEndpointCount: Long? = null,
) {
    /** Null when a count is missing; bounded arithmetic also rejects overflow. */
    val membershipSum: Long?
        get() {
            if (categories.isEmpty()) return null
            var sum = 0L
            for (category in categories) {
                val count = category.reportedCount ?: return null
                if (count < 0 || count > Long.MAX_VALUE - sum) return null
                sum += count
            }
            return sum
        }
    override fun toString() = "VodCategorySnapshot(categories=${categories.size})"
}

/**
 * Reuse the already encrypted meta_cache table in a reserved namespace to avoid a schema
 * migration. One small snapshot per playlist; no raw routes, titles of media, URLs or credentials.
 * Caller coordinates replacement/deletion with playlist connection changes.
 */
internal class VodCategorySnapshotStore(private val db: TiviateDatabase) {
    suspend fun read(playlistId: Long): VodCategorySnapshot? {
        return decode(db.vod().cached(KIND, playlistId.toString()))
    }

    fun observe(playlistId: Long) = db.vod().observeCached(KIND, playlistId.toString()).map { decode(it) }

    private fun decode(cached: MetaCacheEntity?): VodCategorySnapshot? {
        if (cached == null) return null
        return try {
            val root = JSONObject(cached.json)
            val array = root.getJSONArray("categories")
            if (array.length() > MAX_STORED_CATEGORIES) return null
            val rows = (0 until array.length()).map { i ->
                val row = array.getJSONObject(i)
                VodCategoryCount(row.getString("key"), row.getString("name"),
                    if (row.isNull("count")) null else row.getLong("count"),
                    row.getInt("movies"), row.getInt("series"), row.getInt("folders"))
            }
            fun count(name: String) = if (root.isNull(name)) null else root.getLong(name).takeIf { it >= 0 }
            VodCategorySnapshot(rows, cached.fetchedAt, count("vodEndpointCount"), count("seriesEndpointCount"))
        } catch (_: org.json.JSONException) { null }
    }

    suspend fun write(playlistId: Long, snapshot: VodCategorySnapshot) {
        require(snapshot.categories.size <= MAX_STORED_CATEGORIES)
        val array = JSONArray()
        for (row in snapshot.categories) {
            array.put(JSONObject().put("key", row.key).put("name", row.name)
                .put("count", row.reportedCount ?: JSONObject.NULL)
                .put("movies", row.sampleMovies).put("series", row.sampleSeries)
                .put("folders", row.sampleFolders))
        }
        db.vod().cache(MetaCacheEntity(KIND, playlistId.toString(),
            JSONObject().put("categories", array)
                .put("vodEndpointCount", snapshot.vodEndpointCount ?: JSONObject.NULL)
                .put("seriesEndpointCount", snapshot.seriesEndpointCount ?: JSONObject.NULL).toString(), snapshot.fetchedAt))
    }

    suspend fun clear(playlistId: Long) = db.vod().deleteCached(KIND, playlistId.toString())

    companion object {
        const val KIND = "vod-category-snapshot-v1"
        const val MAX_CATEGORIES = 20 // VPortal bounded root sampling
        const val MAX_STORED_CATEGORIES = 4_000
    }
}
