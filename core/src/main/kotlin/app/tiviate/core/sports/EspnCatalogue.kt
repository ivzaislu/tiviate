package app.tiviate.core.sports

/** Offline seed from the public per-sport ESPN catalogue, verified 2026-12-07.
 * A catalogue ID is not a guarantee of scoreboard availability. Missing feeds remain optional.
 */
object EspnCatalogue {
    private val groups = mapOf(
        "australian-football" to "Australian football",
        "baseball" to "Baseball",
        "basketball" to "Basketball",
        "cricket" to "Cricket",
        "field-hockey" to "Field hockey",
        "football" to "American football",
        "golf" to "Golf",
        "hockey" to "Hockey",
        "lacrosse" to "Lacrosse",
        "mma" to "Fighting",
        "racing" to "Motorsport",
        "rugby" to "Rugby",
        "rugby-league" to "Rugby league",
        "soccer" to "Football",
        "tennis" to "Tennis",
        "volleyball" to "Volleyball",
        "water-polo" to "Water polo",
    )
    val sports: Set<String> = groups.keys
    val aggregates = setOf("soccer", "golf", "mma", "rugby", "rugby-league", "tennis")
    private val slugs = mapOf(
        "australian-football" to "afl",
        "baseball" to "caribbean-series college-baseball college-softball dominican-winter-league llb lls mexican-winter-league mlb olympics-baseball puerto-rican-winter-league venezuelan-winter-league world-baseball-classic",
        "basketball" to "fiba mens-college-basketball mens-olympics-basketball nba nba-development nba-summer-california nba-summer-golden-state nba-summer-las-vegas nba-summer-orlando nba-summer-sacramento nba-summer-utah nbl wnba womens-college-basketball womens-olympics-basketball",
        "cricket" to "",
        "field-hockey" to "womens-college-field-hockey",
        "football" to "cfl college-football nfl ufl xfl",
        "golf" to "champions-tour eur liv lpga mens-olympics-golf ntw pga tgl womens-olympics-golf wtgl",
        "hockey" to "hockey-world-cup mens-college-hockey nhl olympics-mens-ice-hockey olympics-womens-ice-hockey pwhl womens-college-hockey",
        "lacrosse" to "mens-college-lacrosse nll pll womens-college-lacrosse",
        "mma" to "absolute affliction bang-fighting banni-fight banzay barracao battlezone bellator benevides big-fight blackout bosnia boxe brazilian-freestyle budo cage-warriors dream fng ifc ifl k1 ksw lfa lfc m1 mfc mvp ofc other pancrase pfl pride proelite rfa rizin roc sfl shark-fights shooto-brazil shooto-japan shoxc strikeforce tfc tpf ufc vfc wec xfc",
        "racing" to "f1 irl nascar-premier nascar-secondary nascar-truck",
        "rugby" to "268565 164205 180659 244293 271937 272073 267979 270557 270559 2009 17567 242041 289271 289272 289277 289279 270555 270563 236461 289274 282 283 289237 289262 289234",
        "rugby-league" to "3",
        "soccer" to "fifa.world fifa.wwc uefa.champions eng.1 esp.1 usa.1 usa.nwsl uefa.europa uefa.europa.conf eng.league_cup concacaf.nations.league uefa.nations ger.1 ita.1 mex.1 fifa.friendly concacaf.leagues.cup campeones.cup usa.nwsl.cup fifa.shebelieves uefa.wchampions fifa.w.champions_cup eng.w.1 fra.1 eng.fa esp.copa_del_rey ger.dfb_pokal ita.coppa_italia fra.coupe_de_france ned.1 esp.super_cup ita.super_cup fra.super_cup ger.playoff.relegation ger.super_cup eng.2 eng.charity eng.w.promotion.relegation concacaf.womens.championship fifa.wworldq.uefa fifa.friendly.w usa.open conmebol.libertadores concacaf.champions fifa.worldq.uefa fifa.wcq.ply fifa.worldq.concacaf fifa.worldq.afc fifa.worldq.caf fifa.worldq.conmebol fifa.worldq.ofc fifa.wwcq.ply uefa.w.nations usa.w.usl.1 uefa.champions_qual uefa.wchampions_qual eng.w.fa eng.w.league_cup esp.w.1 esp.copa_de_la_reina fra.w.1 ned.cup sco.1 sco.tennents sco.cis aus.1 aus.w.1 ksa.1 ksa.kings.cup por.1 por.taca.portugal tur.1 caf.nations afc.champions caf.nations_qual afc.cup fifa.cwc fifa.olympics fifa.w.olympics concacaf.gold concacaf.gold_qual concacaf.w.gold concacaf.confederations_playoff concacaf.w.champions_cup uefa.euro uefa.euroq uefa.weuro uefa.euro_u21 uefa.super_cup conmebol.america conmebol.america.femenina usa.usl.1 usa.usl.l1 usa.usl.l1.cup mex.2 mex.w.1 global.finalissima global.u20.intercontinental_cup global.w.finalissima fifa.world.u20 afc.asian.cup afc.w.asian.cup afc.cupq aff.championship caf.w.nations caf.championship can.w.nsl uefa.europa_qual uefa.europa.conf_qual uefa.w.europa fifa.intercontinental_cup afc.champions_qual afc.cup_qual club.friendly nonfifa rus.1 rus.1.promotion.relegation bel.1 bel.promotion.relegation esp.2 ger.2 ita.2 fra.1.promotion.relegation fra.2 por.1.promotion.relegation aut.1 gre.1 chn.1 global.club_challenge ned.supercup global.pinatar_cup friendly.emirates_cup esp.joan_gamper jpn.world_challenge global.arnold.clark_cup fifa.conmebol.olympicsq fifa.concacaf.olympicsq fifa.w.concacaf.olympicsq fifa.world.u17 fifa.wworld.u17 uefa.euro_u21_qual uefa.euro.u19 fifa.friendly_u21 ger.2.promotion.relegation eng.trophy eng.3 eng.4 eng.5 eng.fa_qual sco.1.promotion.relegation sco.2 sco.2.promotion.relegation sco.challenge sco.tennents_qual ned.playoff.relegation ned.2 ned.3.promotion.relegation ned.w.knvb_cup ned.w.1 swe.1 swe.1.promotion.relegation den.1 nor.1.promotion.relegation nor.1 conmebol.sudamericana conmebol.recopa arg.1 arg.copa arg.copa_de_la_superliga arg.trofeo_de_la_campeones arg.2 arg.supercopa arg.supercopa.internacional arg.3 bra.supercopa_do_brazil bra.1 bra.2 bra.copa_do_brazil bra.camp.carioca bra.camp.paulista bra.camp.gaucho bra.camp.mineiro chi.super_cup chi.1 chi.1.promotion.relegation chi.copa_chi uru.1 uru.2 col.superliga col.1 col.copa per.1 par.1 par.1.supercopa ecu.1 ven.1 bol.ply.rel bol.copa bol.1 jpn.1 mex.campeon concacaf.central.american.cup concacaf.champions_cup concacaf.u23 hon.1 crc.1 gua.1 slv.1 fifa.intercontinental.cup afc.saff.championship chn.1.promotion.relegation ind.1 ind.2 global.gulf_cup caf.cosafa caf.champions caf.confed rsa.1 usa.ncaa.m.1 usa.ncaa.w.1",
        "tennis" to "atp wta",
        "volleyball" to "mens-college-volleyball womens-college-volleyball",
        "water-polo" to "mens-college-water-polo womens-college-water-polo",
    )
    val seed: Set<String> = slugs.flatMap { (sport, ids) -> ids.split(' ').filter(String::isNotBlank).map { "$sport/$it" } }.toSet()
    private val slug = Regex("[a-z0-9][a-z0-9._-]{0,80}")
    private val knownNames = mapOf(
        "australian-football/afl" to "AFL", "basketball/wnba" to "WNBA", "basketball/fiba" to "FIBA",
        "basketball/nbl" to "NBL", "hockey/pwhl" to "PWHL", "football/cfl" to "CFL", "football/ufl" to "UFL",
        "lacrosse/nll" to "NLL", "lacrosse/pll" to "PLL", "racing/irl" to "IndyCar",
        "racing/nascar-secondary" to "NASCAR secondary series",
        "racing/nascar-truck" to "NASCAR Truck Series", "mma/boxe" to "Boxing (ESPN MMA catalogue)",
        "soccer/fifa.wwc" to "Women's World Cup", "soccer/uefa.wchampions" to "Women's Champions League",
        "soccer/eng.w.1" to "Women's Super League", "soccer/usa.nwsl" to "NWSL", "soccer/aut.1" to "Austrian Bundesliga",
        "soccer/gre.1" to "Greek Super League", "soccer/den.1" to "Danish Superliga", "soccer/swe.1" to "Allsvenskan",
        "soccer/nor.1" to "Eliteserien", "soccer/jpn.1" to "J1 League", "soccer/arg.1" to "Argentine Primera División",
    )
    fun league(id: String): League? {
        val sport = id.substringBefore('/')
        val key = id.substringAfter('/', "")
        val group = groups[sport] ?: return null
        if (!slug.matches(key) || key == "all" || ".." in key || key.startsWith("matchtv.")) return null
        val name = knownNames[id] ?: key.split('-', '_', '.').joinToString(" ") { word ->
            if (word.length <= 3) word.uppercase() else word.replaceFirstChar { it.uppercase() }
        }
        val named = id in knownNames || (!key.all(Char::isDigit) && sport != "soccer")
        // A raw league ID is deliberately not a generic EPG matching hint ("1", "other", etc.).
        val words = if (named && key !in setOf("other", "boxe")) listOf(name.lowercase()) else listOf(id)
        return League(id, name, group, words, emptySet(),
            homeFirst = sport in setOf("soccer", "rugby", "rugby-league", "australian-football"),
            event = sport in setOf("mma", "golf", "racing", "tennis"), lateMin = if (sport == "mma") 300 else if (sport == "golf") 600 else 45,
            guesses = false)
    }
}
