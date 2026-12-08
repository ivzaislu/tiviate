package app.tiviate.data

/**
 * Offline presentation aliases. Do not use these as provider IDs or score evidence.
 * Selected alias data adapted from Ultra TV (MIT); see docs/third-party/ultra-tv-MIT.txt.
 * No global aliases for ambiguous names, no stripping of age/gender suffixes.
 */
internal object SportsMetadataAliases {
    val competitions = mapOf(
        "soccer/uefa.champions" to listOf("uefa ligue des champions", "ligue des champions uefa", "liga de campeones uefa", "uefa liga de campeones", "دوري ابطال اوروبا", "uefa ldc"),
        "soccer/caf.champions" to listOf("ligue des champions caf", "دوري ابطال افريقيا", "liga de campeones caf"),
        "soccer/afc.champions" to listOf("ligue des champions afc", "liga de campeones afc", "دوري ابطال اسيا"),
        "soccer/uefa.europa" to listOf("ligue europa", "uel", "liga europa uefa"),
        "soccer/uefa.europa.conf" to listOf("ligue conference uefa", "liga conferencia uefa"),
        "soccer/eng.league_cup" to listOf("efl cup"),
        "soccer/fifa.world" to listOf("coupe du monde fifa", "copa del mundo fifa", "كاس العالم فيفا"),
        "soccer/fifa.wwc" to listOf("coupe du monde feminine fifa", "copa mundial femenina fifa"),
        "soccer/caf.nations" to listOf("coupe d afrique des nations", "copa africana de naciones", "كاس امم افريقيا"),
        "rugby/270557" to listOf("united rugby championship", "vodacom urc"),
        "soccer/ita.1" to listOf("futbols italijas liga"),
    )

    private data class Scoped(val leagues: Set<String>, val names: List<String>)
    private val clubs = listOf(
        Scoped(setOf("soccer/fra.1", "soccer/fra.coupe_de_france", "soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf"), listOf("Paris Saint-Germain", "Paris SG", "Paris S G", "PSG", "باريس سان جيرمان")),
        Scoped(setOf("soccer/fra.1", "soccer/fra.coupe_de_france", "soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf"), listOf("Olympique Marseille", "Olympique de Marseille", "Marseille", "O Marseille")),
        Scoped(setOf("soccer/fra.1", "soccer/fra.coupe_de_france", "soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf"), listOf("Olympique Lyonnais", "Olympique Lyon", "Lyon", "Lyonnais", "Лион")),
        Scoped(setOf("soccer/eng.1", "soccer/eng.fa", "soccer/eng.league_cup", "soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf"), listOf("Manchester United", "Manchester Utd", "Man Utd", "MUFC", "مانشستر يونايتد")),
        Scoped(setOf("soccer/eng.1", "soccer/eng.fa", "soccer/eng.league_cup", "soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf"), listOf("Manchester City", "Man City", "MCFC", "مانشستر سيتي")),
        Scoped(setOf("soccer/eng.1", "soccer/eng.fa", "soccer/eng.league_cup"), listOf("Tottenham Hotspur", "Tottenham", "Spurs")),
        Scoped(setOf("soccer/eng.1", "soccer/eng.fa", "soccer/eng.league_cup"), listOf("Wolverhampton Wanderers", "Wolverhampton", "Wolves")),
        Scoped(setOf("soccer/eng.1", "soccer/eng.fa", "soccer/eng.league_cup"), listOf("Newcastle United", "NUFC")),
        Scoped(setOf("soccer/esp.1", "soccer/esp.copa_del_rey", "soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf"), listOf("Real Madrid", "R Madrid", "ريال مدريد")),
        Scoped(setOf("soccer/esp.1", "soccer/esp.copa_del_rey", "soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf"), listOf("FC Barcelona", "Barcelona", "Barcelone", "Barca", "برشلونة")),
        Scoped(setOf("soccer/esp.1", "soccer/esp.copa_del_rey", "soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf"), listOf("Atletico Madrid", "Atletico de Madrid", "Atl Madrid", "ATM", "اتلتيكو مدريد")),
        Scoped(setOf("soccer/ger.1", "soccer/ger.dfb_pokal", "soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf"), listOf("Bayern Munich", "Bayern München", "FC Bayern", "بايرن ميونخ")),
        Scoped(setOf("soccer/ger.1", "soccer/ger.dfb_pokal"), listOf("Borussia Mönchengladbach", "Gladbach", "Monchengladbach")),
        Scoped(setOf("soccer/ger.1", "soccer/ger.dfb_pokal"), listOf("Bayer Leverkusen", "Bayer 04 Leverkusen", "Leverkusen")),
        Scoped(setOf("soccer/ita.1", "soccer/ita.coppa_italia", "soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf"), listOf("Internazionale", "Inter Milan", "Inter Milano", "انتر ميلان")),
        Scoped(setOf("soccer/ita.1", "soccer/ita.coppa_italia", "soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf"), listOf("Juventus", "Juve", "يوفنتوس")),
        Scoped(setOf("soccer/por.1", "soccer/por.taca.portugal", "soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf"), listOf("Sporting CP", "Sporting Lisbon", "Sporting Lisbonne")),
        Scoped(setOf("soccer/caf.champions", "soccer/caf.confed"), listOf("Zamalek", "Zamalek SC", "الزمالك", "Замалек")),
        Scoped(setOf("soccer/caf.champions", "soccer/caf.confed"), listOf("Wydad Casablanca", "Wydad Athletic", "Wydad Athletic Club", "الوداد", "Видад")),
        Scoped(setOf("soccer/caf.champions", "soccer/caf.confed"), listOf("Raja Casablanca", "Raja Club Athletic", "الرجاء", "Раджа Касабланка")),
        Scoped(setOf("soccer/caf.champions", "soccer/caf.confed"), listOf("Esperance Tunis", "Esperance Sportive Tunis", "الترجي", "Эсперанс Тунис")),
        Scoped(setOf("soccer/ksa.1", "soccer/ksa.kings.cup"), listOf("Al Hilal", "Al-Hilal", "الهلال", "Аль-Хиляль")),
        Scoped(setOf("soccer/ksa.1", "soccer/ksa.kings.cup"), listOf("Al Nassr", "Al-Nassr", "النصر", "Аль-Наср")),
        Scoped(setOf("soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf", "soccer/nor.1"), listOf("Lillestrom SK", "Lillestrøm SK", "Lillestrøm", "Lillestrom", "Лиллестрём")),
        Scoped(setOf("soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf", "soccer/ita.1"), listOf("Atalanta BC", "Atalanta", "Аталанта")),
        Scoped(setOf("soccer/afc.champions", "soccer/afc.champions_qual"), listOf("Neftchi Fergana", "Neftchi Fargona", "Neftchi Fergana FK", "Нефтчи Фергана")),
        Scoped(setOf("soccer/afc.champions", "soccer/afc.champions_qual"), listOf("Al Quwa Al Jawiya", "Al-Quwa Al-Jawiya", "Air Force Club", "Аль-Кува аль-Джавия")),
    )

