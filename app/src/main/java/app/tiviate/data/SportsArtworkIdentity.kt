package app.tiviate.data

import app.tiviate.core.sports.Side

/**
 * Narrow artwork equivalences reviewed from diagnostic report 2026-12-08 04:01.
 * The Match TV UUIDs were observed in that report, not independently verified
 * through a public provider identity API. These are not general provider ID links.
 * Never use for scores, subscriptions, provider routing or persistent ID rewrites.
 */
internal object SportsArtworkIdentity {
    private data class Link(val espn: String, val matchTv: String, val domestic: String,
        val en: Set<String>, val ru: Set<String>)
    private val links = listOf(
        Link("167", "matchtv:6386722c-cef6-556b-add5-03671ccdea92", "soccer/fra.1",
            setOf("Lyon", "Olympique Lyon", "Olympique Lyonnais"), setOf("Лион", "Олимпик Лион")),
        Link("105", "matchtv:ef38b7ee-6c93-5d45-bcf8-f9bef9694c4c", "soccer/ita.1",
            setOf("Atalanta", "Atalanta BC", "Atalanta Bergamo"), setOf("Аталанта")),
        Link("987", "matchtv:7f1ffb54-7579-511d-ac26-573f270c3c63", "soccer/nor.1",
            setOf("Lillestrom", "Lillestrøm", "Lillestrom SK", "Lillestrøm SK"), setOf("Лиллестрем", "Лиллестрём"))
    )
    private val continental = setOf("soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf")
    private val byId = links.flatMap { link -> listOf(link.espn to link, link.matchTv to link) }.toMap()
    val reviewedCount: Int get() = links.size

    private fun recognized(league: String, side: Side): Link? {
        val link = byId[side.id] ?: return null
        if (league != link.domestic && league !in continental) return null
        val accepted = if (side.id == link.espn) link.en else link.ru
        val primary = SportsArtwork.fold(side.name)
        return link.takeIf { accepted.any { SportsArtwork.fold(it) == primary } }
    }

    /** Collapse only when both distinct, recognized IDs occur in the same directory.
     * Preserve ESPN identity, prefer its existing logo, and keep public aliases.
     * A stale ID/name conflict, or a third identity, is not silently discarded.
     */
    fun collapse(league: String, sides: List<Side>): List<Side> {
        if (!league.startsWith("soccer/")) return sides
        val groups = sides.filter { it.id in byId }.groupBy { byId[it.id] }
        if (groups.isEmpty()) return sides
        val replace = HashMap<String, Side>()
        val remove = HashSet<String>()
        for ((key, group) in groups) {
            val link = key ?: continue
            val espn = group.filter { it.id == link.espn }
            val tv = group.filter { it.id == link.matchTv }
            if (espn.size != 1 || tv.size != 1) continue
            val a = espn.single(); val b = tv.single()
            if (recognized(league, a) != link || recognized(league, b) != link) continue
            replace[link.espn] = a.copy(names = (a.names + b.names + b.name + b.short).distinct().take(32),
                logoUrl = a.logoUrl ?: b.logoUrl, score = null, winner = false)
            remove += link.matchTv
        }
        if (remove.isEmpty()) return sides
        return sides.filterNot { it.id in remove }.map { replace[it.id] ?: it }
    }
}
