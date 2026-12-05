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

    suspend fun catalog(p: PlaylistEntity, type: String, stamp: Long): Catalog {
        val portal = requireNotNull(p.url)
        val mac = requireNotNull(p.xtreamUser)
        // A category request is useful but not required on all portal variants.
        val categories = try { client.vodCategories(portal, mac, p.userAgent, type) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            EventLog.note("Stalker VOD", "$type categories unavailable (${e.javaClass.simpleName}); trying all titles")
            emptyMap()
        }
        val ranks = categories.keys.withIndex().associate { it.value to it.index }
        EventLog.note("Stalker VOD", "playlist=${p.id} $type: ${categories.size} categories")
        val all = try { pages { page -> client.vodPage(portal, mac, p.userAgent, type, page) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (categories.isEmpty()) throw e
            EventLog.note("Stalker VOD", "$type all-categories request failed (${e.javaClass.simpleName}); trying individual categories")
            emptyList()
        }
        val items = if (all.isEmpty() && categories.isNotEmpty()) {
            val collected = LinkedHashMap<String, StalkerVodItem>()
            for ((index, categoryId) in categories.keys.withIndex()) {
                currentCoroutineContext().ensureActive()
                val rows = pages { page -> client.vodPage(portal, mac, p.userAgent, type, page, categoryId = categoryId) }
                for (row in rows) collected.putIfAbsent(row.id, row.copy(categoryId = row.categoryId ?: categoryId))
                EventLog.note("Stalker VOD", "$type category ${index + 1}/${categories.size}: ${rows.size} titles")
            }
            collected.values.toList()
        } else all
        EventLog.note("Stalker VOD", "playlist=${p.id} $type: ${items.size} titles received")
        val movies = ArrayList<MovieEntity>()
        val series = ArrayList<SeriesEntity>()
        for ((position, item) in items.withIndex()) {
            val command = item.command
            val category = item.categoryId?.let(categories::get)
            val sort = ((item.categoryId?.let(ranks::get) ?: ranks.size).toLong() * 1_000_000 + position).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val poster = client.artwork(portal, mac, item.poster)
            if (type == "series" || item.isSeries || item.episodeNumbers.isNotEmpty()) {
                val legacy = type == "vod"
                series += SeriesEntity(
                    p.id, stableId(if (legacy) "legacy" else "series", item.id),
                    item.name ?: "Series ${item.id}", category, poster, item.description, item.rating, item.genre, item.year,
                    sort, stamp, portalId = item.id, portalCommand = item.command,
                    portalLegacy = legacy, portalEpisodes = item.episodeNumbers.joinToString(","),
                )
            } else if (!command.isNullOrBlank()) {
                movies += MovieEntity(
                    p.id, stableId("movie", item.id), item.name ?: "Film ${item.id}", category, poster,
                    item.rating, extension(command), null, sort, stamp, item.id, command,
                    item.description, item.genre, item.year,
                )
            }
        }
        if (movies.map { it.streamId }.toSet().size != movies.size || series.map { it.seriesId }.toSet().size != series.size) {
            throw SyncException("Duplicate Stalker library keys")
        }
        val skipped = items.size - movies.size - series.size
        EventLog.note("Stalker VOD", "playlist=${p.id} $type: ${movies.size} films, ${series.size} series, $skipped missing playback commands")
        if (type == "vod" && items.isNotEmpty() && movies.isEmpty() && series.isEmpty()) {
            throw SyncException("The portal returned films without playback commands")
        }
        return Catalog(movies, series)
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

    /** Stop on repeated pages rather than loop forever or silently delete a partial catalogue. */
    private suspend fun pages(fetch: (Int) -> StalkerVodPage): List<StalkerVodItem> {
        val result = LinkedHashMap<String, StalkerVodItem>()
        var total: Int? = null
        for (page in 1..MAX_PAGES) {
            currentCoroutineContext().ensureActive()
            val response = fetch(page)
            if (response.totalItems != null) total = response.totalItems
            val before = result.size
            response.items.forEach { result[it.id] = it }
            val expected = total
            if (expected != null && expected <= result.size) return result.values.toList()
            if (response.items.isEmpty()) {
                if (expected != null && result.size < expected) throw SyncException("The portal returned an incomplete VOD catalogue")
                return result.values.toList()
            }
            if (result.size == before) throw SyncException("The portal repeated a VOD page")
            // If the server publishes a total, count unique IDs rather than assuming a short final page's size
            // was the size of all earlier pages. Without a total, continue only if it publishes a full page size.
            val size = response.maxPageItems?.takeIf { it > 0 }
            if (expected == null && (size == null || response.items.size < size)) return result.values.toList()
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
