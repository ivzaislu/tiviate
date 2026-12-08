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
        put("12", Names("Q324589", "Lanús", "Ланус"))
        put("89", Names("Q10315", "Real Sociedad", "Реал Сосьедад"))
        put("103", Names("Q1543", "AC Milan", "Милан"))
        put("104", Names("Q2739", "Roma", "Рома"))
        put("105", Names("Q1886", "Atalanta", "Аталанта"))
        put("110", Names("Q631", "Inter Milan", "Интер"))
        put("111", Names("Q1422", "Juventus", "Ювентус"))
        put("114", Names("Q2641", "Napoli", "Наполи"))
        put("162", Names("Q676899", "Italy", "Италия"))
        put("164", Names("Q42267", "Spain", "Испания"))
        put("235", Names("Q692646", "Banfield", "Банфилд"))
        put("323", Names("Q19592", "Hartlepool United", "Хартлпул Юнайтед"))
        put("360", Names("Q18656", "Manchester United", "Манчестер Юнайтед"))
        put("440", Names("Q179075", "Dynamo Kyiv", "Динамо Киев"))
        put("448", Names("Q47762", "England", "Англия"))
        put("454", Names("Q726080", "Russia", "Россия"))
        put("457", Names("Q170403", "Ukraine", "Украина"))
        put("478", Names("Q47774", "France", "Франция"))
        put("481", Names("Q43310", "Germany", "Германия"))
        put("493", Names("Q172969", "Shakhtar Donetsk", "Шахтёр Донецк"))
        put("587", Names("Q180798", "Andorra", "Андорра"))
        put("819", Names("Q17479", "Flamengo", "Фламенго"))
        put("1963", Names("Q176371", "CSKA Moscow", "ЦСКА Москва"))
        put("2564", Names("Q203976", "Shamrock Rovers", "Шемрок Роверс"))
        put("2991", Names("Q240444", "Akhmat Grozny", "Ахмат"))
        put("2994", Names("Q75684", "Braga", "Брага"))
        put("3170", Names("Q503317", "Dijon", "Дижон"))
        put("4150", Names("Q204238", "England U21", "Англия U21"))
        put("4207", Names("Q1579270", "Ukraine U21", "Украина U21"))
        put("4371", Names("Q1129595", "Spain U21", "Испания U21"))
        put("5309", Names("Q223450", "Vitória Guimarães", "Витория Гимарайнш"))
        put("6832", Names("Q10407", "Almería", "Альмерия"))
        put("7501", Names("Q1044640", "MC Alger", "МК Алжир"))
        put("7587", Names("Q945043", "Galway United", "Голуэй Юнайтед"))
        put("7922", Names("Q425599", "Jablonec", "Яблонец"))
        put("8070", Names("Q818698", "Velež Mostar", "Вележ Мостар"))
        put("8180", Names("Q134255", "Górnik Zabrze", "Гурник Забже"))
        put("8250", Names("Q41634649", "Breiðablik", "Брейдаблик"))
        put("8525", Names("Q1059484", "ES Sétif", "ЕС Сетиф"))
        put("8592", Names("Q704857", "SP Tre Penne", "Тре Пенне"))
        put("9743", Names("Q910444", "Ferro Carril Oeste", "Феррокарриль Оэсте"))
        put("13018", Names("Q1339086", "Ludogorets", "Лудогорец"))
        put("14269", Names("Q2306719", "Russia U21", "Россия U21"))
        put("17501", Names("Q289343", "Libertas", "Либертас"))
        put("17507", Names("Q690787", "Folgore Falciano", "Фольгоре/Фальчано"))
        put("20232", Names("Q16844931", "Inter Miami", "Интер Майами"))
        put("20853", Names("Q679638", "CR Belouizdad", "Белуиздад"))
        put("20855", Names("Q7410079", "Sampaio Corrêa", "Сампайо Корреа"))
        put("20922", Names("Q492675", "Andorra U21", "Андорра U21"))
        put("20943", Names("Q1813168", "San Marino U21", "Сан-Марино U21"))
        put("22022", Names("Q286191", "Al Qadsiah", "Аль-Кадисия"))
        put("22257", Names("Q3873525", "Denmark U19", "Дания U19"))
        put("22425", Names("Q106325807", "Black Bulls", "Блэк Буллз"))
        put("132429", Names("Q2744247", "Kalamata", "Каламата"))
    }

    fun find(league: String, id: String?): Names? {
        // Bare numeric IDs are ESPN in Tiviate. Other sources carry prefixes.
        if (!league.startsWith("soccer/") || league.startsWith("soccer/matchtv.") || id == null) return null
        return byId[id]
    }
}
