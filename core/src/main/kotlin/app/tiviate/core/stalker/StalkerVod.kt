package app.tiviate.core.stalker

import app.tiviate.core.meta.array
import app.tiviate.core.meta.obj
import app.tiviate.core.meta.reader
import app.tiviate.core.meta.string
import com.squareup.moshi.JsonReader
import okio.BufferedSource

/**
 * Stalker VOD response models. Protocol behaviour adapted from Tuneline's StalkerClient
 * (nishankk18/tuneline, GPL-3.0). IDs and commands are opaque strings, not Xtream stream IDs.
 */
data class StalkerVodItem(
    val id: String,
    val name: String?,
    val categoryId: String?,
    val command: String?,
    val poster: String?,
    val description: String?,
    val genre: String?,
    val year: String?,
    val rating: String?,
    val isSeries: Boolean,
    val episodeNumbers: List<Int>,
    val seasonNumber: Int?,
    val episodeNumber: Int?,
    val censored: Boolean,
)

data class StalkerVodPage(
    val items: List<StalkerVodItem>,
    val totalItems: Int?,
    val maxPageItems: Int?,
    val invalidItems: Int = 0,
) {
    fun hasMore(page: Int): Boolean {
        require(page >= 1)
        val total = totalItems ?: return false
        val perPage = maxPageItems?.takeIf { it > 0 } ?: items.size.coerceAtLeast(1)
        return page.toLong() * perPage < total
    }
}

object StalkerVodJson {
    /** Null denotes an unrecognised/error response; a valid empty page stays empty. */
    fun page(src: BufferedSource): StalkerVodPage? = runCatching {
        val r = reader(src)
        var page: StalkerVodPage? = null
        obj(r) { name ->
            if (name != "js") false else {
                if (r.peek() == JsonReader.Token.BEGIN_OBJECT) {
                    var total: Int? = null
                    var perPage: Int? = null
                    var items: List<StalkerVodItem>? = null
                    var invalid = 0
                    obj(r) { field ->
                        when (field) {
                            "total_items" -> { total = string(r)?.toIntOrNull(); true }
                            "max_page_items" -> { perPage = string(r)?.toIntOrNull(); true }
                            "data" -> {
                                if (r.peek() == JsonReader.Token.BEGIN_ARRAY) {
                                    val rows = ArrayList<StalkerVodItem>()
                                    invalid += readItems(r, rows)
                                    items = rows
                                } else r.skipValue()
                                true
                            }
                            else -> false
                        }
                    }
                    page = items?.let { StalkerVodPage(it, total, perPage, invalid) }
                } else if (r.peek() == JsonReader.Token.BEGIN_ARRAY) {
                    val rows = ArrayList<StalkerVodItem>()
                    val invalid = readItems(r, rows)
                    page = StalkerVodPage(rows, null, null, invalid)
                } else r.skipValue()
                true
            }
        }
        page
    }.getOrNull()

    fun categories(src: BufferedSource): Map<String, String>? = runCatching {
        val r = reader(src)
        var categories: Map<String, String>? = null
        obj(r) { name ->
            if (name != "js") false else {
                fun readCategories() {
                    val out = LinkedHashMap<String, String>()
                    array(r) {
                        var id: String? = null
                        var title: String? = null
                        obj(r) { field ->
                            when (field) {
                                "id" -> { id = string(r); true }
                                "title", "name" -> { title = string(r); true }
                                else -> false
                            }
                        }
                        val key = id
                        if (!key.isNullOrBlank() && key != "*") out[key] = title ?: key
                    }
                    categories = out
                }
                when (r.peek()) {
                    JsonReader.Token.BEGIN_ARRAY -> readCategories()
                    JsonReader.Token.BEGIN_OBJECT -> obj(r) { field ->
                        if (field == "data" && r.peek() == JsonReader.Token.BEGIN_ARRAY) { readCategories(); true } else false
                    }
                    else -> r.skipValue()
                }
                true
            }
        }
        categories
    }.getOrNull()

    /** VOD create_link can return either a command object or a bare string. */
    fun link(src: BufferedSource): String? = runCatching {
        val r = reader(src)
        var cmd: String? = null
        obj(r) { name ->
            if (name != "js") false else {
                if (r.peek() == JsonReader.Token.BEGIN_OBJECT) {
                    obj(r) { field -> if (field == "cmd") { cmd = string(r); true } else false }
                } else cmd = string(r)
                true
            }
        }
        cmd?.let(StalkerUrls::streamUrl)
    }.getOrNull()

    private fun readItems(r: JsonReader, rows: MutableList<StalkerVodItem>): Int {
        var invalid = 0
        r.beginArray()
        while (r.hasNext()) {
            if (r.peek() == JsonReader.Token.BEGIN_OBJECT) {
                val row = item(r)
                if (row == null) invalid++ else rows.add(row)
            } else {
                r.skipValue()
                invalid++
            }
        }
        r.endArray()
        return invalid
    }

    private fun flag(r: JsonReader): Boolean = when (r.peek()) {
        JsonReader.Token.BOOLEAN -> r.nextBoolean()
        else -> string(r)?.lowercase() in setOf("1", "true", "yes")
    }

    private fun item(r: JsonReader): StalkerVodItem? {
        var id: String? = null
        var name: String? = null
        var originalName: String? = null
        var category: String? = null
        var command: String? = null
        var screenshot: String? = null
        var picture: String? = null
        var description: String? = null
        var genre: String? = null
        var year: String? = null
        var imdb: String? = null
        var kinopoisk: String? = null
        var series = false
        var censored = false
        var season: Int? = null
        var episode: Int? = null
        val numbers = ArrayList<Int>()
        obj(r) { field ->
            when (field) {
                "id" -> { id = string(r); true }
                "name" -> { name = string(r); true }
                "o_name" -> { originalName = string(r); true }
                "category_id" -> { category = string(r); true }
                "cmd" -> { command = string(r); true }
                "screenshot_uri" -> { screenshot = string(r); true }
                "pic" -> { picture = string(r); true }
                "description" -> { description = string(r); true }
                "genres_str" -> { genre = string(r); true }
                "year" -> { year = string(r)?.take(4); true }
                "rating_imdb" -> { imdb = string(r); true }
                "rating_kinopoisk" -> { kinopoisk = string(r); true }
                "is_series" -> { series = flag(r); true }
                "censored" -> { censored = flag(r); true }
                "season_number" -> { season = string(r)?.toIntOrNull(); true }
                "series_number", "episode_number" -> { episode = string(r)?.toIntOrNull(); true }
                "series" -> {
                    // The shared array helper only visits objects. Episode numbers are scalar values.
                    if (r.peek() == JsonReader.Token.BEGIN_ARRAY) {
                        r.beginArray()
                        while (r.hasNext()) string(r)?.toIntOrNull()?.takeIf { it > 0 }?.let(numbers::add)
                        r.endArray()
                    } else r.skipValue()
                    true
                }
                else -> false
            }
        }
        return StalkerVodItem(
            id?.takeIf { it.isNotBlank() } ?: return null, name ?: originalName, category,
            command, screenshot ?: picture, description, genre, year,
            imdb?.takeUnless { it == "0" || it.equals("N/A", true) } ?: kinopoisk,
            series, numbers.distinct(), season, episode, censored,
        )
    }
}
