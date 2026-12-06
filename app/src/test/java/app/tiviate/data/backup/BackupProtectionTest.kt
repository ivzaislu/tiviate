package app.tiviate.data.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupProtectionTest {
    private val json = """{"app":"Tiviate","format":1,"tables":{"playlist":[{"xtreamPass":"test-secret-only"}]}}"""
    private val password = "test backup password"

    @Test fun encryptedBackupsArePortableAndRandomized() = runBlocking {
        val one = BackupProtection.seal(json, password)
        val two = BackupProtection.seal(json, password)
        assertTrue(BackupProtection.isProtected(one))
        assertFalse(one.contains("test-secret-only"))
        assertNotEquals(one, two)
        assertEquals(json, BackupProtection.open(one, password))
        assertEquals(json, BackupProtection.open(two, password))
    }

    @Test fun incorrectPasswordAndTamperingAreRejected() = runBlocking {
        val sealed = BackupProtection.seal(json, password)
        assertTrue(runCatching { BackupProtection.open(sealed, "wrong backup password") }.isFailure)
        val root = JSONObject(sealed)
        val text = root.getString("ciphertext")
        root.put("ciphertext", (if (text[0] == 'A') "B" else "A") + text.substring(1))
        assertTrue(runCatching { BackupProtection.open(root.toString(), password) }.isFailure)
    }

    @Test fun oldLocalBackupsRemainReadableButAreNotExportedOverPhone() = runBlocking {
        assertEquals(json, BackupProtection.open(json, ""))
        assertTrue(runCatching { BackupProtection.open(json, password, allowLegacy = false) }.isFailure)
        assertTrue(runCatching { BackupProtection.seal(json, "1234") }.isFailure)
    }
}
