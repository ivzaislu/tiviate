package app.tiviate.data

import app.tiviate.core.match.SportsDetector
import app.tiviate.core.sports.Side

/**
 * Artwork only, from already available domestic association-football directories.
 * A country heading is not a competition. Never infer a fixture or assign a domestic league.
 * The index is lazy per country and belongs to a single directory snapshot.
 */
internal class SportsCountryArtwork(private val directory: Map<String, LeagueArtwork>) {
    companion object {
        const val UNKNOWN_COMPETITION = "soccer/unknown"
        private val domestic = Regex("soccer/([a-z]{3})\\.[1-5]")
        private val heading = Regex("^\\s*([^.:;,]{1,60})\\s*[.:;,]\\s*")
        private val separator = Regex("\\s+(?:[-–—]|vs?\\.?|против)\\s+|[–—]", RegexOption.IGNORE_CASE)
        private val providerId = Regex("[1-9][0-9]{0,11}")
        private val football = setOf("футбол", "football", "soccer", "fussball", "futbols", "pilka nozna", "fotbal", "calcio", "futbol")
        private val excludedCategory = Regex("(?iu)(?:^| )(?:women|woman|womens|women s|feminine|femenino|femenina|frauen|kobiet|женщины|женская|женский|женские|девушки|youth|junior|juniors|молодежная|молодежный|резерв|reserve|reserves|u ?[0-9]{1,2}|under ?[0-9]{1,2}|до [0-9]{1,2} лет)(?: |$)")
        private val generic = setOf("real", "реал", "inter", "интер", "milan", "милан", "united", "city",
            "dynamo", "dinamo", "динамо", "sporting", "atletico", "атлетико", "rangers", "рейнджерс", "union", "юнион")
        private val countries = mapOf(
            "eng" to listOf("England", "Англия", "Англія", "Anglia", "Inglaterra"),
            "ger" to listOf("Germany", "Deutschland", "Германия", "Німеччина", "Niemcy", "Allemagne"),
            "esp" to listOf("Spain", "España", "Испания", "Іспанія", "Spanien", "Hiszpania"),
            "ita" to listOf("Italy", "Italia", "Италия", "Італія", "Italien", "Włochy", "Itālija"),
            "fra" to listOf("France", "Франция", "Франція", "Frankreich", "Francja"),
            "por" to listOf("Portugal", "Португалия", "Португалія", "Portugalia"),
            "ned" to listOf("Netherlands", "Nederland", "Нидерланды", "Нідерланди", "Niederlande", "Holandia"),
            "aut" to listOf("Austria", "Österreich", "Австрия", "Австрія"),
            "bel" to listOf("Belgium", "België", "Belgique", "Бельгия", "Бельгія", "Belgien"),
            "sco" to listOf("Scotland", "Шотландия", "Шотландія", "Schottland", "Szkocja"),
            "tur" to listOf("Turkey", "Türkiye", "Турция", "Туреччина", "Türkei", "Turcja"),
            "gre" to listOf("Greece", "Греция", "Греція", "Griechenland", "Grecja"),
            "rus" to listOf("Russia", "Россия", "Росія", "Russland", "Rosja"),
            "ukr" to listOf("Ukraine", "Украина", "Україна", "Ukraina"),
            "pol" to listOf("Poland", "Polska", "Польша", "Польща", "Polen"),
            "cze" to listOf("Czechia", "Czech Republic", "Česko", "Чехия", "Чехія", "Tschechien"),
            "rou" to listOf("Romania", "România", "Румыния", "Румунія", "Rumänien"),
            "bra" to listOf("Brazil", "Brasil", "Бразилия", "Бразилія", "Brasilien"),
            "arg" to listOf("Argentina", "Аргентина", "Argentinien"),
        ).flatMap { (code, names) -> names.map { SportsArtwork.fold(it) to code } }.toMap()
    }

