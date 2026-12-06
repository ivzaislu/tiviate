package app.tiviate

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tiviate.data.db.EncryptedDatabase
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.ChannelEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.db.TiviateDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.SecureRandom

@RunWith(AndroidJUnit4::class)
class EncryptedDatabaseTest {
    @Test fun realRoomDatabaseSurvivesEncryptionWithoutPlaintextCredentials() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "test-encryption-${System.nanoTime()}.db"
        val file = context.getDatabasePath(name)
        val secret = "test-cabinet-secret-not-a-real-key"
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        System.loadLibrary("sqlcipher")
        try {
            val plain = Room.databaseBuilder(context, TiviateDatabase::class.java, name).build()
            val id = try {
                val pid = plain.playlists().insert(PlaylistEntity(name = "VPortal", type = PlaylistType.VPORTAL,
                    url = "https://example.test/", xtreamPass = secret, loadLive = false))
                val live = plain.playlists().insert(PlaylistEntity(name = "Live", type = PlaylistType.M3U_URL,
                    url = "https://example.test/list"))
                plain.channels().insertAll(listOf(ChannelEntity(
                    playlistId = live, stableKey = "fts-test", number = 1, name = "Migration News",
                    groupName = "News", logoUrl = null, streamUrl = "https://example.test/live.ts",
                    tvgId = null, tvgName = null, userAgent = null, referrer = null, epgRef = null,
                    logoFallback = null, catchupDays = null, sortIndex = 0, syncStamp = 1
                )))
                val found = plain.channels().search(live, "Migration")
                assertEquals(1, found.size)
                pid
            } finally { plain.close() }
            assertTrue(file.readBytes().toString(Charsets.ISO_8859_1).contains(secret))
            EncryptedDatabase.migratePlaintext(file, key)
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(secret))
            assertFalse(file.readBytes().take(16).toByteArray().contentEquals("SQLite format 3\u0000".toByteArray()))
            val encrypted = Room.databaseBuilder(context, TiviateDatabase::class.java, name)
                .openHelperFactory(net.zetetic.database.sqlcipher.SupportOpenHelperFactory(key)).build()
            try {
                assertEquals(secret, encrypted.playlists().get(id)?.xtreamPass)
                val live = encrypted.playlists().all().single { it.name == "Live" }.id
                val found = encrypted.channels().search(live, "Migration").single()
                assertEquals("Migration News", found.name)
                // Triggers exported with the virtual table must still update its token index.
                encrypted.channels().setName(found.id, "Renamed Sports", true)
                assertTrue(encrypted.channels().search(live, "Migration").isEmpty())
                assertEquals(found.id, encrypted.channels().search(live, "Renamed").single().id)
            } finally { encrypted.close() }
        } finally {
            key.fill(0)
            context.deleteDatabase(name)
        }
    }

    @Test fun failedExportDoesNotReplaceOriginalFile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.cacheDir, "invalid-encryption-${System.nanoTime()}.db")
        val original = "SQLite format 3\u0000invalid".toByteArray()
        try {
            file.writeBytes(original)
            System.loadLibrary("sqlcipher")
            assertTrue(runCatching { EncryptedDatabase.migratePlaintext(file, ByteArray(32)) }.isFailure)
            assertArrayEquals(original, file.readBytes())
        } finally { file.delete() }
    }
}
