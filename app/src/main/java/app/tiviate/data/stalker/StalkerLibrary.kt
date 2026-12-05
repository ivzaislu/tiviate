package app.tiviate.data.stalker

import app.tiviate.core.stalker.StalkerVodItem
import app.tiviate.core.stalker.StalkerVodPage
import app.tiviate.core.xtream.XtreamDetails
import app.tiviate.core.xtream.XtreamEpisode
import app.tiviate.core.xtream.XtreamSeriesInfo
import app.tiviate.data.db.MovieEntity
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.SeriesEntity
import app.tiviate.data.sync.SyncException
import app.tiviate.data.EventLog
import kotlinx.coroutines.CancellationException
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Adapts the Stalker catalogue to Tiviate's existing library and watch-progress keys.
 * The portal protocol and legacy/season episode handling are based on Tuneline
 * (nishankk18/tuneline, StalkerClient.kt, GPL-3.0). The original string ID is retained.
 */
internal class StalkerLibrary(private val client: StalkerPortal) {

    data class Catalog(val movies: List<MovieEntity>, val series: List<SeriesEntity>)

    /** Publish each received page instead of waiting for the complete portal catalogue. */
    suspend fun importCatalog(p: PlaylistEntity, type: String, stamp: Long, onPage: (Catalog) -> Unit) {
        val portal = requireNotNull(p.url)
        val mac = requireNotNull(p.xtreamUser)
        val categories = try { client.vodCategories(portal, mac, p.userAgent, type) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            EventLog.note("Stalker VOD", "$type categories unavailable (${e.javaClass.simpleName}); trying all titles")
            emptyMap()
        }
        val ranks = categories.keys.withIndex().associate { it.value to it.index }
        EventLog.note("Stalker VOD", "playlist=${p.id} $type: ${categories.size} categories")
        val seen = HashSet<String>()
        val keys = HashSet<Long>()
        var moviesCount = 0
        var seriesCount = 0
        var skipped = 0
        var position = 0
        fun publish(rows: List<StalkerVodItem>, categoryId: String?) {
            val movies = ArrayList<MovieEntity>()
            val series = ArrayList<SeriesEntity>()
            for (item in rows) {
                if (!seen.add(item.id)) continue
                val catId = item.categoryId?.takeUnless { it == "*" || it == "0" } ?: categoryId
                val category = catId?.let(categories::get)
                val sort = ((catId?.let(ranks::get) ?: ranks.size).toLong() * 1_000_000 + position++).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val poster = client.artwork(portal, mac, item.poster)
                val command = item.command
                if (type == "series" || item.isSeries || item.episodeNumbers.isNotEmpty()) {
                    val legacy = type == "vod"
                    val key = stableId(if (legacy) "legacy" else "series", item.id)
                    if (!keys.add(key)) throw SyncException("Duplicate Stalker library keys")
                    series += SeriesEntity(
                        p.id, key, item.name ?: "Series ${item.id}", category, poster,
                        item.description, item.rating, item.genre, item.year, sort, stamp,
                        portalId = item.id, portalCommand = command, portalLegacy = legacy,
                        portalEpisodes = item.episodeNumbers.joinToString(","),
                    )
                } else if (!command.isNullOrBlank()) {
                    val key = stableId("movie", item.id)
                    if (!keys.add(key)) throw SyncException("Duplicate Stalker library keys")
                    movies += MovieEntity(
                        p.id, key, item.name ?: "Film ${item.id}", category, poster, item.rating,
                        extension(command), null, sort, stamp, item.id, command,
                        item.description, item.genre, item.year,
                    )
                } else skipped++
            }
            if (movies.isNotEmpty() || series.isNotEmpty()) onPage(Catalog(movies, series))
            moviesCount += movies.size
            seriesCount += series.size
            EventLog.note("Stalker VOD", "playlist=${p.id} $type: imported $moviesCount films, $seriesCount series, $skipped missing commands")
        }

        suspend fun load(categoryId: String?, label: String) {
            walkPages(fetch = { page ->
                EventLog.note("Stalker VOD", "playlist=${p.id} $type $label page=$page requesting")
                val response = client.vodPage(portal, mac, p.userAgent, type, page, categoryId = categoryId)
                EventLog.note("Stalker VOD", "playlist=${p.id} $type $label page=$page received=${response.items.size} total=${response.totalItems ?: "unknown"}")
                response
            }, onPage = { publish(it, categoryId) })
        }

        // Many real portals make the wildcard query expensive. Start directly in each category.
        // For small catalogues retain the wildcard path and its existing compatibility fallback.
        var useCategories = categories.size > 1
        if (!useCategories) {
            try {
                load(null, "all")
                useCategories = seen.isEmpty() && categories.isNotEmpty()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (seen.isNotEmpty() || categories.isEmpty()) throw e
                EventLog.note("Stalker VOD", "$type all request failed (${e.javaClass.simpleName}); trying categories")
                useCategories = true
            }
        }
        if (useCategories) {
            var failure: Exception? = null
            var consecutiveFailures = 0
            for ((index, categoryId) in categories.keys.withIndex()) {
                currentCoroutineContext().ensureActive()
                val label = "category ${index + 1}/${categories.size}"
                try {
                    load(categoryId, label)
                    consecutiveFailures = 0
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (failure == null) failure = e
                    consecutiveFailures++
                    EventLog.note("Stalker VOD", "$type $label failed (${e.javaClass.simpleName}); keeping already imported titles")
                    if (consecutiveFailures >= 3) break
                }
            }
            // Never prune stale rows after an incomplete scan.
            failure?.let { throw it }
        }
        if (skipped > 0) throw SyncException("Stalker $type: $skipped titles had no playback command; existing titles kept")
    }