    private val countries = listOf(
        listOf("egypt", "egypte", "egipto", "مصر", "Ägypten", "Египет", "Єгипет", "Egipt", "Egypt", "Eģipte", "Egiptas", "Egiptus", "Egitto", "Egito", "Mısır"),
        listOf("morocco", "maroc", "marruecos", "المغرب", "Marokko", "Марокко", "Maroko", "Maroc", "Marocco", "Marrocos", "Fas"),
        listOf("algeria", "algerie", "argelia", "الجزائر", "Algerien", "Алжир", "Algieria", "Alžírsko", "Alžīrija", "Alžyras", "Alžeeria", "Algeria", "Argélia", "Cezayir"),
        listOf("tunisia", "tunisie", "tunez", "تونس", "Tunesien", "Тунис", "Туніс", "Tunezja", "Tunisko", "Tunisija", "Tunezija", "Tuneesia", "Tunisia", "Tunísia", "Tunus"),
        listOf("senegal", "السنغال"),
        listOf("ivory coast", "cote d ivoire", "cote divoire", "costa de marfil", "ساحل العاج"),
        listOf("cameroon", "cameroun", "camerun", "الكاميرون"),
        listOf("south africa", "afrique du sud", "sudafrica", "جنوب افريقيا"),
        listOf("dr congo", "congo dr", "rd congo", "republique democratique du congo", "congo kinshasa", "الكونغو الديمقراطية"),
        listOf("congo", "congo brazzaville", "republique du congo"),
        listOf("guinea", "guinee", "غينيا"),
        listOf("eqguinea", "equatorial guinea", "guinee equatoriale", "guinea ecuatorial"),
        listOf("guinea bissau", "guinee bissau"),
        listOf("cape verde", "cape verde islands", "cap vert", "cabo verde"),
        listOf("central african republic", "centrafrique", "republique centrafricaine"),
        listOf("chad", "tchad"),
        listOf("sudan", "soudan", "السودان"),
        listOf("south sudan", "soudan du sud"),
        listOf("libya", "libye", "libia", "ليبيا"),
        listOf("mauritania", "mauritanie", "موريتانيا"),
        listOf("ethiopia", "ethiopie", "etiopia"),
        listOf("uganda", "ouganda"),
        listOf("tanzania", "tanzanie"),
        listOf("zambia", "zambie"),
        listOf("namibia", "namibie"),
        listOf("eswatini", "swaziland"),
        listOf("comoros", "comores", "جزر القمر"),
        listOf("mauritius", "maurice", "ile maurice"),
        listOf("gambia", "gambie", "the gambia"),
        listOf("eritrea", "erythree"),
        listOf("somalia", "somalie"),
        listOf("sao tome", "sao tome and principe", "sao tome et principe"),
        listOf("spain", "espagne", "espana", "اسبانيا", "Spanien", "Испания", "Іспанія", "Hiszpania", "Španělsko", "Spānija", "Ispanija", "Hispaania", "Spagna", "Espanha", "İspanya"),
        listOf("germany", "allemagne", "alemania", "المانيا", "Deutschland", "Германия", "Німеччина", "Niemcy", "Německo", "Vācija", "Vokietija", "Saksamaa", "Germania", "Alemanha", "Almanya"),
        listOf("italy", "italie", "italia", "ايطاليا", "Italien", "Италия", "Італія", "Włochy", "Itálie", "Itālija", "Italija", "Itaalia", "Itália", "İtalya"),
        listOf("england", "angleterre", "inglaterra", "انجلترا", "Англия", "Англія", "Anglia", "Anglie", "Anglija", "Inglismaa", "Inghilterra", "Inglaterra", "İngiltere"),
        listOf("netherlands", "pays bas", "paises bajos", "هولندا", "Niederlande", "Нидерланды", "Нідерланди", "Nizozemsko", "Nīderlande", "Nyderlandai", "Paesi Bassi", "Países Baixos"),
        listOf("belgium", "belgique", "belgica", "بلجيكا"),
        listOf("switzerland", "suisse", "suiza", "Schweiz", "Швейцария", "Швейцарія", "Szwajcaria", "Švýcarsko", "Šveice", "Šveicarija", "Šveits", "Svizzera", "Suíça", "İsviçre"),
        listOf("croatia", "croatie", "croacia"),
        listOf("denmark", "danemark", "dinamarca"),
        listOf("norway", "norvege", "noruega"),
        listOf("sweden", "suede", "suecia", "Schweden", "Швеция", "Швеція", "Szwecja", "Švédsko", "Zviedrija", "Švedija", "Rootsi", "Svezia", "Suécia", "İsveç"),
        listOf("poland", "pologne", "polonia", "Polen", "Польша", "Польща", "Polska", "Polsko", "Polija", "Lenkija", "Poola", "Polonia", "Polónia", "Polonya"),
        listOf("scotland", "ecosse", "escocia"),
        listOf("wales", "pays de galles", "gales"),
        listOf("ireland", "irlande", "republic of ireland", "irlanda"),
        listOf("nireland", "northern ireland", "irlande du nord"),
        listOf("austria", "autriche"),
        listOf("czechia", "czech republic", "republique tcheque", "tchequie", "Tschechien", "Чехия", "Чехія", "Czechy", "Česko", "Čehija", "Čekija", "Tšehhi", "Cechia", "Chéquia", "Çekya"),
        listOf("turkey", "turquie", "turkiye", "turquia", "تركيا"),
        listOf("greece", "grece", "grecia"),
        listOf("hungary", "hongrie", "hungria"),
        listOf("romania", "roumanie", "rumania"),
        listOf("bosnia", "bosnia herzegovina", "bosnia and herzegovina", "bosnie", "bosnie herzegovine"),
        listOf("serbia", "serbie"),
        listOf("russia", "russie", "rusia", "Russland", "Россия", "Росія", "Rosja", "Rusko", "Krievija", "Rusija", "Venemaa", "Russia", "Rússia", "Rusya"),
        listOf("slovakia", "slovaquie"),
        listOf("slovenia", "slovenie"),
        listOf("albania", "albanie"),
        listOf("nmacedonia", "north macedonia", "macedoine du nord"),
        listOf("georgia", "georgie"),
        listOf("iceland", "islande"),
        listOf("finland", "finlande"),
        listOf("cyprus", "chypre"),
        listOf("moldova", "moldavie"),
        listOf("lithuania", "lituanie", "Litauen", "Литва", "Litwa", "Litva", "Lietuva", "Leedu", "Lituania", "Lituânia", "Litvanya"),
        listOf("latvia", "lettonie", "Lettland", "Латвия", "Латвія", "Łotwa", "Lotyšsko", "Latvija", "Läti", "Lettonia", "Letónia", "Letonya"),
        listOf("estonia", "estonie", "Estland", "Эстония", "Естонія", "Estonia", "Estonsko", "Igaunija", "Estija", "Eesti", "Estónia", "Estonya"),
        listOf("belarus", "bielorussie"),
        listOf("armenia", "armenie"),
        listOf("azerbaijan", "azerbaidjan"),
        listOf("faroe", "faroe islands", "iles feroe"),
        listOf("malta", "malte"),
        listOf("andorra", "andorre"),
        listOf("san marino", "saint marin"),
        listOf("brazil", "bresil", "brasil", "البرازيل"),
        listOf("argentina", "argentine", "الارجنتين"),
        listOf("chile", "chili"),
        listOf("colombia", "colombie"),
        listOf("peru", "perou"),
        listOf("ecuador", "equateur"),
        listOf("bolivia", "bolivie"),
        listOf("mexico", "mexique"),
        listOf("usa", "united states", "etats unis", "estados unidos"),
        listOf("jamaica", "jamaique"),
        listOf("trinidad", "trinidad and tobago", "trinite et tobago"),
        listOf("saudi arabia", "arabie saoudite", "arabia saudita", "السعودية"),
        listOf("qatar", "قطر"),
        listOf("uae", "united arab emirates", "emirats arabes unis", "الامارات"),
        listOf("jordan", "jordanie", "الاردن"),
        listOf("iraq", "irak", "العراق"),
        listOf("syria", "syrie", "سوريا"),
        listOf("lebanon", "liban", "لبنان"),
        listOf("oman", "عمان"),
        listOf("palestine", "فلسطين"),
        listOf("bahrain", "bahrein", "البحرين"),
        listOf("kuwait", "koweit", "الكويت"),
        listOf("yemen", "اليمن"),
        listOf("japan", "japon", "اليابان"),
        listOf("skorea", "south korea", "korea republic", "coree du sud", "corea del sur"),
        listOf("nkorea", "north korea", "korea dpr", "coree du nord"),
        listOf("china", "chine", "china pr"),
        listOf("australia", "australie"),
        listOf("nzealand", "new zealand", "nouvelle zelande"),
        listOf("india", "inde"),
        listOf("indonesia", "indonesie"),
        listOf("thailand", "thailande"),
        listOf("malaysia", "malaisie"),
        listOf("singapore", "singapour"),
        listOf("uzbekistan", "ouzbekistan"),
        listOf("france", "France", "Frankreich", "Франция", "Франція", "Francja", "Francie", "Francija", "Prancūzija", "Prantsusmaa", "Francia", "França", "Fransa", "فرنسا"),
        listOf("ukraine", "Ukraine", "Украина", "Україна", "Ukraina", "Ukrajina", "Ucraina", "Ucrania", "Ucrânia", "Ukrayna", "أوكرانيا"),
        listOf("portugal", "Portugal", "Португалия", "Португалія", "Portugalia", "Portugalsko", "Portugāle", "Portugalija", "Portogallo", "Portekiz", "البرتغال"),
    )
    private val international = setOf(
        "soccer/fifa.world", "soccer/fifa.wwc", "soccer/fifa.friendly", "soccer/fifa.friendly.w",
        "soccer/uefa.euro", "soccer/uefa.weuro", "soccer/uefa.euroq", "soccer/uefa.nations", "soccer/uefa.w.nations",
        "soccer/caf.nations", "soccer/caf.nations_qual", "soccer/caf.w.nations",
        "soccer/afc.asian.cup", "soccer/afc.w.asian.cup", "soccer/conmebol.america", "soccer/conmebol.america.femenina",
        "soccer/concacaf.gold", "soccer/concacaf.w.gold", "soccer/fifa.world.u17", "soccer/fifa.world.u20",
        "soccer/fifa.wworld.u17", "soccer/uefa.euro_u21", "soccer/uefa.euro_u21_qual", "soccer/uefa.euro.u19",
        "soccer/fifa.friendly_u21", "soccer/fifa.olympics", "soccer/fifa.w.olympics"
    )
    fun isNationalCompetition(league: String) = league in international ||
        league.startsWith("soccer/fifa.worldq.") || league.startsWith("soccer/fifa.wworldq.")

    private fun key(value: String) = SportsArtwork.fold(value.replace("ł", "l").replace("Ł", "L"))
    private val countryIndex by lazy { index(countries) }
    private val clubIndex by lazy {
        clubs.flatMap { club -> club.leagues.map { it to club.names } }
            .groupBy({ it.first }, { it.second }).mapValues { index(it.value) }
    }

    private fun index(groups: List<List<String>>): Map<String, List<List<String>>> =
        groups.flatMap { group -> group.map(::key).distinct().map { it to group } }
            .groupBy({ it.first }, { it.second })

    /** Only full, unambiguous directory names seed an expansion; do not infer a team from a short code. */
    fun teamNames(league: String, primary: String): List<String> {
        val lookup = if (isNationalCompetition(league)) countryIndex else clubIndex[league] ?: return emptyList()
        val name = key(primary)
        val group = lookup[name]?.singleOrNull() ?: return emptyList()
        // Short directory codes alone are not sufficient identity evidence.
        if (name.length < 4) return emptyList()
        return group.filter { key(it).length >= 3 && lookup[key(it)]?.size == 1 }
    }
}
