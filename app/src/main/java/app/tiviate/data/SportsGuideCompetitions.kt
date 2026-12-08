package app.tiviate.data

/**
 * EPG competition labels without a confirmed scoreboard mapping.
 * These are deliberately NOT Leagues IDs, provider routes or score-linking evidence.
 */
internal object SportsGuideCompetitions {
    data class Label(val key: String, val sport: String, val en: String, val ru: String) {
        fun name(language: String) = if (language == "ru") ru else en
    }
    private data class Rule(val label: Label, val hints: List<String>, val required: List<String>, val veto: List<String>)
    private fun words(values: List<String>) = values.map { " " + SportsArtwork.fold(it) + " " }
    private fun rule(key: String, sport: String, en: String, ru: String, hints: List<String>,
        required: List<String> = emptyList(), veto: List<String> = emptyList()) =
        Rule(Label(key, sport, en, ru), words(hints), words(required), words(veto))

    private val youthLeague = listOf("uefa youth league", "юношеская лига уефа", "молодежная лига уефа",
        "liga mlodziezowa uefa", "uefa jugendliga")
    private val afcTwo = listOf("afc champions league two", "afc champions league 2", "afc champions league ii",
        "лига чемпионов afc 2", "лига чемпионов афк 2", "лига чемпионов афк два")
    // These explicit competitions must not fall through to senior UEFA/AFC aliases or a
    // channel-derived league. Until their provider mapping is checked they are guide-only.
    private val separateFootball = words(youthLeague + afcTwo)
    fun requiresSeparateFootballCompetition(text: String): Boolean {
        val folded = " " + SportsArtwork.fold(text) + " "
        return separateFootball.any { it in folded }
    }