    suspend fun seriesInfo(p: PlaylistEntity, series: SeriesEntity): XtreamSeriesInfo {
        val portal = requireNotNull(p.url)
        val mac = requireNotNull(p.xtreamUser)
        val id = requireNotNull(series.portalId)
        val episodes = ArrayList<XtreamEpisode>()
        fun add(row: StalkerVodItem?, season: Int, number: Int, command: String?, numberParam: Int?, key: String) {
            if (command.isNullOrBlank()) return
            episodes += XtreamEpisode(
                stableId("episode:${series.seriesId}:$season", key), season, number,
                row?.name?.takeIf { numberParam == null } ?: "Episode $number", extension(command),
                row?.description, client.artwork(portal, mac, row?.poster) ?: series.cover, null,
                portalCommand = command, portalSeriesNumber = numberParam,
            )
        }
        if (series.portalLegacy == true) {
            val stored = series.portalEpisodes.orEmpty().split(',').mapNotNull { it.toIntOrNull()?.takeIf { n -> n > 0 } }
            val row = if (stored.isEmpty() || series.portalCommand.isNullOrBlank()) {
                pages { page -> client.vodPage(portal, mac, p.userAgent, "vod", page, movieId = id) }.firstOrNull { it.id == id }
            } else null
            val numbers = row?.episodeNumbers?.takeIf { it.isNotEmpty() } ?: stored
            val command = row?.command ?: series.portalCommand
            numbers.forEach { number -> add(null, 1, number, command, number, "legacy:$number") }
        } else {
            val seasons = pages { page -> client.vodPage(portal, mac, p.userAgent, "series", page, movieId = id) }
            for ((index, season) in seasons.withIndex()) {
                val n = season.seasonNumber ?: numberIn(season.name) ?: index + 1
                if (season.episodeNumbers.isNotEmpty() && !season.command.isNullOrBlank()) {
                    season.episodeNumbers.forEach { number -> add(null, n, number, season.command, number, "${season.id}:$number") }
                } else {
                    val rows = pages { page ->
                        client.vodPage(portal, mac, p.userAgent, "series", page, movieId = id, seasonId = season.id)
                    }
                    rows.forEachIndexed { i, row ->
                        val number = row.episodeNumber ?: numberIn(row.name) ?: i + 1
                        add(row, n, number, row.command, null, "${season.id}:${row.id}")
                    }
                }
            }
        }
        if (episodes.map { it.id }.toSet().size != episodes.size) throw SyncException("Duplicate Stalker episode keys")
        return XtreamSeriesInfo(
            XtreamDetails(plot = series.plot, genre = series.genre, year = series.year, rating = series.rating),
            episodes.sortedWith(compareBy({ it.season }, { it.episode })),
        )
    }

    private suspend fun pages(fetch: (Int) -> StalkerVodPage): List<StalkerVodItem> {
        val result = ArrayList<StalkerVodItem>()
        walkPages(fetch) { result.addAll(it) }
        return result
    }

    /** Keep only IDs for pagination; the catalogue writer receives each page immediately. */
    private suspend fun walkPages(fetch: (Int) -> StalkerVodPage, onPage: (List<StalkerVodItem>) -> Unit) {
        val seen = HashSet<String>()
        var total: Int? = null
        for (page in 1..MAX_PAGES) {
            currentCoroutineContext().ensureActive()
            val response = fetch(page)
            if (response.totalItems != null) total = response.totalItems
            val rows = response.items.filter { seen.add(it.id) }
            val expected = total
            if (rows.isNotEmpty()) onPage(rows)
            if (expected != null && expected <= seen.size) return
            if (response.items.isEmpty()) {
                if (expected != null && seen.size < expected) throw SyncException("The portal returned an incomplete VOD catalogue")
                return
            }
            if (rows.isEmpty()) throw SyncException("The portal repeated a VOD page")
            val size = response.maxPageItems?.takeIf { it > 0 }
            if (expected == null && (size == null || response.items.size < size)) return
        }
        throw SyncException("Too many Stalker VOD pages")
    }

    companion object {
        private const val MAX_PAGES = 10_000
        private val digits = Regex("[0-9]+")
        private fun numberIn(name: String?): Int? = name?.let { digits.find(it)?.value?.toIntOrNull() }
        private fun extension(command: String): String =
            command.substringBefore('?').substringAfterLast('.', "").lowercase().takeIf { it in setOf("mp4", "mkv", "ts", "m3u8", "mpg", "avi", "webm") } ?: "mp4"

        /** Stable local 63-bit keys let existing Room queries, favourites and progress stay compatible. */
        fun stableId(kind: String, opaque: String): Long {
            val bytes = MessageDigest.getInstance("SHA-256").digest("$kind\u0000$opaque".toByteArray(Charsets.UTF_8))
            return (ByteBuffer.wrap(bytes).long and Long.MAX_VALUE).coerceAtLeast(1L)
        }
    }
}
