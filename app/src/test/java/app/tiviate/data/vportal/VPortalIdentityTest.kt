package app.tiviate.data.vportal

import app.tiviate.data.stalker.StalkerLibrary
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class VPortalIdentityTest {
    private val old = "a".repeat(64)
    private val moved = "b".repeat(64)
    private val duplicate = "c".repeat(64)
    private val route = """{"cmd":"play","fid":"movie-7"}"""
    private val aliases = VPortalIdentity.aliases(JSONObject("""{"fid":"movie-7","request":$route}"""))
    private val stored = VPortalIdentity.Stored(77L, old, """{"request":$route}""")

    @Test fun legacyIdentityIsPreservedAcrossAnUnambiguousMoveAndNextRefresh() {
        val index = VPortalIdentity.Index(listOf(stored), false)
        assertNull(index.offer(moved, aliases))
        assertEquals(77L, index.finish(moved, aliases))
        val next = VPortalIdentity.Index(listOf(stored.copy(portalId = VPortalIdentity.encode(moved, aliases))), false)
        assertEquals(77L, next.offer(moved, aliases))
    }

    @Test fun overlappingCategoriesAreNotMerged() {
        val index = VPortalIdentity.Index(listOf(stored), false)
        assertNull(index.offer(moved, aliases))
        assertEquals(77L, index.offer(old, aliases))
        assertNotEquals(77L, index.finish(moved, aliases))
    }

    @Test fun ambiguousMovesDoNotStealOldKey() {
        val index = VPortalIdentity.Index(listOf(stored), false)
        assertNull(index.offer(moved, aliases))
        assertNull(index.offer(duplicate, aliases))
        assertNotEquals(77L, index.finish(moved, aliases))
        assertNotEquals(77L, index.finish(duplicate, aliases))
    }

    @Test fun legacyDirectRowsUpgradeInPlaceWithoutGuessing() {
        val direct = stored.copy(portalCommand = """{"container":{"cmd":"films"},"identity":"$old"}""")
        val index = VPortalIdentity.Index(listOf(direct), false)
        assertEquals(77L, index.offer(old, aliases))
        val upgraded = VPortalIdentity.Index(listOf(direct.copy(portalId = VPortalIdentity.encode(old, aliases))), false)
        assertNull(upgraded.offer(moved, aliases))
        assertEquals(77L, upgraded.finish(moved, aliases))
    }
}
