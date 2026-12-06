package app.tiviate.data.catalog

import app.tiviate.data.db.MetaCacheEntity
import app.tiviate.data.db.TiviateDatabase
import kotlinx.coroutines.flow.map

/** Explicit per-playlist opt-in. Stored in the encrypted database, reset on restore. */
internal class PortalOnDemandStore(private val db: TiviateDatabase) {
    suspend fun enabled(id: Long) = db.vod().cached(KIND, id.toString()) != null
    fun observe(id: Long) = db.vod().observeCached(KIND, id.toString()).map { it != null }
    suspend fun set(id: Long, enabled: Boolean, now: Long) {
        if (enabled) db.vod().cache(MetaCacheEntity(KIND, id.toString(), "{}", now))
        else db.vod().deleteCached(KIND, id.toString())
    }
    companion object { const val KIND = "portal-on-demand-v1" }
}
