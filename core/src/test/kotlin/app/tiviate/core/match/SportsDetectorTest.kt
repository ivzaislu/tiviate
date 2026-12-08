package app.tiviate.core.match

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SportsDetectorTest {
    @org.junit.Test fun editorialShowsRequireSportEvidenceAndNeverBecomeMatches() {
        val title = "Premier League Review Show"
        org.junit.Assert.assertTrue(SportsDetector.isSportsShow(title, listOf("Sport"), false))
        org.junit.Assert.assertTrue(SportsDetector.isSportsShow(title, emptyList(), true))
        org.junit.Assert.assertFalse(SportsDetector.isSportsShow("Magazine", emptyList(), false))
        org.junit.Assert.assertFalse(SportsDetector.isSportsShow(title, listOf("Film"), true))
        org.junit.Assert.assertFalse(SportsDetector.isSportsShow("т/с Обзор", listOf("Sport"), true))
        org.junit.Assert.assertFalse(SportsDetector.isSportsShow("Arsenal – Everton. Replay", listOf("Sport"), true))
        org.junit.Assert.assertEquals(SportsDetector.Verdict.NO, SportsDetector.verdict(title, listOf("Sport")))
    }


    @Test fun decemberReportEditorialFormatsStayOutsideMatches() {
        val shows = listOf(
            "NBC – NBA Showtime Postgame",
            "The Association – Postgame",
            "Conferenza stampa – Borussia D. – Inter",
            "BUNDESLIGA SPECIAL #9 (Best of November)",
            "UFC Connected: Mauricio Ruffy, Gable Stevenson, Joshua Van, Alexandre Pantoja ┊ 7",
            "Debrief – DAZN F1",
            "LALIGA Top Goals",
            "Plebiscyt na Sportowca Roku – Sylwetki – Ewa Pajor",
            "Jona 99 – Mehr Sein als Schein – Parallelen zu Virgil van Dijk? – Episode 1"
        )
        for (title in shows) {
            assertTrue(title, SportsDetector.isNonMatchProgramme(title))
            assertTrue(title, SportsDetector.isSportsShow(title, listOf("Sport"), false))
            assertTrue(title, SportsDetector.isSportsShow(title, emptyList(), true))
            assertEquals(title, SportsDetector.Verdict.NO, SportsDetector.verdict(title, listOf("Sport")))
            assertFalse(title, SportsDetector.isSportsShow(title, listOf("Film"), true))
        }
        // A live multiplex, alternate game commentary and full replays are not editorial shows.
        for (title in listOf(
            "Fußball: UEFA Champions League – Dienstags-Konferenz I, Ligaphase, 6. Spieltag",
            "NFL Football. Monday Night Football with Peyton and Eli: Dallas Cowboys at Seattle Seahawks",
            "Bundesliga: Bayern – Mainz. Wiederholung",
            "Archiwum Ligi Konferencji UEFA: Fiorentina – Lech Poznań – 20.04.2024",
            "NBA Playback", "UFC Reloaded", "UEFA Champions League Classics"
        )) {
            assertFalse(title, SportsDetector.isNonMatchProgramme(title))
            assertFalse(title, SportsDetector.isSportsShow(title, listOf("Sport"), true))
            assertTrue(title, sport(title, "Sport", channel = "Sport 1"))
        }
    }

    private fun sport(title: String, vararg categories: String, channel: String? = "Some Channel", group: String? = null) =
        SportsDetector.isSport(title, categories.toList(), channel, group)

    @Test
    fun aMatchupOnASportsChannelIsSport() {
        assertTrue(sport("Arsenal v Chelsea", channel = "Beacon Sports"))
        assertTrue("an ESPN channel, number attached", sport("Lakers at Celtics", channel = "ESPN2", group = "USA"))
        assertTrue("a dash only counts on sports channels", sport("Inter - Milan", channel = "Sport 1"))
        assertTrue("the group says sports", sport("Flamengo x Palmeiras", channel = "Canal 7", group = "BR | Sports"))
    }

    @Test
    fun aMatchupElsewhereNeedsASportCategory() {
        assertFalse(sport("Arsenal v Chelsea", channel = "Cobalt Movies", group = "Entertainment"))
        assertFalse(sport("Inter - Milan", channel = "Rai 1"))
        assertTrue(sport("Inter - Milan", "Calcio", channel = "Rai 1"))
    }

    @Test
    fun sportCategoriesInManyLanguages() {
        for (category in listOf("Fußball", "Fussball", "Deportes", "Спорт", "Fútbol", "Sports", "Motorsport", "Serie A")) {
            assertTrue(category, sport("Bundesliga am Samstag", category, channel = "Das Erste"))
        }
        assertFalse("whole words only", sport("Rush hour", "Transport", channel = "Das Erste"))
    }

    @Test
    fun filmsAndFillersAreNeverGames() {
        assertFalse(sport("Kramer vs. Kramer", "Movie", channel = "Beacon Sports", group = "Sports"))
        assertFalse(sport("Goal!", "Film", "Football", channel = "Beacon Sports"))
        assertFalse("one category saying both", sport("Goal!", "Sports film", channel = "Beacon Sports"))
        assertFalse(sport("No Event Scheduled", "Sports", channel = "beIN Sports 4"))
        assertFalse(sport("To Be Announced", channel = "Sky Sports Main Event"))
    }

    @Test
    fun sportsShowsAreNotMatchesButFullReplaysRemain() {
        for (title in listOf("МХЛ удивляет", "Неделя КХЛ", "МХЛ удивляет (Специальный выпуск)",
            "Hokej: Maxa liga – souhrn", "LALIGA Highlightshow 26/27", "NBA Shot Clock – Games of the Night",
            "Fußball – Hamann und Stankovic – Der Sky-Fußball-Podcast", "Bundesliga: Rezumat Etapa 12",
            "Piłka nożna: skróty", "Bundesliga Zusammenfassung", "Обзор матчей КХЛ")) {
            assertFalse(title, sport(title, "Sport", channel = "KHL Prime"))
        }
        for (title in listOf("Хоккей. ВХЛ. АКМ – Омские крылья (07.12.2026)",
            "Хоккей с мячом. Суперлига. СКА-Нефтяник – Водник. I этап (28.11.2026)",
            "KHL: Ak Bars – Traktor. Replay", "Bundesliga: Bayern – Mainz. Wiederholung")) {
            assertTrue(title, sport(title, "Sport", channel = "Sport 1"))
        }
        assertTrue(SportsDetector.isBandy("Хоккей с мячом. Суперлига"))
        assertFalse(SportsDetector.isBandy("Хоккей. ВХЛ"))
    }

    @Test
    fun magazinesAndReviewsAreNotCompetitionsButIndividualSportsRemain() {
        assertFalse(sport("UEL/UECL Magazine 2026/2027 – UEL MD 6 +UECL MD5 Preview", "Sport", channel = "beIN Sports"))
        assertFalse(sport("The Premier League Review Show", "Sport", channel = "LFC TV"))
        assertTrue(sport("2025 STIHL Timbersports: Men's Canadian Championship – Hot Saw", "Sport", channel = "TSN 2"))
        assertTrue(sport("SC Freiburg – Aston Villa FC. Piłka nożna: Liga Europy UEFA, mecz finałowy", "Sport"))
    }

    @Test
    fun reportShowsAreNotMatches() {
        for (title in listOf("Fußball: UEFA Europa League – UEL & UECL Magazin",
            "NFL Monday Night Countdown", "NBA Action", "Hokej – Zostrihy Tipsport ligy",
            "Sintesi – Feyenoord-Inter UCL 26/27", "Boks: Gala w Los Angeles – podsumowanie",
            "Every Goal – Inter Women 25/26")) {
            assertFalse(title, sport(title, "Sport", channel = "Sport 1"))
        }
        assertTrue(sport("UFC Reloaded", "Sport", channel = "Sport 1"))
    }

    @Test
    fun aLeagueInTheTitleCountsOnSportsChannelsOnly() {
        assertTrue(sport("Formula 1: Qualifying", channel = "Sky Sports F1"))
        assertTrue(sport("NFL RedZone", channel = "DAZN 1"))
        assertFalse(sport("Formula 1: Qualifying", channel = "Channel 4"))
    }

    @Test
    fun theSameGameHasOneKeyHoweverTheGuideWritesIt() {
        assertEquals(SportsDetector.gameKey("Arsenal v Chelsea"), SportsDetector.gameKey("LIVE: Arsenal vs. Chelsea"))
        assertTrue(SportsDetector.isMatchup("Lakers @ Celtics", sportsChannel = false))
        assertFalse(SportsDetector.isMatchup("Inter - Milan", sportsChannel = false))
    }
}
