package app.tiviate.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import app.tiviate.core.sports.Side
import java.io.File

/**
 * Bundled, reviewed public metadata only. Read once on the sports background worker,
 * close SQLite immediately, and use immutable indexes afterwards. Never read review_match.
 */
internal object SportsRuntimeMetadata {
    const val ASSET = "sports-metadata.db"
    private const val MAX_BYTES = 2L * 1024 * 1024
    private const val MAX_NAMES = 15000
    private const val MAX_ALIASES = 40000
    private val idPattern = Regex("[1-9][0-9]{0,11}")
    private val qidPattern = Regex("Q[1-9][0-9]{0,15}")
    private val countryPattern = Regex("[a-z]{3}")
    private val domestic = Regex("soccer/([a-z]{3})\\.[1-5]")
    private val european = setOf("soccer/uefa.champions", "soccer/uefa.europa", "soccer/uefa.europa.conf",
        "soccer/uefa.champions_qual", "soccer/uefa.europa_qual", "soccer/uefa.europa.conf_qual", "soccer/uefa.super_cup")
    data class Names(val qid: String, val en: String, val ru: String)
    data class AliasGroup(val country: String, val names: List<String>, val keys: Set<String>)
    data class Snapshot(val names: Map<String, Names>, val aliases: Map<String, AliasGroup>, val revision: String) {
        val aliasCount: Int get() = aliases.values.sumOf { it.names.size }
    }
    @Volatile private var snapshot: Snapshot? = null
    @Volatile private var attempted = false
    val generation: Int get() = if (snapshot == null) 0 else 1
    val status: String get() = snapshot?.let {
        "sqlite schema=1; names=${it.names.size}; approved aliases=${it.aliasCount}; OpenFootball=${it.revision}"
    } ?: if (attempted) "bundled fallback (SQLite unavailable)" else "not loaded"

    private fun validLabel(value: String) = value.length in 1..120 && value == value.trim() &&
        value.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }

    internal fun read(file: File): Snapshot {
        require(file.length() in 512L..MAX_BYTES)
        SQLiteDatabase.openDatabase(file.absolutePath, null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
            require(db.version == 1)
            val meta = HashMap<String, String>()
            db.rawQuery("SELECT key,value FROM metadata LIMIT 16", null).use { cursor ->
                while (cursor.moveToNext()) meta[cursor.getString(0)] = cursor.getString(1)
            }
            require(meta["schema"] == "1" && meta["kind"] == "tiviate-runtime")
            val revision = requireNotNull(meta["openfootball_revision"])
            require(revision.matches(Regex("[a-f0-9]{40}")))
            val names = LinkedHashMap<String, Names>()
            val qids = HashSet<String>()
            db.rawQuery("SELECT espn_id,qid,en,ru FROM espn_names LIMIT ${MAX_NAMES + 1}", null).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val qid = c.getString(1)
                    val en = c.getString(2)
                    val ru = c.getString(3)
                    require(idPattern.matches(id) && qidPattern.matches(qid) && validLabel(en) && validLabel(ru))
                    require(qids.add(qid) && id !in names && names.size < MAX_NAMES)
                    names[id] = Names(qid, en, ru)
                }
            }
            require(names.isNotEmpty())
            val aliases = LinkedHashMap<String, MutableList<String>>()
            val countries = HashMap<String, String>()
            var count = 0
            db.rawQuery("SELECT espn_id,country,alias FROM approved_alias LIMIT ${MAX_ALIASES + 1}", null).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val country = c.getString(1)
                    val alias = c.getString(2)
                    require(++count <= MAX_ALIASES && id in names && countryPattern.matches(country) &&
                        validLabel(alias) && SportsArtwork.fold(alias).length >= 5)
                    val old = countries.put(id, country)
                    require(old == null || old == country)
                    aliases.getOrPut(id) { ArrayList() }.add(alias)
                }
            }
            val groups = aliases.mapValues { (id, values) ->
                val labels = names.getValue(id)
                AliasGroup(countries.getValue(id), values.toList(),
                    (values + labels.en + labels.ru).map(SportsArtwork::fold).toSet())
            }
            return Snapshot(names.toMap(), groups, revision)
        }
    }

    internal fun readAsset(context: Context): Snapshot {
        val temp = File.createTempFile("sports-meta-", ".db", context.cacheDir)
        try {
            context.assets.open(ASSET).use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    var size = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        size += n
                        require(size <= MAX_BYTES)
                        output.write(buffer, 0, n)
                    }
                }
            }
            return read(temp)
        } finally {
            temp.delete()
        }
    }

    // Only the background producer calls this. A missing or invalid asset leaves the old dictionaries active.
    @Synchronized fun load(context: Context) {
        if (attempted) return
        try {
            snapshot = readAsset(context)
        } catch (_: Exception) {
            snapshot = null
        } finally {
            attempted = true
        }
        SportsDiagnostics.info("sports metadata: $status")
    }

    private fun eligible(league: String, id: String) =
        league.startsWith("soccer/") && !league.startsWith("soccer/matchtv.") && idPattern.matches(id)

    fun find(league: String, id: String?): Names? {
        val key = id ?: return null
        return if (eligible(league, key)) snapshot?.names?.get(key) else null
    }

    internal fun aliases(data: Snapshot, league: String, side: Side): List<String> {
        val id = side.id ?: return emptyList()
        if (!eligible(league, id)) return emptyList()
        val group = data.aliases[id] ?: return emptyList()
        if (league !in european && domestic.matchEntire(league)?.groupValues?.get(1) != group.country) return emptyList()
        // The numeric provider ID and the existing primary name must both agree.
        if (SportsArtwork.fold(side.name) !in group.keys) return emptyList()
        return group.names
    }

    fun aliases(league: String, side: Side): List<String> =
        snapshot?.let { aliases(it, league, side) }.orEmpty()
}
