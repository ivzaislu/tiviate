package app.tiviate.data.catalog

import app.tiviate.data.db.MetaCacheEntity
import app.tiviate.data.db.TiviateDatabase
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

internal class VodCategorySnapshot(
    val categories: List<VodCategoryCount>,
    val fetchedAt: Long,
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
        val cached = db.vod().cached(KIND, playlistId.toString()) ?: return null
        return try {
            val array = JSONObject(cached.json).getJSONArray("categories")
            if (array.length() > MAX_CATEGORIES) return null
            val rows = (0 until array.length()).map { i ->
                val row = array.getJSONObject(i)
                VodCategoryCount(row.getString("key"), row.getString("name"),
                    if (row.isNull("count")) null else row.getLong("count"),
                    row.getInt("movies"), row.getInt("series"), row.getInt("folders"))
            }
            VodCategorySnapshot(rows, cached.fetchedAt)
        } catch (_: org.json.JSONException) { null }
    }

    suspend fun write(playlistId: Long, snapshot: VodCategorySnapshot) {
        require(snapshot.categories.size <= MAX_CATEGORIES)
        val array = JSONArray()
        for (row in snapshot.categories) {
            array.put(JSONObject().put("key", row.key).put("name", row.name)
                .put("count", row.reportedCount ?: JSONObject.NULL)
                .put("movies", row.sampleMovies).put("series", row.sampleSeries)
                .put("folders", row.sampleFolders))
        }
        db.vod().cache(MetaCacheEntity(KIND, playlistId.toString(),
            JSONObject().put("categories", array).toString(), snapshot.fetchedAt))
    }

    suspend fun clear(playlistId: Long) = db.vod().deleteCached(KIND, playlistId.toString())

    companion object {
        const val KIND = "vod-category-snapshot-v1"
        const val MAX_CATEGORIES = 20
    }
}
