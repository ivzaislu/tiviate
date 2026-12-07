package app.tiviate.data

import androidx.room.withTransaction
import app.tiviate.core.match.NameEditor
import app.tiviate.core.xtream.XtreamAccount
import app.tiviate.core.xtream.XtreamCredentials
import app.tiviate.core.xtream.XtreamJson
import app.tiviate.core.xtream.XtreamUrls
import app.tiviate.core.xtream.xtreamCredentialsFromM3uUrl
import app.tiviate.data.catalog.RemoteTitleHandle
import app.tiviate.data.catalog.RemoteVodSelection
import app.tiviate.data.catalog.RemoteVodSession
import app.tiviate.data.catalog.VodCatalogEntry
import app.tiviate.data.catalog.VodCatalogKind
import app.tiviate.data.catalog.sameTitle
import app.tiviate.data.db.EpgOrigin
import app.tiviate.data.db.EpgSourceEntity
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.db.TiviateDatabase
import app.tiviate.data.sync.EpgSyncer
import app.tiviate.data.sync.PlaylistSyncer
import app.tiviate.data.sync.SyncScheduler
import app.tiviate.data.sync.PortalRefreshSchedule
import app.tiviate.data.sync.getOrThrow
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

sealed interface SyncProgress {
    data class Channels(val count: Int) : SyncProgress
    data class Guide(val programmes: Int) : SyncProgress
    data class Failed(val message: String) : SyncProgress
    data object Done : SyncProgress
}