    private data class Heading(val country: String, val body: String, val explicitFootball: Boolean)
    private fun parseHeading(raw: String): Heading? {
        var rest = raw.trimStart { it.isWhitespace() || it in "⋗›»>" }
        val first = heading.find(rest) ?: return null
        val explicit = SportsArtwork.fold(first.groupValues[1]) in football
        if (explicit) rest = rest.substring(first.range.last + 1)
        val countryHeading = heading.find(rest) ?: return null
        val country = countries[SportsArtwork.fold(countryHeading.groupValues[1])] ?: return null
        return Heading(country, rest.substring(countryHeading.range.last + 1).trim(), explicit)
    }

    private val byCountry = HashMap<String, Map<String, Map<String, Side>>>()

    private fun index(country: String): Map<String, Map<String, Side>> = byCountry.getOrPut(country) {
        val names = HashMap<String, MutableMap<String, Side>>()
        for ((league, art) in directory) {
            if (domestic.matchEntire(league)?.groupValues?.get(1) != country) continue
            for (side in SportsArtworkIdentity.collapse(league, art.teams)) {
                val id = side.id ?: continue
                for (name in SportsArtwork.aliasKeys(side, league) + SportsArtwork.countryOnlyAliases(league, side) +
                    (SportsMetadataAliases.teamNames(league, side.name) + SportsRuntimeMetadata.aliases(league, side)).map(SportsArtwork::fold)) {
                    if (name.length < 3 || name in generic) continue
                    // Keep all competing provider identities, including entries without a crest.
                    // Multiple observations of the same provider ID are not separate clubs.
                    val ids = names.getOrPut(name) { HashMap() }
                    val old = ids[id]
                    if (old == null || old.logoUrl == null && side.logoUrl != null) ids[id] = side
                }
            }
        }
        names
    }

    private fun pair(body: String, country: String): Pair<Side, Side>? {
        val names = index(country)
        val splits = separator.findAll(body).take(9).toList()
        if (splits.isEmpty() || splits.size > 8) return null
        val candidates = LinkedHashMap<Pair<String?, String?>, Pair<Side, Side>>()
        for (split in splits) {
            val left = names[SportsArtwork.fold(body.substring(0, split.range.first))].orEmpty()
            val right = names[SportsArtwork.fold(body.substring(split.range.last + 1))].orEmpty()
            if (left.isEmpty() || right.isEmpty()) continue
            // An alternative plausible split with multiple identities vetoes the result.
            val a = left.values.singleOrNull() ?: return null
            val b = right.values.singleOrNull() ?: return null
            if (a.id == b.id) continue
            candidates[a.id to b.id] = a to b
        }
        return candidates.values.singleOrNull()
    }

    fun match(title: String, subtitle: String?, category: String?): GuideArtwork? {
        if (title.length > 512 || (subtitle?.length ?: 0) > 512 || (category?.length ?: 0) > 256) return null
        // Most unclassified titles have no country heading. Reject before expensive folding/indexing.
        val main = parseHeading(title) ?: return null
        val cat = " " + SportsArtwork.fold(category.orEmpty()) + " "
        if (!main.explicitFootball && football.none { " $it " in cat }) return null
        if (SportsDetector.isNonMatchProgramme(title)) return null
        val combined = title + " " + subtitle.orEmpty() + " " + category.orEmpty()
        if (SportsArtwork.hasExplicitOtherDiscipline(combined) || excludedCategory.containsMatchIn(SportsArtwork.fold(combined))) return null
        val (first, second) = pair(main.body, main.country) ?: return null
        if (!providerId.matches(first.id.orEmpty()) || !providerId.matches(second.id.orEmpty())) return null
        if (first.logoUrl == null || second.logoUrl == null) return null
        if (!subtitle.isNullOrBlank()) {
            val sub = parseHeading(subtitle)
            if (sub != null && sub.country != main.country) return null
            val other = pair(sub?.body ?: subtitle, main.country)
            if (other != null && setOf(first.id, second.id) != setOf(other.first.id, other.second.id)) return null
        }
        return GuideArtwork(UNKNOWN_COMPETITION, first.copy(score = null, winner = false),
            second.copy(score = null, winner = false))
    }
}
