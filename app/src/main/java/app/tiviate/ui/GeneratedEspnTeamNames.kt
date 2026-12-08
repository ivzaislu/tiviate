package app.tiviate.ui

// Generated from tools/sports-metadata/espn-seed.json. Do not edit by hand.
// Wikidata structured data: CC0. P13590 maps football team IDs to ESPN.
internal object GeneratedEspnTeamNames {
    data class Names(val qid: String, val en: String, val ru: String)

    private val byId: Map<String, Names> by lazy {
        buildMap {
            add0()
        }
    }

    private fun MutableMap<String, Names>.add0() {
        put("89", Names("Q10315", "Real Sociedad", "Реал Сосьедад"))
        put("360", Names("Q18656", "Manchester United", "Манчестер Юнайтед"))
        put("2994", Names("Q75684", "Braga", "Брага"))
        put("13018", Names("Q1339086", "Ludogorets", "Лудогорец"))
    }

    fun find(league: String, id: String?): Names? {
        // Bare numeric IDs are ESPN in Tiviate. Other sources carry prefixes.
        if (!league.startsWith("soccer/") || league.startsWith("soccer/matchtv.") || id == null) return null
        return byId[id]
    }
}