    private val rules = listOf(
        rule("uefa-youth-league", "soccer", "UEFA Youth League", "Юношеская лига УЕФА", youthLeague),
        rule("afc-champions-two", "soccer", "AFC Champions League Two", "Лига чемпионов АФК 2", afcTwo),
        rule("basketball-eurocup", "basketball", "Basketball EuroCup", "Еврокубок по баскетболу",
            listOf("eurocup", "еврокубок", "uleb eirokauss"), required = listOf("basketball", "баскетбол", "koszykowka", "basketbols", "basquetebol", "pallacanestro")),
        rule("basketball-acb", "basketball", "Spanish Liga ACB", "Чемпионат Испании по баскетболу",
            listOf("liga acb"), required = listOf("basketball", "баскетбол", "basquetebol", "baloncesto", "koszykowka")),
        rule("basketball-portugal", "basketball", "Portuguese Basketball League", "Чемпионат Португалии по баскетболу",
            listOf("liga portuguesa"), required = listOf("basquetebol", "basketball", "баскетбол")),
        rule("volley-club-world-women", "volleyball", "Women's Volleyball Club World Championship", "Клубный ЧМ по волейболу (женщины)",
            listOf("волейбол клубный чемпионат мира женщины", "siatkowka kobiet klubowe mistrzostwa swiata",
                "women s volleyball club world championship", "volleyball women s club world championship")),
        rule("volley-champions-men", "volleyball", "Men's Volleyball Champions League", "Лига чемпионов по волейболу (мужчины)",
            listOf("волейбол лч мужчины", "волейбол лига чемпионов мужчины", "siatkowka mezczyzn liga mistrzow",
                "men s volleyball champions league")),
        rule("volley-champions-women", "volleyball", "Women's Volleyball Champions League", "Лига чемпионов по волейболу (женщины)",
            listOf("волейбол лч женщины", "волейбол лига чемпионов женщины", "siatkowka kobiet liga mistrzow",
                "women s volleyball champions league")),
        rule("volley-italy-superlega", "volleyball", "Italian Volleyball SuperLega", "Суперлига Италии по волейболу",
            listOf("pallavolo superlega", "superlega credem banca"),
            required = listOf("pallavolo", "volleyball", "волейбол", "siatkowka")),
        rule("ukraine-premier", "soccer", "Ukrainian Premier League", "Украинская Премьер-лига",
            listOf("українська прем єр ліга", "украинская премьер лига", "ukrainian premier league", "vbet ліга", "vbet upl")),
        rule("russia-first", "soccer", "Russian First League", "Первая лига России",
            listOf("первая лига россии", "россия первая лига", "russian first league", "фнл", "мелбет первая лига"),
            veto = listOf("футзал", "баскетбол", "волейбол", "гандбол", "хоккей")),
        rule("first-league-unspecified", "soccer", "First League", "Первая лига",
            listOf("футбол первая лига"), veto = listOf("футзал", "баскетбол", "волейбол", "гандбол", "хоккей")),
        rule("poland-first", "soccer", "Polish First League", "Первая лига Польши",
            listOf("betclic 1 liga", "betclic pierwsza liga", "polish first league", "польша первая лига")),
        rule("czech-football", "soccer", "Czech football league", "Чемпионат Чехии по футболу",
            listOf("liga czeska", "chance liga"), required = listOf("pilka nozna", "fotbal", "футбол", "soccer", "football")),
        rule("superliga-unspecified", "soccer", "SuperLiga", "Суперлига",
            listOf("meci fotbal superliga", "meci fotbal superliga 1")),
        rule("poland-basket", "basketball", "Polish Basketball League", "Польская баскетбольная лига",
            listOf("pge basket liga", "orlen basket liga", "polska liga koszykowki", "polish basketball league")),
        rule("poland-volley", "volleyball", "Polish volleyball league", "Польская волейбольная лига",
            listOf("tauron liga", "plusliga", "plus liga"), required = listOf("siatkowka", "volleyball", "волейбол")),
        rule("ehf-women-euro", "handball", "Women's European Handball Championship", "Чемпионат Европы по гандболу (женщины)",
            listOf("гандбол чемпионат европы женщины", "ehf euro 2026 zeny", "women s ehf euro", "ehf euro women",
                "pilka reczna kobiet mistrzostwa europy")),
        rule("ehf-euro", "handball", "European Handball Championship", "Чемпионат Европы по гандболу",
            listOf("гандбол чемпионат европы", "ehf euro"), veto = listOf("женщины", "женская", "women", "zeny", "kobiet")),
        rule("austria-hla", "handball", "Handball Liga Austria", "Гандбольная лига Австрии",
            listOf("handball hla", "handball liga austria")),
        rule("hockey-champions", "hockey", "Champions Hockey League", "Хоккейная Лига чемпионов",
            listOf("champions hockey league", "хоккейная лига чемпионов", "hokej liga mistrzow", "hockey champions league")),
        rule("bandy-superleague", "bandy", "Bandy Super League", "Суперлига по хоккею с мячом",
            listOf("хоккей с мячом суперлига", "bandy super league")),
        rule("futsal-superleague", "futsal", "Futsal Super League", "Суперлига по футзалу",
            listOf("футзал суперлига", "futsal super league")),
        rule("futsal-russia-cup", "futsal", "Russian Futsal Cup", "Кубок России по футзалу",
            listOf("футзал кубок россии", "russian futsal cup")),
        rule("russia-basket-superleague", "basketball", "Russian Basketball Super League", "Суперлига России по баскетболу",
            listOf("баскетбол россия суперлига", "russian basketball super league")),
        rule("russia-volley-superleague", "volleyball", "Russian Volleyball Super League", "Суперлига России по волейболу",
            listOf("волейбол россия рольф суперлига", "волейбол россия суперлига", "russian volleyball super league")),
        rule("womens-premiership-rugby", "rugby", "Premiership Women's Rugby", "Женская Премьер-лига по регби",
            listOf("premiership women s rugby", "premiership womens rugby")),
        rule("ilt20", "cricket", "International League T20", "Международная лига T20",
            listOf("international league t20", "ilt20")),
    )

    fun find(title: String, subtitle: String?, category: String?): Label? {
        if (app.tiviate.core.match.SportsDetector.isNonMatchProgramme(title)) return null
        if (title.length > 512 || (subtitle?.length ?: 0) > 512 || (category?.length ?: 0) > 256) return null
        val titleKey = SportsArtwork.fold(title)
        val text = " " + SportsArtwork.fold(title + " " + subtitle.orEmpty() + " " + category.orEmpty()) + " "
        // Short UPL is valid only as an explicit heading, never inside a club or another sport.
        val upl = titleKey.startsWith("упл ") || titleKey.startsWith("upl ")
        val candidates = rules.filter { r ->
            (r.hints.any { it in text } || r.label.key == "ukraine-premier" && upl) &&
                (r.required.isEmpty() || r.required.any { it in text }) && r.veto.none { it in text }
        }.map { it.label }
        // Prefer a specific Russian label over an unspecified first division when both appear.
        val specific = if (candidates.any { it.key == "russia-first" })
            candidates.filterNot { it.key == "first-league-unspecified" } else candidates
        val result = specific.singleOrNull() ?: return null
        val discipline = SportsArtwork.explicitDiscipline(title + " " + subtitle.orEmpty() + " " + category.orEmpty())
        if (discipline != null && discipline != result.sport) return null
        return result
    }
}
