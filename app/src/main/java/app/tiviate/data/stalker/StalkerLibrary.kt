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
import kotlinx.coroutines.delay
import java.io.IOException
import javax.net.ssl.SSLException

/**
 * Adapts the Stalker catalogue to Tiviate's existing library and watch-progress keys.
 * The portal protocol and legacy/season episode handling are based on Tuneline
 * (nishankk18/tuneline, StalkerClient.kt, GPL-3.0). The original string ID is retained.
 */
internal class StalkerLibrary(private val client: StalkerPortal, private val wait: suspend (Long) -> Unit = { delay(it) }) {

    data class Catalog(val movies: List<MovieEntity>, val series: List<SeriesEntity>)

    /** Publish each received page instead of waiting for the complete portal catalogue. */
    suspend fun importCatalog(p: PlaylistEntity, type: String, stamp: Long, full: Boolean = true, onPage: (Catalog) -> Unit) {
        val portal = requireNotNull(p.url)
        val mac = requireNotNull(p.xtreamUser)
        val categories = try { retryRead { client.vodCategories(portal, mac, p.userAgent, type) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (fatal(e)) throw e
            EventLog.note("Stalker VOD", "$type categories unavailable (${e.javaClass.simpleName}); trying all titles")
            emptyMap()
        }
        val ranks = categories.keys.withIndex().associate { it.value to it.index }
        EventLog.note("Stalker VOD", "playlist=${p.id} $type: ${categories.size} categories")
        val seen = HashSet<String>()
        val keys = HashSet<Long>()
        var moviesCount = 0
        var seriesCount = 0
        val missing = HashSet<String>()
        var position = 0
        var lastLog: Long? = null
        fun publish(rows: List<StalkerVodItem>, categoryId: String?) {
            val movies = ArrayList<MovieEntity>()
            val series = ArrayList<SeriesEntity>()
            for (item in rows) {
                val isSeries = type == "series" || item.isSeries || item.episodeNumbers.isNotEmpty()
                if (!isSeries && item.command.isNullOrBlank()) { if (item.id !in seen) missing.add(item.id); continue }
                missing.remove(item.id)
                if (!seen.add(item.id)) continue
                val catId = item.categoryId?.takeUnless { it == "*" || it == "0" } ?: categoryId
                val category = catId?.let(categories::get)
                val sort = ((catId?.let(ranks::get) ?: ranks.size).toLong() * 1_000_000 + position++).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val poster = client.artwork(portal, mac, item.poster)
                val command = item.command
                if (isSeries) {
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
                }
            }
            if (movies.isNotEmpty() || series.isNotEmpty()) onPage(Catalog(movies, series))
            moviesCount += movies.size
            seriesCount += series.size
            val now = System.nanoTime()
            if (lastLog?.let { now - it >= 10_000_000_000L } != false) {
                lastLog = now
                EventLog.note("Stalker VOD", "playlist=${p.id} $type: imported $moviesCount films, $seriesCount series, ${missing.size} missing commands")
            }
        }

        suspend fun load(cursor: PageCursor, categoryId: String?, label: String, salvage: Boolean = false) {
            walkPages(cursor, catalogue = true, salvage = salvage, pageLimit = if (full) MAX_PAGES else 1, fetch = { page ->
                val response = client.vodPage(portal, mac, p.userAgent, type, page, categoryId = categoryId)
                if (page == 1 || page % 25 == 0) EventLog.note("Stalker VOD",
                    "playlist=${p.id} $type $label page=$page received=${response.items.size} total=${response.totalItems ?: "unknown"}")
                response
            }, onPage = { publish(it, categoryId) })
        }

        // Category scans are safer for large portals known to reject expensive wildcard queries.
        // For zero/one category, retain the all-items path and fall back even after a partial scan.
        var useCategories = categories.size > 1
        var wildcardFailure: PageFailure? = null
        if (!useCategories) {
            val cursor = PageCursor()
            try {
                load(cursor, null, "all")
                useCategories = seen.isEmpty() && categories.isNotEmpty()
            } catch (e: PageFailure) {
                if (fatal(e.cause) || categories.isEmpty()) throw e
                wildcardFailure = if (cursor.next > 1) e else null
                EventLog.note("Stalker VOD", "$type all request incomplete; trying categories")
                useCategories = true
            }
        }
        if (useCategories) {
            data class Pending(val id: String, val label: String, val cursor: PageCursor)
            val pending = ArrayList<Pending>()
            for ((index, categoryId) in (if (full) categories.keys.toList() else categories.keys.take(256)).withIndex()) {
                currentCoroutineContext().ensureActive()
                val label = "category ${index + 1}/${categories.size}"
                val cursor = PageCursor()
                try {
                    load(cursor, categoryId, label)
                } catch (e: PageFailure) {
                    if (fatal(e.cause)) throw e
                    pending += Pending(categoryId, label, cursor)
                    EventLog.note("Stalker VOD", "$type $label deferred at page ${cursor.next}; continuing remaining categories")
                }
            }
            // Resume failed categories at the first unread page, not page one.
            var failed = 0
            for (item in pending) {
                currentCoroutineContext().ensureActive()
                wait(1000L)
                try {
                    load(item.cursor, item.id, item.label, salvage = true)
                } catch (e: PageFailure) {
                    if (fatal(e.cause)) throw e
                    failed++
                    EventLog.note("Stalker VOD", "$type ${item.label} incomplete at page ${item.cursor.next}")
                }
            }
            if (failed > 0) throw SyncException("Stalker $type: $failed of ${categories.size} categories incomplete; existing titles kept")
            // If a partially read wildcard might contain ungrouped entries, don't prune without proof.
            wildcardFailure?.let { throw SyncException("Stalker $type: all-items scan incomplete; category results kept", it) }
        }
        if (missing.isNotEmpty()) throw SyncException("Stalker $type: ${missing.size} titles had no playback command; existing titles kept")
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
        walkPages(PageCursor(), catalogue = false, fetch = fetch) { result.addAll(it) }
        return result
    }

    private class PageCursor {
        val seen = HashSet<String>()
        var total: Int? = null
        var next = 1
        var pageSize: Int? = null
        var inconsistentSize = false
        var skippedPages = 0
        fun lastKnownPage(): Long? = if (inconsistentSize) null else pageSize?.let { size ->
            total?.takeIf { it > 0 }?.let { (it.toLong() + size - 1) / size }
        }
    }
    private class PageFailure(page: Int, cause: Exception) :
        IOException("Stalker catalogue page $page incomplete", cause)

    private fun fatal(error: Throwable?): Boolean =
        error is StalkerHttpException && (error.status == 401 || error.status == 403 ||
            (error.status == 429 && (error.retryAfterMs ?: 0L) > 60_000L))

    private fun retryable(error: Exception): Boolean = when (error) {
        is StalkerHttpException -> !fatal(error) && (error.status == 408 || error.status == 429 || error.status in 500..599)
        is SSLException -> false
        is IOException -> true
        else -> false
    }

    private suspend fun <T> retryRead(fetch: () -> T): T {
        for (attempt in 0..2) {
            currentCoroutineContext().ensureActive()
            try {
                return fetch()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (attempt == 2 || !retryable(e)) throw e
                val delayMs = maxOf(if (attempt == 0) 500L else 1500L,
                    (e as? StalkerHttpException)?.retryAfterMs ?: 0L)
                if (delayMs > 60_000L) throw e
                wait(delayMs)
            }
        }
        error("unreachable")
    }

    /** Cursor advances only after a validated page has been delivered. Database write failures
     * propagate rather than being mistaken for a network failure. */
    private suspend fun walkPages(cursor: PageCursor, catalogue: Boolean, fetch: (Int) -> StalkerVodPage,
                                  salvage: Boolean = false, pageLimit: Int = MAX_PAGES, onPage: (List<StalkerVodItem>) -> Unit) {
        while (cursor.next <= MAX_PAGES) {
            currentCoroutineContext().ensureActive()
            val page = cursor.next
            val response = try {
                retryRead {
                    val value = fetch(page)
                    val expected = maxOf(cursor.total ?: 0, value.totalItems?.coerceAtLeast(0) ?: 0)
                    if (value.invalidItems > 0 ||
                        (value.items.isEmpty() && expected > cursor.seen.size) ||
                        (value.items.isNotEmpty() && value.items.none { it.id !in cursor.seen }))
                        throw StalkerCatalogueResponseException()
                    value
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val last = cursor.lastKnownPage()
                // If a known, bounded page cannot be recovered, still collect the remaining pages.
                // Never declare this category complete or prune older rows after skipping a page.
                if (salvage && retryable(e) && !fatal(e) && last != null && page.toLong() < last) {
                    cursor.skippedPages++
                    cursor.next++
                    EventLog.note("Stalker VOD", "page=$page unavailable after recovery; reading later pages")
                    continue
                }
                throw PageFailure(page, e)
            }
            currentCoroutineContext().ensureActive()
            response.totalItems?.takeIf { it >= 0 }?.let { cursor.total = maxOf(cursor.total ?: 0, it) }
            response.maxPageItems?.takeIf { it > 0 }?.let { size ->
                if (cursor.pageSize != null && cursor.pageSize != size) cursor.inconsistentSize = true
                cursor.pageSize = size
            }
            val rows = response.items.distinctBy { it.id }.filter { it.id !in cursor.seen }
            if (rows.isNotEmpty()) onPage(rows)
            cursor.seen.addAll(rows.map { it.id })
            cursor.next++
            if (pageLimit < MAX_PAGES && page >= pageLimit) return
            val expected = cursor.total
            if (cursor.skippedPages > 0 &&
                (cursor.lastKnownPage()?.let { cursor.next.toLong() > it } == true || response.items.isEmpty()))
                throw PageFailure(page, SyncException("One or more Stalker catalogue pages remain unavailable"))
            if (expected != null && expected <= cursor.seen.size && (expected > 0 || response.items.isEmpty())) {
                if (cursor.skippedPages > 0) throw PageFailure(page, SyncException("One or more Stalker catalogue pages remain unavailable"))
                return
            }
            if (response.items.isEmpty()) return
            // Without a total, a catalogue is not proven complete by a short/first page.
            // Legacy season/episode APIs often return unpaged arrays without pagination metadata.
            val size = response.maxPageItems?.takeIf { it > 0 }
            if (!catalogue && expected == null && (size == null || response.items.size < size)) return
        }
        throw PageFailure(cursor.next, SyncException("Too many Stalker VOD pages"))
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
