package app.tiviate

import android.content.Context
import android.net.Uri
import android.util.Xml
import app.tiviate.data.ChannelRepository
import app.tiviate.data.PlaylistRepository
import app.tiviate.data.SettingsStore
import app.tiviate.data.db.TiviateDatabase
import app.tiviate.data.sync.EpgSyncer
import app.tiviate.data.sync.HttpClients
import app.tiviate.data.sync.PlaylistSyncer
import app.tiviate.player.PlayerController
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

/** Hand-wired app-wide dependencies. Created once by [TiviateApp]; everything is lazy so startup stays cheap. */
class AppGraph(context: Context) {
    private val appContext = context.applicationContext

    val db: TiviateDatabase by lazy { TiviateDatabase.create(appContext) }
    val http: OkHttpClient by lazy { HttpClients.create() }
    val settings: SettingsStore by lazy { SettingsStore.create(appContext) }
    val appScope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            // e.g. storage full while saving watch history: log it, keep playing.
            kotlinx.coroutines.CoroutineExceptionHandler { _, e -> android.util.Log.w("Tiviate", app.tiviate.data.Logs.clean("Background task failed: " + e.stackTraceToString())) },
    )
    val channels: ChannelRepository by lazy { ChannelRepository(db, sortSetting = settings.settings.map { it.channelSort }, favoritesSort = settings.settings.map { it.favoritesSort }, repeatsAsSources = settings.settings.map { it.repeatsAsSources }, plainNames = settings.settings.map { it.plainChannelNames }) }
    /** Long press of Back: return to fullscreen from anywhere (TiviMate's "Long Back"). */
    /** A channel picked on the TV home screen (playlist id, channel key), until the app opens it. */
    val openChannel = kotlinx.coroutines.flow.MutableStateFlow<Pair<Long, String>?>(null)
    /** A film or episode picked in the home screen's Watch Next row (playlist id, item key): its page opens. */
    val openTitle = kotlinx.coroutines.flow.MutableStateFlow<Pair<Long, String>?>(null)
    /** A programme reminder that is due while the app is on screen. */
    val reminderDue = kotlinx.coroutines.flow.MutableStateFlow<app.tiviate.data.Reminder?>(null)
    /** A backup file opened from a file manager: Tiviate asks whether to restore it. */
    val restoreRequest = kotlinx.coroutines.flow.MutableStateFlow<android.net.Uri?>(null)
    /** "Who's watching?" is open (Settings → Profiles: at start and from the side menu). */
    val askProfile = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** Sports → Watch in multi-view: the game's channel for the tile beside the one on screen (taken once). */
    val multiViewExtra = kotlinx.coroutines.flow.MutableStateFlow<app.tiviate.data.db.ChannelEntity?>(null)
    val longBack = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Movies & Series (Xtream). */
    val library: app.tiviate.data.LibraryRepository by lazy { app.tiviate.data.LibraryRepository(db, http, stalker) }
    val profiles: app.tiviate.data.Profiles by lazy { app.tiviate.data.Profiles(db, settings) }
    val meta: app.tiviate.data.MetaRepository by lazy {
        val version = runCatching { appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName }.getOrNull() ?: "1"
        app.tiviate.data.MetaRepository(db, http, settings, "Tiviate v$version")
    }

    /** Scores and fixtures from ESPN, only once the viewer turns them on (Settings → Sports). */
    val scores: app.tiviate.data.SportsScores by lazy { app.tiviate.data.SportsScores(db, http, settings,
        guideVersion = { channels.guideVersion().first() }, cacheDir = appContext.noBackupFilesDir.resolve("sports-v1")) }

    internal val sportsCatalog by lazy {
        app.tiviate.data.SportsCatalog(db, settings, scores, { channels.guideVersion().first() },
            appContext.noBackupFilesDir.resolve("sports-v1"), { playlists.sportsSyncBusy }, appContext)
    }

    internal val sportsCards by lazy {
        app.tiviate.data.SportsCardsRepository(db, settings, sportsCatalog, scores,
            appContext.noBackupFilesDir.resolve("sports-v1"), { playlists.sportsSyncBusy }, appContext)
    }

    /** Stalker portals; their channels' links are made at play time, on the player's loading thread. */
    val stalker: app.tiviate.data.stalker.StalkerPortal by lazy { app.tiviate.data.stalker.StalkerPortal(http) }

    /** Resolve on an IO/loading thread, not on the UI. Never cache the returned portal token. */
    fun resolveStalkerLink(link: String): String? {
        val vod = app.tiviate.data.stalker.StalkerLinks.parseVod(link)
        val live = if (vod == null) app.tiviate.data.stalker.StalkerLinks.parse(link) else null
        val playlistId = vod?.playlistId ?: live?.first ?: return null
        val p = kotlinx.coroutines.runBlocking { db.playlists().get(playlistId) } ?: return null
        if (p.type != app.tiviate.data.db.PlaylistType.STALKER) return null
        val url = p.url ?: return null
        val mac = p.xtreamUser ?: return null
        return if (vod != null) stalker.vodLink(url, mac, vod.command, p.userAgent, vod.episode)
        else stalker.link(url, mac, requireNotNull(live).second, p.userAgent)
    }

    fun resolveVPortalLink(link: String): String? {
        val ref = app.tiviate.data.vportal.VPortalLinks.parse(link) ?: return null
        val p = kotlinx.coroutines.runBlocking { db.playlists().get(ref.playlistId) } ?: return null
        if (p.type != app.tiviate.data.db.PlaylistType.VPORTAL) return null
        return app.tiviate.data.vportal.VPortalLibrary(http).resolve(p, ref.locator)
    }

    val player: PlayerController by lazy {
        app.tiviate.data.stalker.StalkerLinks.resolve = ::resolveStalkerLink
        app.tiviate.data.vportal.VPortalLinks.resolve = ::resolveVPortalLink
        PlayerController(appContext, http, settings, channels, appScope)
    }

    val playlists: PlaylistRepository by lazy {
        PlaylistRepository(
            db = db,
            http = http,
            playlistSyncer = PlaylistSyncer(db, http, openLocal = ::openLocal, skipHiddenGroups = { settings.settings.first().skipHiddenGroups }, oneNumberForRepeats = { settings.settings.first().oneNumberForRepeats }, plainNames = { settings.settings.first().plainChannelNames }, looseGuideMatch = { settings.settings.first().looseGuideMatch }, guideIdOnly = { settings.settings.first().guideIdOnly }, stalker = stalker),
            epgSyncer = EpgSyncer(db, http, newPullParser = { Xml.newPullParser() }, pastDays = { settings.settings.first().epgPastDays }, descriptions = { settings.settings.first().guideDescriptions }, looseMatch = { settings.settings.first().looseGuideMatch }, idOnlyMatch = { settings.settings.first().guideIdOnly }, channelOffsets = { app.tiviate.data.GuideOffsets.decode(settings.settings.first().guideOffsets) }),
            librarySyncer = app.tiviate.data.sync.LibrarySyncer(db, http, stalker = stalker),
            scope = appScope,
            portalSchedule = app.tiviate.data.sync.PortalRefreshSchedule(appContext.getSharedPreferences("portal-refresh-v1", android.content.Context.MODE_PRIVATE)),
            summaryStalker = stalker,
            settingsStore = settings,
            appUpdatedAt = { appContext.packageManager.getPackageInfo(appContext.packageName, 0).lastUpdateTime },
            plainNames = { settings.settings.first().plainChannelNames },
        )
    }

    private fun openLocal(uri: String): InputStream =
        if (uri.startsWith("content://")) {
            requireNotNull(appContext.contentResolver.openInputStream(Uri.parse(uri))) { "Cannot open $uri" }
        } else {
            File(uri.removePrefix("file://")).inputStream()
        }
}