class PlaylistRepository(
    private val db: TiviateDatabase,
    private val http: OkHttpClient,
    private val playlistSyncer: PlaylistSyncer,
    private val epgSyncer: EpgSyncer,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Movies & Series (Xtream); loaded in [scope] after the channels, so nothing waits for them. */
    private val librarySyncer: app.tiviate.data.sync.LibrarySyncer? = null,
    private val scope: kotlinx.coroutines.CoroutineScope? = null,
    /** When this version of Tiviate was installed: playlists loaded before that are loaded again once. */
    private val appUpdatedAt: () -> Long = { 0L },
    /** "Tidier channel names" (Settings, off by default). */
    private val plainNames: suspend () -> Boolean = { false },
    private val portalSchedule: app.tiviate.data.sync.PortalRefreshSchedule = app.tiviate.data.sync.PortalRefreshSchedule(),
    private val settingsStore: SettingsStore,
    private val summaryStalker: app.tiviate.data.stalker.StalkerPortal = app.tiviate.data.stalker.StalkerPortal(http),
) {
    val playlists: Flow<List<PlaylistEntity>> = db.playlists().observeAll()

    /**
     * One writer at a time: overlapping syncs would delete each other's freshly written channels
     * (stale-stamp cleanup) and write into the same next guide generation.
     */
    private val syncLock = Mutex()
    /** Sports may defer expensive indexing while a playlist/guide import is running. */
    internal val sportsSyncBusy: Boolean get() = syncLock.isLocked
    private val globalOnDemand = settingsStore.settings.map { it.portalOnDemand }
    private suspend fun onDemandEnabled() = globalOnDemand.first()
    private val snapshots = app.tiviate.data.catalog.VodCategorySnapshotStore(db)

    internal fun portalOnDemand(id: Long) = combine(globalOnDemand, playlists) { enabled, sources ->
        enabled && sources.any { it.id == id && isPortal(it) }
    }
    internal fun portalCategorySummary(id: Long) = snapshots.observe(id)

    /** A single policy for every portal. An active sync finishes with its original policy. */
    internal suspend fun setPortalOnDemand(enabled: Boolean): Boolean {
        if (!syncLock.tryLock()) return false
        try {
            if (onDemandEnabled() != enabled) {
                settingsStore.update { it.copy(portalOnDemand = enabled) }
                // Upstream tolerates an IOException on a full disk. Do not report a policy
                // change or reset scheduling until the setting actually persisted.
                if (onDemandEnabled() != enabled) return false
                portalSchedule.clearAll()
            }
        } finally { syncLock.unlock() }
        return true
    }

    suspend fun get(id: Long): PlaylistEntity? = db.playlists().get(id)

    suspend fun addM3uUrl(name: String, url: String, epgUrl: String?, userAgent: String?): Long =
        db.playlists().insert(
            PlaylistEntity(name = name, type = PlaylistType.M3U_URL, url = url.trim(), epgUrl = epgUrl.blankToNull(), userAgent = userAgent.blankToNull()),
        )

    suspend fun addM3uFile(name: String, uri: String, epgUrl: String?): Long =
        db.playlists().insert(PlaylistEntity(name = name, type = PlaylistType.M3U_FILE, url = uri, epgUrl = epgUrl.blankToNull()))

    suspend fun addXtream(name: String, creds: XtreamCredentials, preferHls: Boolean, userAgent: String? = null): Long =
        db.playlists().insert(
            PlaylistEntity(
                name = name,
                type = PlaylistType.XTREAM,
                xtreamServer = XtreamUrls.normalizeServer(creds.server),
                xtreamUser = creds.username.trim(),
                xtreamPass = creds.password,
                preferHls = preferHls,
                userAgent = userAgent.blankToNull(),
            ),
        )

    suspend fun addVPortal(name: String, connection: app.tiviate.data.vportal.VPortalLink): Long = db.withTransaction {
        val id = db.playlists().insert(PlaylistEntity(name = name, type = PlaylistType.VPORTAL, url = connection.endpoint,
            xtreamPass = connection.key, loadLive = false))
        id
    }

    suspend fun updateVPortal(id: Long, name: String, connection: app.tiviate.data.vportal.VPortalLink) = syncLock.withLock {
        val p = db.playlists().get(id) ?: return@withLock
        require(p.type == PlaylistType.VPORTAL)
        // Verify changed details before replacing the old connection or invalidating its catalogue.
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            app.tiviate.data.vportal.VPortalLibrary(http).validate(p.copy(url = connection.endpoint, xtreamPass = connection.key))
        }
        db.withTransaction {
            if (p.url != connection.endpoint || p.xtreamPass != connection.key) {
                portalSchedule.clear(id)
                app.tiviate.data.catalog.VodCategorySnapshotStore(db).clear(id)
                db.vod().deleteMovies(id)
                db.vod().deleteSeries(id)
            }
            db.playlists().update(p.copy(name = name.trim().ifEmpty { p.name }, url = connection.endpoint,
                xtreamPass = connection.key, loadLive = false, lastError = null,
                lastSyncAt = if (p.url != connection.endpoint || p.xtreamPass != connection.key) null else p.lastSyncAt))
        }
    }

    /** A Stalker portal: its address (as the provider wrote it) and the MAC address the provider registered. */
    suspend fun addStalker(name: String, portal: String, mac: String, userAgent: String? = null): Long = db.withTransaction {
        val id = db.playlists().insert(
            PlaylistEntity(name = name, type = PlaylistType.STALKER, url = portal.trim(), xtreamUser = mac, userAgent = userAgent.blankToNull()),
        )
        id
    }

    suspend fun updateStalker(id: Long, name: String, portal: String, mac: String, userAgent: String?) = edit(id) {
        it.copy(name = name.trim().ifEmpty { it.name }, url = portal.trim(), xtreamUser = mac, userAgent = userAgent.blankToNull())
    }

    /** Saves edited details; the next sync uses them (favorites and history follow the channels' stable keys). */
    suspend fun updateM3uUrl(id: Long, name: String, url: String, epgUrl: String?, userAgent: String?) = db.withTransaction {
        edit(id) { it.copy(name = name.trim().ifEmpty { it.name }, url = url.trim(), epgUrl = epgUrl.blankToNull(), userAgent = userAgent.blankToNull()) }
        // A panel link's (get.php) films and series play with its login only. A link without one takes them away now:
        // the next library update may fail and would leave titles that cannot play.
        if (xtreamCredentialsFromM3uUrl(url.trim()) == null) { db.vod().deleteMovies(id); db.vod().deleteSeries(id) }
    }

    /** Names editor: saves the lists and renames the playlist's channels right away. */
    suspend fun setNameEditor(id: Long, prefixes: String?, suffixes: String?) {
        edit(id) { it.copy(namePrefixes = prefixes.blankToNull(), nameSuffixes = suffixes.blankToNull()) }
        val p = db.playlists().get(id) ?: return
        renameAll(p, plainNames())
    }

    /**
     * "Tidier channel names" turned on or off ([on]): every playlist's names again (renames kept), and the rows that
     * only separate the list ("##### UK SPORTS #####") hidden, or shown again.
     */
    suspend fun applyPlainNames(on: Boolean) {
        for (p in db.playlists().all()) {
            renameAll(p, on)
            db.channels().setSeparatorsHidden(p.id, on, db.channels().nameRows(p.id).filter { NameEditor.isSeparator(it.originalName ?: it.name) }.map { it.id })
        }
    }

    /** What to load from a playlist (Live TV, Movies, Series); the next update follows it. */
    suspend fun setLoad(id: Long, live: Boolean, movies: Boolean, series: Boolean) = edit(id) { it.copy(loadLive = live && it.type != PlaylistType.VPORTAL, loadMovies = movies, loadSeries = series) }

    /** "Match guides more loosely" turned on or off: every playlist's channels matched to their guides again. */
    suspend fun relinkGuides(loose: Boolean, idOnly: Boolean) {
        for (p in db.playlists().all()) app.tiviate.data.sync.EpgLinker(db, clock, loose, idOnly).relink(p.id)
    }

    private suspend fun renameAll(p: PlaylistEntity, plain: Boolean) {
        val pre = NameEditor.parse(p.namePrefixes)
        val suf = NameEditor.parse(p.nameSuffixes)
        db.withTransaction {
            for (row in db.channels().nameRows(p.id)) {
                if (row.renamed) continue
                val cleaned = NameEditor.clean(row.originalName ?: row.name, pre, suf, plain)
                if (cleaned != row.name) db.channels().setName(row.id, cleaned, renamed = false)
            }
        }
    }

    suspend fun updateM3uFile(id: Long, name: String, uri: String, epgUrl: String?) = edit(id) {
        it.copy(name = name.trim().ifEmpty { it.name }, url = uri, epgUrl = epgUrl.blankToNull())
    }

    /** [preferHls] / [userAgent] null = keep as is; a blank User-Agent clears it. */
    suspend fun updateXtream(id: Long, name: String, creds: XtreamCredentials, preferHls: Boolean? = null, userAgent: String? = null) = edit(id) {
        it.copy(
            name = name.trim().ifEmpty { it.name },
            xtreamServer = XtreamUrls.normalizeServer(creds.server),
            xtreamUser = creds.username.trim(),
            xtreamPass = creds.password,
            preferHls = preferHls ?: it.preferHls,
            userAgent = if (userAgent == null) it.userAgent else userAgent.blankToNull(),
        )
    }

    private suspend fun edit(id: Long, change: (PlaylistEntity) -> PlaylistEntity) {
        val p = db.playlists().get(id) ?: return
        val next = change(p).copy(lastError = null)
        db.withTransaction {
            if (isPortal(p) && (p.url != next.url || p.xtreamUser != next.xtreamUser || p.xtreamPass != next.xtreamPass ||
                p.userAgent != next.userAgent || p.loadMovies != next.loadMovies || p.loadSeries != next.loadSeries)) {
                portalSchedule.clear(id)
                snapshots.clear(id)
            }
            db.playlists().update(next)
        }
    }

    /** Playlist first, then its guide. Guide failures are recorded per source and never fail the playlist. */
    fun sync(playlistId: Long): Flow<SyncProgress> = channelFlow {
        send(SyncProgress.Channels(0))
        syncLock.withLock {
            try {
                playlistSyncer.sync(playlistId) { trySend(SyncProgress.Channels(it)) }
                if (db.playlists().get(playlistId)?.type != PlaylistType.VPORTAL) {
                    send(SyncProgress.Guide(0))
                    epgSyncer.syncForPlaylist(playlistId) { trySend(SyncProgress.Guide(it)) }
                }
                send(SyncProgress.Done)
                EventLog.note("Playlist", "$playlistId loaded")
                syncLibraryLater(playlistId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                EventLog.note("Playlist", "$playlistId failed: ${e.message ?: e.javaClass.simpleName}")
                send(SyncProgress.Failed(e.message ?: "Sync failed"))
            }
        }
    }

    /** Why a playlist's films or series last failed to load, by playlist. */
    val libraryProblems: kotlinx.coroutines.flow.StateFlow<Map<Long, String>> =
        librarySyncer?.problems ?: kotlinx.coroutines.flow.MutableStateFlow(emptyMap())

    /** Loads Movies & Series again in the background (the empty tab's Try again). */
    fun reloadLibrary(playlistId: Long) = syncLibraryLater(playlistId, forceFull = true)
    fun retryLibrary(playlistId: Long) = syncLibraryLater(playlistId, retryFullIfLocal = true)

    private val _libraryLoading = kotlinx.coroutines.flow.MutableStateFlow<Set<Long>>(emptySet())
    val libraryLoading: kotlinx.coroutines.flow.StateFlow<Set<Long>> = _libraryLoading
    /** Actual imports, including scheduled updates that bypass the manual reload queue. */
    val libraryImporting: kotlinx.coroutines.flow.StateFlow<Set<Long>> =
        librarySyncer?.active ?: kotlinx.coroutines.flow.MutableStateFlow(emptySet())

    /** Existing Stalker accounts may never have had a VOD sync before this app upgrade. */
    suspend fun loadStalkerLibraryIfEmpty(playlistId: Long) {
        val p = db.playlists().get(playlistId) ?: return
        if (!p.enabled || (!p.loadMovies && !p.loadSeries) || playlistId in libraryImporting.value) return
        if (!isPortal(p)) return
        val light = onDemandEnabled()
        if ((light || db.vod().libraryCount(playlistId).first() == 0) &&
            portalSchedule.mode(p.id, clock(), summaryOnly = light) != PortalRefreshSchedule.Mode.SKIP) {
            syncLibraryLater(playlistId, automatic = true)
        }
    }

    private fun syncLibraryLater(playlistId: Long, forceFull: Boolean = false, automatic: Boolean = false, retryFullIfLocal: Boolean = false) {
        if (librarySyncer == null) return
        val owner = scope ?: return
        synchronized(_libraryLoading) {
            if (playlistId in _libraryLoading.value) return
            _libraryLoading.value = _libraryLoading.value + playlistId
        }
        owner.launch {
            try { syncLock.withLock { refreshLibrary(playlistId, manual = !automatic, forceFull = forceFull || (retryFullIfLocal && !onDemandEnabled())) } }
            finally {
                synchronized(_libraryLoading) { _libraryLoading.value = _libraryLoading.value - playlistId }
            }
        }
    }

    private fun isPortal(p: PlaylistEntity) = p.type == PlaylistType.STALKER || p.type == PlaylistType.VPORTAL
    private fun hasPortalLibrary(p: PlaylistEntity) = isPortal(p) && p.enabled && (p.loadMovies || p.loadSeries)

    /** Caller holds syncLock. Automatic work respects a per-source cooldown and records successful
     * full traversals separately from sampled checks. No parallel catalogue imports across sources. */
    private suspend fun refreshLibrary(id: Long, manual: Boolean, forceFull: Boolean = false,
                                       atStart: Boolean = false) {
        val syncer = librarySyncer ?: return
        val p = db.playlists().get(id) ?: return
        if (!p.enabled) return
        if (!isPortal(p)) {
            try { syncer.sync(id) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
            return
        }
        val light = onDemandEnabled()
        // On-demand mode retains user data even if both VOD types are switched off.
        if (light && !p.loadMovies && !p.loadSeries) return
        // Explicit load-flag changes still clear disabled tables in the old local mode.
        if (!p.loadMovies && !p.loadSeries) {
            if (manual) {
                try { syncer.sync(id) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                portalSchedule.clear(id)
            }
            return
        }
        val mode = if (!manual && !forceFull) automaticPortalMode(p, clock(), atStart)
            else portalSchedule.mode(id, clock(), manual, forceFull, summaryOnly = light)
        if (mode == PortalRefreshSchedule.Mode.SKIP) return
        if (light && !forceFull) {
            portalSchedule.started(id, clock())
            EventLog.note("VOD schedule", "playlist=$id mode=SUMMARY atStart=$atStart")
            if (refreshPortalSummaryLocked(p)) portalSchedule.succeeded(id, clock(), full = false)
            return
        }
        val full = mode == PortalRefreshSchedule.Mode.FULL
        val state = portalSchedule.state(id)
        val reason = when {
            forceFull -> "forced"
            full && state.full == 0L -> "missing-baseline"
            full -> "reconciliation-due"
            manual -> "manual-check"
            else -> "daily-check"
        }
        EventLog.note("VOD schedule", "playlist=$id mode=$mode reason=$reason atStart=$atStart")
        portalSchedule.started(id, clock())
        try {
            syncer.sync(id, full = full, preserveDisabled = light)
            portalSchedule.succeeded(id, clock(), full)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* LibrarySyncer reports the failure; retry after cooldown. */ }
    }

    /** Existing local libraries never trigger a full traversal merely on app startup.
     * Do not manufacture a completed baseline: the next periodic pass still owes a full scan.
     * An empty catalogue may load immediately. */
    private suspend fun automaticPortalMode(p: PlaylistEntity, now: Long, atStart: Boolean): PortalRefreshSchedule.Mode {
        val mode = portalSchedule.mode(p.id, now, summaryOnly = onDemandEnabled())
        if (atStart && mode == PortalRefreshSchedule.Mode.FULL && db.vod().libraryCount(p.id).first() > 0) {
            return PortalRefreshSchedule.Mode.SKIP
        }
        return mode
    }

    internal suspend fun vportalCategorySnapshot(playlistId: Long): app.tiviate.data.catalog.VodCategorySnapshot? =
        withContext(Dispatchers.IO) {
            val p = db.playlists().get(playlistId) ?: return@withContext null
            if (!isPortal(p)) return@withContext null
            app.tiviate.data.catalog.VodCategorySnapshotStore(db).read(playlistId)
        }

    /** Read-only title identity resolution. The screen retains the handle only on its back stack. */
    internal suspend fun previewRemoteVod(session: RemoteVodSession, entry: VodCatalogEntry.Title): RemoteVodSelection =
        session.select(entry, persist = false)

    /** Serialize durable materialization with imports, edits and deletion; recheck identity at action time. */
    internal suspend fun persistRemoteVod(handle: RemoteTitleHandle): RemoteVodSelection? {
        if (!syncLock.tryLock()) return null
        try {
            return db.withTransaction {
                val current = handle.session.select(handle.entry, persist = false)
                if (!handle.selection.sameTitle(current)) return@withTransaction null
                val playlistId = when (current) {
                    is RemoteVodSelection.Movie -> current.row.playlistId
                    is RemoteVodSelection.Series -> current.row.playlistId
                    else -> return@withTransaction null
                }
                val prefix = if (handle.entry.kind == VodCatalogKind.SERIES) "scat:" else "mcat:"
                val hidden = db.vod().markKeys(playlistId, LibraryRepository.HIDDEN_GROUP)
                    .filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
                val path = handle.entry.categoryPath
                if (hidden.any { path == null || path == it || path.startsWith("$it / ") })
                    return@withTransaction null
                handle.session.select(handle.entry, persist = true).takeIf { current.sameTitle(it) }
            }
        } finally { syncLock.unlock() }
    }

    /** Caller holds syncLock. No full import fallback; preserve the last summary on failure. */
    private suspend fun refreshPortalSummaryLocked(p: PlaylistEntity): Boolean = withContext(Dispatchers.IO) {
        if (!hasPortalLibrary(p)) return@withContext false
        val snapshot = try {
            kotlinx.coroutines.withTimeoutOrNull(120_000L) {
                if (p.type == PlaylistType.VPORTAL) {
                    val connection = app.tiviate.data.vportal.VPortalLink.of(p.url, p.xtreamPass)
                        ?: return@withTimeoutOrNull null
                    app.tiviate.data.vportal.VPortalClient(connection, http).categorySnapshot(clock)
                } else app.tiviate.data.stalker.StalkerCategorySummary(summaryStalker).read(p, clock)
            } ?: return@withContext false
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            // A provider's own timeout is a failed refresh, not cancellation of the worker.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            EventLog.note("VOD schedule", "playlist=${p.id} summary timed out; previous counts kept")
            return@withContext false
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            EventLog.note("VOD schedule", "playlist=${p.id} summary failed; previous counts kept")
            return@withContext false
        }
        db.withTransaction {
            val current = db.playlists().get(p.id)
            if (current == null || !current.enabled || current.type != p.type ||
                current.url != p.url || current.xtreamPass != p.xtreamPass || current.xtreamUser != p.xtreamUser ||
                current.userAgent != p.userAgent || current.loadMovies != p.loadMovies ||
                current.loadSeries != p.loadSeries) return@withTransaction false
            snapshots.write(p.id, snapshot)
            EventLog.note("VOD schedule", "playlist=${p.id} summary saved categories=${snapshot.categories.size}")
            true
        }
    }

    /** Manual lightweight refresh for either portal. Does not wait behind full imports. */
    internal suspend fun refreshVPortalCategorySnapshot(playlistId: Long): Boolean {
        if (!syncLock.tryLock()) return false
        try {
            val p = db.playlists().get(playlistId) ?: return false
            if (!hasPortalLibrary(p)) return false
            val result = refreshPortalSummaryLocked(p)
            if (result && onDemandEnabled()) portalSchedule.succeeded(p.id, clock(), full = false)
            return result
        } finally { syncLock.unlock() }
    }

    /** Manual read-only diagnostic; never queue behind an active full import. */
    suspend fun diagnoseVPortal(playlistId: Long, extended: Boolean = false): Boolean {
        if (!syncLock.tryLock()) {
            EventLog.note("VPortal probe", "playlist=$playlistId skipped: synchronization busy")
            return false
        }
        try {
            return withContext(Dispatchers.IO) {
                val p = db.playlists().get(playlistId) ?: return@withContext false
                if (p.type != PlaylistType.VPORTAL || !p.enabled) return@withContext false
                val connection = app.tiviate.data.vportal.VPortalLink.of(p.url, p.xtreamPass) ?: return@withContext false
                val maxRequests = if (extended) 32 else 7
                EventLog.note("VPortal probe", "playlist=$playlistId begin extended=$extended (max $maxRequests requests, no retries)")
                val client = app.tiviate.data.vportal.VPortalClient(connection, http)
                val lines = if (extended) client.diagnoseExtended() else client.diagnose()
                lines.forEach { EventLog.note("VPortal probe", "playlist=$playlistId $it") }
                true
            }
        } finally { syncLock.unlock() }
    }

    suspend fun refreshGuide(playlistId: Long) = syncLock.withLock { epgSyncer.syncForPlaylist(playlistId) }

    /** The guide update running now (any of them: Settings, the daily one, a playlist's), null when none. */
    val guideProgress get() = epgSyncer.progress

    /** The playlist's channels only (a restore applies its channel choices to them; the guide can come later). */
    suspend fun syncChannels(playlistId: Long) = syncLock.withLock { playlistSyncer.sync(playlistId) {} }

    /** After a restore: each playlist's guide and Movies & Series, in the background. */
    fun loadGuidesAndLibraries() {
        scope?.launch { for (p in db.playlists().all()) { runCatching { refreshGuide(p.id) }; syncLibraryLater(p.id) } }
    }

    @Volatile private var guideLastsUntil = 0L

    /**
     * Providers often publish the guide one day at a time. When what is stored ends within 3 hours,
     * fetch it again вЂ” at most once an hour вЂ” so tomorrow appears as soon as the provider has it.
     */
    suspend fun refreshGuideIfRunningOut(playlistId: Long): Boolean {
        val now = clock()
        // Finding the guide's end scans the whole programme table; once it is known to last, skip until then.
        if (now < guideLastsUntil) return false
        val latest = db.epg().latestStop() ?: return false
        if (latest > now + 3 * 3_600_000L) { guideLastsUntil = latest - 3 * 3_600_000L; return false }
        val lastUpdate = db.epg().sourcesFor(playlistId).mapNotNull { it.lastSyncAt }.maxOrNull() ?: 0L
        if (now - lastUpdate < 3_600_000L) return false
        runCatching { refreshGuide(playlistId) }
        return true
    }

    val epgSources = db.epg().observeSources()

    suspend fun addEpgSource(url: String): Long {
        val clean = url.trim()
        val name = clean.substringAfter("://").substringBefore('/').ifBlank { "Guide" }
        val priority = (db.epg().observeSources().first().filter { it.origin == EpgOrigin.MANUAL }.maxOfOrNull { it.priority } ?: -1) + 1
        return db.epg().insertSource(EpgSourceEntity(url = clean, name = name, origin = EpgOrigin.MANUAL, priority = priority))
    }

    suspend fun renameEpgSource(id: Long, name: String) {
        val clean = name.trim().takeIf { it.isNotEmpty() } ?: return
        db.epg().source(id)?.let { db.epg().updateSource(it.copy(name = clean)) }
    }

    /**
     * Turns a guide source off or on, also the playlist's own (GitHub #54: its guide kept the channels from the one
     * the viewer added). The channels are linked again at once; an updated guide follows on the next update.
     */
    suspend fun setEpgSourceEnabled(id: Long, enabled: Boolean, loose: Boolean = false, idOnly: Boolean = false) {
        db.epg().source(id)?.let { db.epg().updateSource(it.copy(enabled = enabled)) }
        relinkGuides(loose, idOnly)
    }

    /** Moves an added guide link one place up or down: when two links have the same channel, the higher one wins. */
    suspend fun moveEpgSource(id: Long, up: Boolean) {
        val manual = db.epg().observeSources().first().filter { it.origin == EpgOrigin.MANUAL }.toMutableList()
        val i = manual.indexOfFirst { it.id == id }
        val j = if (up) i - 1 else i + 1
        if (i < 0 || j !in manual.indices) return
        java.util.Collections.swap(manual, i, j)
        db.withTransaction { manual.forEachIndexed { k, s -> db.epg().setSourcePriority(s.id, k) } }
    }

    /** "Clear guide data": every programme goes and the guide loads again from scratch. */
    suspend fun clearGuide(playlistId: Long) = syncLock.withLock {
        val sources = db.epg().observeSources().first()
        db.withTransaction { sources.forEach { db.epg().deleteProgrammes(it.id) } }
        sources.forEach { s -> db.epg().source(s.id)?.let { db.epg().updateSource(it.copy(lastSyncAt = null)) } }
        epgSyncer.syncForPlaylist(playlistId)
    }

    suspend fun deleteEpgSource(id: Long) {
        db.withTransaction {
            db.epg().deleteProgrammes(id)
            db.epg().deleteChannels(id)
            db.epg().deleteSource(id)
        }
    }

    suspend fun channelCount(playlistId: Long): Int = db.channels().count(playlistId)

    /** "Turn off": the playlist stays with its channels but is not updated, offered for switching or used as a backup. */
    suspend fun setEnabled(playlistId: Long, on: Boolean) = db.playlists().setEnabled(playlistId, on)

    /** Moves a playlist one place up or down in Settings and in the playlist switcher. */
    suspend fun move(playlistId: Long, up: Boolean) = db.withTransaction {
        val list = db.playlists().all().toMutableList()
        val i = list.indexOfFirst { it.id == playlistId }
        val j = if (up) i - 1 else i + 1
        if (i < 0 || j !in list.indices) return@withTransaction
        java.util.Collections.swap(list, i, j)
        // Negative positions: playlists added later (position 0) still come last.
        list.forEachIndexed { k, p -> db.playlists().setSortIndex(p.id, k - list.size) }
    }

    suspend fun clearHistory(playlistId: Long) = db.history().clear(playlistId)

    suspend fun syncAll() = syncLock.withLock {
        val enabled = db.playlists().all().filter { it.enabled }
        val live = enabled.filter { it.type != PlaylistType.VPORTAL }.map { it.id }
        for (id in live) runCatching { playlistSyncer.sync(id) }
        if (live.isNotEmpty()) runCatching { epgSyncer.syncPlaylists(live) } // shared guide links download once
        for (p in enabled) refreshLibrary(p.id, manual = true)
    }

    /**
     * The scheduled update (background job, and once when Tiviate starts): playlists that are due
     * under [mode], then the guide. At start the guide only updates when [guideOnStart] is on and it
     * is over an hour old, or when a playlist was just reloaded.
     */
    suspend fun scheduledUpdate(mode: PlaylistUpdate, atStart: Boolean, guideOnStart: Boolean) = syncLock.withLock {
        val enabled = db.playlists().all().filter { it.enabled }
        val now = clock()
        val due = enabled.filter { it.type != PlaylistType.VPORTAL && SyncScheduler.playlistDue(mode, it.lastSyncAt, now, atStart, appUpdatedAt()) }
        for (p in due) runCatching { playlistSyncer.sync(p.id) }
        val live = enabled.filter { it.type != PlaylistType.VPORTAL && it.loadLive }
        if (live.isNotEmpty() && (!atStart || due.isNotEmpty() || SyncScheduler.shouldSyncOnStart(guideOnStart, oldestGuideUpdate(live), now))) {
            runCatching { epgSyncer.syncPlaylists(live.map { it.id }) } // shared guide links download once
        }
        for (p in due.filterNot(::isPortal)) refreshLibrary(p.id, manual = false)
        // At most one full portal reconciliation per automatic worker pass, oldest attempted first.
        // Quick checks for other sources run before the long full scan.
        val portals = enabled.filter(::hasPortalLibrary).sortedBy { portalSchedule.state(it.id).attempt }
        val plans = portals.map { it to automaticPortalMode(it, clock(), atStart) }
        for ((p, plan) in plans) if (plan == PortalRefreshSchedule.Mode.QUICK) refreshLibrary(p.id, manual = false, atStart = atStart)
        plans.firstOrNull { it.second == PortalRefreshSchedule.Mode.FULL }?.let { refreshLibrary(it.first.id, manual = false, atStart = atStart) }
    }

    /** Is there anything for the start-up update to do? */
    suspend fun needsStartSync(mode: PlaylistUpdate, guideOnStart: Boolean): Boolean {
        val enabled = db.playlists().all().filter { it.enabled }
        val now = clock()
        return enabled.any { it.type != PlaylistType.VPORTAL && SyncScheduler.playlistDue(mode, it.lastSyncAt, now, atStart = true, appUpdatedAt()) } ||
            (librarySyncer != null && enabled.filter(::hasPortalLibrary).any { automaticPortalMode(it, now, atStart = true) != PortalRefreshSchedule.Mode.SKIP }) ||
            (enabled.any { it.type != PlaylistType.VPORTAL && it.loadLive } && SyncScheduler.shouldSyncOnStart(guideOnStart, oldestGuideUpdate(enabled.filter { it.type != PlaylistType.VPORTAL && it.loadLive }), now))
    }

    /** When the least recently updated guide source of these playlists was updated; null if one never was. */
    private suspend fun oldestGuideUpdate(playlists: List<PlaylistEntity>): Long? {
        val sources = playlists.flatMap { db.epg().sourcesFor(it.id) }.filter { it.enabled }
        if (sources.isEmpty()) return playlists.minOfOrNull { it.lastSyncAt ?: return null }
        return sources.minOf { it.lastSyncAt ?: return null }
    }

    /** Restore configuration between imports, including the global DataStore policy.
     * The supplied reload runs under our lock, so it must not acquire it again. */
    internal suspend fun restoreBackup(restore: suspend (suspend (Long) -> Unit) -> Unit) = syncLock.withLock {
        try { restore { id -> playlistSyncer.sync(id) {} } }
        finally { portalSchedule.clearAll() }
    }

    /** Restored playlists may reuse IDs; timestamps from the previous library are no longer valid. */
    fun resetPortalRefreshSchedule() = portalSchedule.clearAll()

    suspend fun delete(playlistId: Long) = syncLock.withLock {
        portalSchedule.clear(playlistId)
        db.withTransaction {
            db.epg().autoSource(playlistId)?.let { src ->
                db.epg().deleteProgrammes(src.id)
                db.epg().deleteChannels(src.id)
                db.epg().deleteSource(src.id)
            }
            db.channels().deleteAll(playlistId)
            db.vod().deleteMovies(playlistId)
            db.vod().deleteSeries(playlistId)
            db.vod().clearProgress(playlistId)
            db.vod().clearMarks(playlistId)
            db.vod().clearPrefs(playlistId)
            snapshots.clear(playlistId)
            db.vod().deleteCached(app.tiviate.data.catalog.PortalOnDemandStore.KIND, playlistId.toString())
            db.organise().clearMembersOfPlaylist(playlistId)
            db.organise().clearCustomGroups(playlistId)
            db.organise().clearGroupPrefs(playlistId)
            db.favorites().clear(playlistId)
            db.history().clear(playlistId)
            db.playlists().delete(playlistId)
        }
    }

    suspend fun xtreamAccount(playlistId: Long): XtreamAccount? = withContext(Dispatchers.IO) {
        val p = db.playlists().get(playlistId)?.takeIf { it.type == PlaylistType.XTREAM } ?: return@withContext null
        val creds = XtreamCredentials(p.xtreamServer.orEmpty(), p.xtreamUser.orEmpty(), p.xtreamPass.orEmpty())
        runCatching { http.getOrThrow(XtreamUrls.api(creds), p.userAgent, "Account").use { XtreamJson.account(it.body.source()) } }.getOrNull()
    }

    private fun String?.blankToNull() = this?.trim()?.takeIf { it.isNotEmpty() }
}
