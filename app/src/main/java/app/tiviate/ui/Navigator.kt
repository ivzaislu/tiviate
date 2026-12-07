package app.tiviate.ui

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.staticCompositionLocalOf
import app.tiviate.AppGraph
import app.tiviate.data.db.PlaylistType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.UUID

sealed interface Screen {
    data object Loading : Screen
    data object Welcome : Screen
    /** Adds a playlist, or edits the one with [editId]. */
    data class AddPlaylist(val type: PlaylistType, val editId: Long? = null) : Screen
    /** [isEdit]: reloading a playlist the viewer edited (it must never be deleted from here). */
    data class Syncing(val playlistId: Long, val isEdit: Boolean = false) : Screen
    data object Player : Screen
    data object Guide : Screen
    data object Search : Screen
    /** Sport on now and later today in the guide (Search's sports mode). */
    data object Sports : Screen
    data object Settings : Screen
    data class ManageChannels(val playlistId: Long, val category: app.tiviate.data.Category, val reorder: Boolean) : Screen
    data class ManageGroups(val playlistId: Long) : Screen
    /** Show or hide the groups of Movies ([series] false) or Series. */
    data class ManageLibraryGroups(val playlistId: Long, val series: Boolean) : Screen
    data object OptionCards : Screen
    /** Settings → Remote buttons. */
    data object RemoteButtonSettings : Screen
    /** Movies; the legacy route name is retained for existing shortcuts. */
    data object Library : Screen
    data object SeriesLibrary : Screen
    /** A Movies & Series row in full: a group ([category]), every title ([all]) or the newest films first ([newest]). */
    /** Someone from a title's cast (TMDB). */
    data class Person(val playlistId: Long, val personId: Long) : Screen
    data class LibraryAll(val series: Boolean, val category: String?, val all: Boolean, val newest: Boolean = false, val playlistId: Long? = null) : Screen
    data class MovieDetails(val playlistId: Long, val streamId: Long, val remote: app.tiviate.data.catalog.RemoteTitleHandle? = null) : Screen
    data class SeriesDetails(val playlistId: Long, val seriesId: Long, val remote: app.tiviate.data.catalog.RemoteTitleHandle? = null) : Screen
    data class VodPlayer(val item: app.tiviate.data.VodPlay) : Screen
    data object Recordings : Screen
    /** Up to four channels at once. */
    data object MultiView : Screen
}

/** In-memory state for a single visit; provider routes are never serialized. */
internal class NavigationEntry(val screen: Screen) {
    val id = UUID.randomUUID().toString()
    private class Retained(val key: Any, val scope: CoroutineScope, val value: Any)
    private val retained = mutableMapOf<String, Retained>()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> retain(slot: String, key: Any, create: (CoroutineScope) -> T): T {
        retained[slot]?.let { if (it.key == key) return it.value as T }
        retained.remove(slot)?.scope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val value = create(scope)
        retained[slot] = Retained(key, scope, value)
        return value
    }

    fun close() {
        retained.values.forEach { it.scope.cancel() }
        retained.clear()
    }
}

/** Back stack with a unique, disposable state owner for each visit. */
class Navigator(initial: Screen) {
    private val stack = mutableStateListOf(NavigationEntry(initial))
    internal val currentEntry: NavigationEntry get() = stack.last()
    internal val entryIds: List<String> get() = stack.map { it.id }

    val current: Screen get() = currentEntry.screen
    val canGoBack: Boolean get() = stack.size > 1
    val previous: Screen? get() = stack.getOrNull(stack.lastIndex - 1)?.screen

    fun push(screen: Screen) {
        if (current != screen) stack.add(NavigationEntry(screen))
    }

    /** Switch between the two library sections without stacking each switch on Back. */
    fun openLibrary(series: Boolean) {
        val target = if (series) Screen.SeriesLibrary else Screen.Library
        if (current == target) return
        if (current == Screen.Library || current == Screen.SeriesLibrary) {
            currentEntry.close()
            stack[stack.lastIndex] = NavigationEntry(target)
        } else push(target)
    }

    fun replaceAll(screen: Screen) {
        // Publish the replacement as one snapshot; readers must never see an empty stack.
        val removed = stack.toList()
        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
            stack.clear()
            stack.add(NavigationEntry(screen))
        }
        removed.forEach { it.close() }
    }

    fun back(): Boolean {
        if (stack.size <= 1) return false
        stack.removeAt(stack.lastIndex).close()
        return true
    }

    internal fun close() = stack.forEach { it.close() }
}

val LocalGraph = staticCompositionLocalOf<AppGraph> { error("AppGraph not provided") }
val LocalNavigator = staticCompositionLocalOf<Navigator> { error("Navigator not provided") }

/** False for a screen drawn underneath another (Settings over the guide): it must not take Back or focus. */
val LocalScreenActive = androidx.compose.runtime.compositionLocalOf { true }

/** Settings and the screens it opens (Remote buttons, Option cards, the group and channel managers). */
fun Screen.isPartOfSettings(): Boolean = this == Screen.Settings || this == Screen.RemoteButtonSettings || this == Screen.OptionCards ||
    this is Screen.ManageGroups || this is Screen.ManageChannels || this is Screen.ManageLibraryGroups
