package app.tiviate.data

import app.tiviate.core.sports.Side
import java.net.URI

/**
 * One persistent, bounded public club directory on top of existing feeds.
 * A provider configuration is part of the key: switching off a source cannot
 * recover its previously merged aliases or logos through this index.
 * Never keep fixtures, scores, winners or channel information here.
 */
internal class SportsClubIndex(private val disk: SportsPublicCache?, private val clock: () -> Long) {
    private data class Entry(val at: Long, val value: LeagueArtwork)
    private val cache = LinkedHashMap<String, Entry>(32, .75f, true)
    private val ttl = 30L * 86_400_000L

    private fun logo(value: String?): String? = SportsArtwork.httpsImage(value)?.takeIf {
        runCatching { URI(it).let { uri ->
            uri.host != null && uri.userInfo == null && uri.rawQuery == null && uri.fragment == null
        } }.getOrDefault(false)
    }

    private fun clean(side: Side): Side? {
        val id = side.id?.takeIf { it.isNotBlank() && it.length <= 128 } ?: return null
        if (side.name.isBlank() || side.name.length > 200) return null
        return side.copy(id = id, short = side.short.take(200),
            names = side.names.filter { it.isNotBlank() && it.length <= 200 }.distinct().take(32),
            score = null, winner = false, logoUrl = logo(side.logoUrl))
    }

    private fun scope(s: AppSettings) = listOf(s.sportsMatchTv, s.sportsChampionat, s.sportsNhl, s.sportsKhl).joinToString("|")

    /** Latest source identities win. Old names and crests supplement the same ID only. */
    @Synchronized fun enrich(s: AppSettings, leagues: List<String>, fresh: Map<String, LeagueArtwork>,
        cachedOnly: Boolean): Map<String, LeagueArtwork> {
        val now = clock()
        val result = LinkedHashMap<String, LeagueArtwork>()
        for (league in leagues.distinct().take(96)) {
            val key = scope(s) + "|" + league
            var previous = cache[key]?.takeIf { now - it.at in 0 until ttl }
            if (previous == null) {
                previous = disk?.readClubIndex(key)?.let { Entry(it.first, it.second) }
                if (previous != null) cache[key] = previous else cache.remove(key)
            }
            val incoming = fresh[league]
            if (incoming == null) {
                previous?.value?.let { result[league] = it }
                continue
            }
            val old = previous?.value?.teams.orEmpty().associateBy { it.id }
            val current = incoming.teams.mapNotNull(::clean).distinctBy { it.id }
            if (current.isEmpty()) {
                result[league] = previous?.value ?: incoming
                continue
            }
            val merged = current.map { side ->
                val prior = old[side.id]
                // Do not preserve aliases if the provider recycled an identity.
                val same = prior != null && app.tiviate.core.match.SportsDetector.fold(prior.name) ==
                    app.tiviate.core.match.SportsDetector.fold(side.name)
                if (same && prior != null) side.copy(
                    names = (side.names + prior.names).distinct().take(32),
                    logoUrl = side.logoUrl ?: prior.logoUrl) else side
            }
            // Historic clubs from a bounded directory may still occur in TV replays.
            val occupied = merged.mapTo(HashSet()) { it.id }
            val combined = LeagueArtwork((merged + old.values.filter { it.id !in occupied }).take(500),
                logo(incoming.logoUrl) ?: previous?.value?.logoUrl)
            result[league] = combined
            // A read-only diagnostic must never extend the life of a cache.
            if (!cachedOnly && (previous == null || previous.value != combined || now - previous.at >= 24 * 3_600_000L)) {
                cache[key] = Entry(now, combined)
                disk?.writeClubIndex(key, now, combined)
            }
        }
        while (cache.size > 96) cache.remove(cache.keys.first())
        // Cross-competition reuse only for an existing numeric ESPN football ID.
        // Never guess a club from a name alone or transfer a score.
        val logos = result.filterKeys { it.startsWith("soccer/") && !it.startsWith("soccer/matchtv.") }
            .values.flatMap { it.teams }.filter { it.id?.matches(Regex("[0-9]+")) == true && it.logoUrl != null }
            .groupBy { it.id }
        return result.mapValues { (league, art) ->
            if (!league.startsWith("soccer/") || league.startsWith("soccer/matchtv.")) art
            else art.copy(teams = art.teams.map { side ->
                if (side.logoUrl != null) side else {
                    val names = app.tiviate.core.match.SportsDetector.fold(side.name)
                    val candidates = logos[side.id].orEmpty().filter {
                        app.tiviate.core.match.SportsDetector.fold(it.name) == names
                    }.mapNotNull { it.logoUrl }.distinct()
                    side.copy(logoUrl = candidates.singleOrNull())
                }
            })
        }
    }
}
