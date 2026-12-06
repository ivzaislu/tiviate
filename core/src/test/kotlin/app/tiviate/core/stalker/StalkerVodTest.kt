package app.tiviate.core.stalker

import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class StalkerVodTest {
    private fun src(json: String) = Buffer().writeUtf8(json)

    @Test fun filmPagePreservesOpaqueIdsAndCommand() {
        val page = requireNotNull(StalkerVodJson.page(src("""{"js":{"total_items":"3","max_page_items":2,"data":[
          {"id":"film-a","name":"Film","category_id":"7","cmd":"ffmpeg /media/1.mpg","pic":"film.jpg","rating_imdb":"0","rating_kinopoisk":"7.2"},
          {"id":2,"o_name":"Other","censored":true}
        ]}}""")))
        assertEquals(listOf("film-a", "2"), page.items.map { it.id })
        assertEquals("ffmpeg /media/1.mpg", page.items.first().command)
        assertEquals("7.2", page.items.first().rating)
        assertTrue(page.items.last().censored)
        assertTrue(page.hasMore(1))
        assertFalse(page.hasMore(2))
    }

    @Test fun olderSeriesKeepEpisodeNumbers() {
        val page = requireNotNull(StalkerVodJson.page(src("""{"js":{"data":[{"id":"s1","name":"Series","is_series":"1","series":[1,"2",2,"bad"],"cmd":"ffmpeg /media/2.mpg"}]}}""")))
        val item = page.items.single()
        assertTrue(item.isSeries)
        assertEquals(listOf(1, 2), item.episodeNumbers)
    }

    @Test fun seasonAndEpisodeFieldsAreParsed() {
        val item = requireNotNull(StalkerVodJson.page(src("""{"js":{"data":[{"id":"s:5","season_number":"2","series_number":5}]}}"""))).items.single()
        assertEquals(2, item.seasonNumber)
        assertEquals(5, item.episodeNumber)
    }

    @Test fun directArraysAndWrappedCategoriesAreAccepted() {
        val page = requireNotNull(StalkerVodJson.page(src("""{"js":[{"id":"a","name":"Film"}]}""")))
        assertEquals("a", page.items.single().id)
        assertEquals(mapOf("7" to "Movies"), StalkerVodJson.categories(src("""{"js":{"data":[{"id":7,"title":"Movies"}]}}""")))
    }

    @Test fun errorsAreNotEmptyCatalogues() {
        assertNull(StalkerVodJson.page(src("""{"js":"Authorization failed"}""")))
        assertNull(StalkerVodJson.page(src("""{"js":{"error":"denied"}}""")))
        assertTrue(requireNotNull(StalkerVodJson.page(src("""{"js":{"data":[]}}"""))).items.isEmpty())
        assertNull(StalkerVodJson.categories(src("""{"js":"error"}""")))
        assertEquals(mapOf("7" to "Movies"), StalkerVodJson.categories(src("""{"js":[{"id":"*","title":"All"},{"id":7,"title":"Movies"}]}""")))
    }

    @Test fun malformedRowsAreCountedInsteadOfSilentlyIgnored() {
        val page = requireNotNull(StalkerVodJson.page(src("""{"js":{"data":[{"id":"a"},{"name":"missing ID"},null,17]}}""")))
        assertEquals(listOf("a"), page.items.map { it.id })
        assertEquals(3, page.invalidItems)
    }
}
