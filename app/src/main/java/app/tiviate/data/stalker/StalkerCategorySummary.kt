package app.tiviate.data.stalker

import app.tiviate.data.catalog.VodCategoryCount
import app.tiviate.data.catalog.VodCategorySnapshot
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.sync.SyncException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** Two logical requests per enabled endpoint, never a category or page traversal. */
internal class StalkerCategorySummary(private val portal: StalkerPortal) {
    suspend fun read(p: PlaylistEntity, now: () -> Long): VodCategorySnapshot {
        val url = requireNotNull(p.url)
        val mac = requireNotNull(p.xtreamUser)
        val rows = mutableListOf<VodCategoryCount>()
        suspend fun endpoint(type: String): Long? {
            val categories = runInterruptible(Dispatchers.IO) { portal.vodCategories(url, mac, p.userAgent, type) }
            if (categories.size > 2_000) throw SyncException("Too many Stalker categories")
            categories.forEach { (id, name) ->
                rows += VodCategoryCount("$type:$id", name, null, 0, 0, 0)
            }
            // Global wildcard may be unsupported/expensive. Never substitute a full scan.
            return try {
                val page = runInterruptible(Dispatchers.IO) {
                    portal.vodPage(url, mac, p.userAgent, type, 1)
                }
                page.totalItems?.takeIf { it >= 0 && page.invalidItems == 0 &&
                    it >= page.items.size && (it == 0 || page.items.isNotEmpty()) }?.toLong()
            } catch (e: CancellationException) { throw e }
            catch (e: StalkerHttpException) {
                if (e.status == 401 || e.status == 403 || e.status == 429) throw e
                null
            } catch (_: Exception) { null }
        }
        val vod = if (p.loadMovies || p.loadSeries) endpoint("vod") else null
        val series = if (p.loadSeries) endpoint("series") else null
        return VodCategorySnapshot(rows, now(), vod, series)
    }
}
