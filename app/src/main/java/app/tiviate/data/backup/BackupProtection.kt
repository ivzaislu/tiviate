package app.tiviate.data.backup

import android.util.Base64
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Portable backups use a user-supplied password, not a device-bound Keystore key.
 * Format 1 remains readable for old local backups; all new exports are format 2.
 */
object BackupProtection {
    private const val FORMAT = 2
    private const val ITERATIONS = 600_000
    private const val ALGORITHM = "PBKDF2-HMAC-SHA256+A256GCM"
    private const val MAX_JSON = 64 * 1024 * 1024
    private val aad = "Tiviate backup v2;PBKDF2-HMAC-SHA256;600000;A256GCM".toByteArray(Charsets.UTF_8)
    private fun b64(value: ByteArray) = Base64.encodeToString(value, Base64.NO_WRAP)
    private fun un64(value: String) = Base64.decode(value, Base64.DEFAULT)

    fun validPassword(password: String): Boolean = password.length in 12..256

    fun isProtected(json: String): Boolean = runCatching {
        val root = JSONObject(json)
        root.optString("app") == "Tiviate" && root.optInt("format") == FORMAT && root.optString("protection") == ALGORITHM
    }.getOrDefault(false)

    private fun derive(password: String, salt: ByteArray): ByteArray {
        val chars = password.toCharArray()
        try {
            // PBKDF2WithHmacSHA256 is not guaranteed on Android 7 (minSdk 24).
            try {
                val spec = PBEKeySpec(chars, salt, ITERATIONS, 256)
                try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
                finally { spec.clearPassword() }
            } catch (_: java.security.NoSuchAlgorithmException) {
                val bytes = password.toByteArray(Charsets.UTF_8)
                try {
                    val mac = Mac.getInstance("HmacSHA256")
                    mac.init(SecretKeySpec(bytes, "HmacSHA256"))
                    // RFC 8018: a 32-byte derived key requires exactly one SHA-256 block.
                    var u = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
                    val result = u.copyOf()
                    repeat(ITERATIONS - 1) {
                        val next = mac.doFinal(u)
                        u.fill(0)
                        u = next
                        for (i in result.indices) result[i] = (result[i].toInt() xor u[i].toInt()).toByte()
                    }
                    u.fill(0)
                    return result
                } finally { bytes.fill(0) }
            }
        } finally { chars.fill('\u0000') }
    }

    suspend fun seal(json: String, password: String): String = withContext(Dispatchers.IO) {
        require(validPassword(password)) { "Use a backup password with at least 12 characters" }
        require(json.length <= MAX_JSON)
        val root = JSONObject(json)
        require(root.optString("app") == "Tiviate" && root.optInt("format") == 1) { "Invalid backup" }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val key = derive(password, salt)
        val plain = json.toByteArray(Charsets.UTF_8)
        try {
            require(plain.size <= MAX_JSON)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            JSONObject().put("app", "Tiviate").put("format", FORMAT).put("protection", ALGORITHM)
                .put("iterations", ITERATIONS).put("salt", b64(salt)).put("nonce", b64(nonce))
                .put("ciphertext", b64(cipher.doFinal(plain))).toString()
        } finally { key.fill(0); plain.fill(0) }
    }

    suspend fun open(json: String, password: String, allowLegacy: Boolean = true): String = withContext(Dispatchers.IO) {
        require(json.length <= (MAX_JSON.toLong() * 4 / 3 + 1024)) { "Backup too large" }
        val root = JSONObject(json)
        require(root.optString("app") == "Tiviate") { "Not a Tiviate backup" }
        if (root.optInt("format") == 1 && allowLegacy) return@withContext json
        require(root.optInt("format") == FORMAT && root.optString("protection") == ALGORITHM &&
            root.optInt("iterations") == ITERATIONS && validPassword(password)) { "Invalid backup or password" }
        val salt = un64(root.getString("salt"))
        val nonce = un64(root.getString("nonce"))
        val encrypted = un64(root.getString("ciphertext"))
        require(salt.size == 16 && nonce.size == 12 && encrypted.size in 16..(MAX_JSON + 16))
        val key = derive(password, salt)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            val plain = cipher.doFinal(encrypted)
            try {
                val decoded = plain.toString(Charsets.UTF_8)
                val inner = JSONObject(decoded)
                require(inner.optString("app") == "Tiviate" && inner.optInt("format") == 1) { "Invalid backup" }
                decoded
            } finally { plain.fill(0) }
        } catch (_: java.security.GeneralSecurityException) {
            throw IllegalArgumentException("Invalid backup or password")
        } finally { key.fill(0) }
    }
}
