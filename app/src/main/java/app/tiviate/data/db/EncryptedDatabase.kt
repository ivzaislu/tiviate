package app.tiviate.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase as PlainDatabase
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.util.AtomicFile
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper

/**
 * Full database encryption (including URLs containing embedded credentials).
 * SQLCipher uses a random key wrapped by Android Keystore. Never generate a replacement
 * key when an encrypted database exists. No plaintext fallback or destructive recovery.
 */
internal object EncryptedDatabase {
    private const val NAME = "tiviate.db"
    private const val ALIAS = "tiviate.database.wrap.v1"
    private val aad = "Tiviate database key v1".toByteArray(Charsets.UTF_8)
    private val header = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    private val noDelete = DatabaseErrorHandler { _, _ ->
        throw IllegalStateException("Encrypted database could not be read; data kept")
    }

    private fun isPlain(file: File): Boolean = file.exists() && file.length() >= header.size &&
        file.inputStream().use { input -> ByteArray(header.size).let { input.read(it) == it.size && it.contentEquals(header) } }

    private fun wrapKey(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create && !store.containsAlias(ALIAS)) { "Database wrapping key is unavailable; data kept" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }

    private fun databaseKey(context: Context, encryptedExists: Boolean): ByteArray {
        val envelope = AtomicFile(File(context.noBackupFilesDir, "tiviate-db-key.v1"))
        if (envelope.baseFile.exists() || File(envelope.baseFile.path + ".bak").exists()) {
            val bytes = envelope.readFully()
            check(bytes.size == 61 && bytes[0] == 1.toByte()) { "Invalid database key envelope; data kept" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, wrapKey(false), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            cipher.updateAAD(aad)
            return cipher.doFinal(bytes, 13, bytes.size - 13).also { check(it.size == 32) }
        }
        check(!encryptedExists) { "Encrypted database key is missing; data kept" }
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, wrapKey(true))
            cipher.updateAAD(aad)
            check(cipher.iv.size == 12)
            val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(secret)
            val stream = envelope.startWrite()
            try { stream.write(bytes); envelope.finishWrite(stream) }
            catch (e: Exception) { envelope.failWrite(stream); throw e }
            return secret
        } catch (e: Exception) {
            secret.fill(0)
            throw e
        }
    }

    /** Only delete our own disposable encrypted staging file; never the existing database. */
    private fun cleanStaging(file: File) {
        for (suffix in listOf("", "-wal", "-shm", "-journal")) {
            val part = File(file.path + suffix)
            check(!part.exists() || part.delete()) { "Could not clear encryption staging file" }
        }
    }

    private fun quoted(name: String) = "\"" + name.replace("\"", "\"\"") + "\""
    private fun scalar(db: SQLiteDatabase, query: String): Long = db.rawQuery(query, emptyArray<String>()).use {
        check(it.moveToFirst())
        it.getLong(0)
    }
    private fun objects(db: SQLiteDatabase, schema: String): Set<Pair<String, String>> =
        db.rawQuery("SELECT type,name FROM $schema.sqlite_master WHERE name NOT LIKE 'sqlite_%'", emptyArray<String>()).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) }
        }

    /**
     * Export to an encrypted sibling, verify schema objects, table counts and integrity.
     * Checkpoint the old WAL first. Rename atomically only after the new file is closed and synced.
     * An interrupted/failed export leaves the plaintext source in place for another attempt.
     */
    internal fun migratePlaintext(file: File, key: ByteArray) {
        check(isPlain(file)) { "Expected a plaintext database" }
        val staging = File(file.path + ".encrypting")
        cleanStaging(staging)
        try {
            val version = PlainDatabase.openDatabase(file.path, null, PlainDatabase.OPEN_READWRITE,
                android.database.DatabaseErrorHandler { throw IllegalStateException("Original database could not be read; data kept") }).use { old ->
                old.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c ->
                    check(c.moveToFirst() && c.getInt(0) == 0) { "Database is busy; encryption not started" }
                }
                old.version.also { check(it > 0) }
            }
            SQLiteDatabase.openOrCreateDatabase(staging, key, null, noDelete).use { out ->
                out.execSQL("ATTACH DATABASE ? AS plain KEY ''", arrayOf(file.absolutePath))
                try {
                    out.rawQuery("SELECT sqlcipher_export('main', 'plain')", emptyArray<String>()).use { c -> check(c.moveToFirst()) }
                    val appId = scalar(out, "PRAGMA plain.application_id")
                    out.execSQL("PRAGMA main.user_version = $version")
                    out.execSQL("PRAGMA main.application_id = $appId")
                } finally { out.execSQL("DETACH DATABASE plain") }
                out.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", emptyArray<String>()).use { c ->
                    check(c.moveToFirst() && c.getInt(0) == 0)
                }
            }
            check(staging.length() > 0 && !isPlain(staging)) { "Encrypted database was not created" }
            // sqlcipher_export writes virtual tables and triggers straight into sqlite_schema.
            // Their definitions are present on disk but the exporting connection has not loaded them.
            // Reopen before issuing any query against the exported virtual tables.
            SQLiteDatabase.openDatabase(staging.path, key, null, SQLiteDatabase.OPEN_READWRITE, noDelete, null).use { verified ->
                verified.execSQL("ATTACH DATABASE ? AS plain KEY ''", arrayOf(file.absolutePath))
                try {
                    val original = objects(verified, "plain")
                    check(objects(verified, "main") == original) { "Encrypted database schema differs; original kept" }
                    for ((type, name) in original) if (type == "table") {
                        val table = quoted(name)
                        check(scalar(verified, "SELECT COUNT(*) FROM main.$table") == scalar(verified, "SELECT COUNT(*) FROM plain.$table")) {
                            "Encrypted database row count differs; original kept"
                        }
                    }
                    check(scalar(verified, "PRAGMA main.user_version") == version.toLong())
                    check(scalar(verified, "PRAGMA main.application_id") == scalar(verified, "PRAGMA plain.application_id"))
                    // channel_fts is an external-content FTS4 index, not independent channel data.
                    // Rebuild from the copied channel table, then verify the actual token index.
                    if (("table" to "channel_fts") in original) {
                        verified.execSQL("INSERT INTO main.channel_fts(channel_fts) VALUES('rebuild')")
                        verified.execSQL("INSERT INTO main.channel_fts(channel_fts) VALUES('integrity-check')")
                        check(scalar(verified, "SELECT COUNT(*) FROM main.channel_fts") ==
                            scalar(verified, "SELECT COUNT(*) FROM main.channel"))
                    }
                    check(objects(verified, "main") == original) { "Encrypted database schema differs after index rebuild; original kept" }
                    verified.rawQuery("PRAGMA main.integrity_check", emptyArray<String>()).use { c ->
                        check(c.moveToFirst() && c.getString(0) == "ok" && !c.moveToNext()) { "Encrypted database integrity check failed; original kept" }
                    }
                } finally { verified.execSQL("DETACH DATABASE plain") }
                verified.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", emptyArray<String>()).use { c ->
                    check(c.moveToFirst() && c.getInt(0) == 0)
                }
            }
            // Never replace a source that still has uncheckpointed data.
            for (suffix in listOf("-wal", "-journal")) {
                val sidecar = File(file.path + suffix)
                check(!sidecar.exists() || sidecar.length() == 0L) { "Original database has uncommitted changes; data kept" }
            }
            for (suffix in listOf("-wal", "-shm", "-journal")) {
                val sidecar = File(file.path + suffix)
                check(!sidecar.exists() || sidecar.delete()) { "Could not close original database journal" }
            }
            FileOutputStream(staging, true).use { it.fd.sync() }
            Os.rename(staging.absolutePath, file.absolutePath)
        } finally {
            cleanStaging(staging)
        }
    }

    private fun prepare(context: Context): ByteArray {
        System.loadLibrary("sqlcipher")
        val file = context.getDatabasePath(NAME)
        check(file.parentFile!!.exists() || file.parentFile!!.mkdirs())
        RandomAccessFile(File(file.path + ".encryption-lock"), "rw").use { lock ->
            lock.channel.lock().use {
                val plain = isPlain(file)
                val existing = file.exists() && file.length() > 0
                val key = databaseKey(context, existing && !plain)
                try {
                    if (plain) migratePlaintext(file, key)
                    if (file.exists() && file.length() > 0) {
                        // Fail closed on a wrong/missing key, without the driver's default deletion handler.
                        SQLiteDatabase.openDatabase(file.path, key, null, SQLiteDatabase.OPEN_READONLY, noDelete, null).use { db ->
                            scalar(db, "SELECT COUNT(*) FROM sqlite_master")
                        }
                    }
                    return key
                } catch (e: Throwable) {
                    key.fill(0)
                    throw e
                }
            }
        }
    }

    /** Prepare on first DB access (Room's IO executor), not in AppGraph's UI-thread constructor. */
    fun factory(context: Context): SupportSQLiteOpenHelper.Factory = SupportSQLiteOpenHelper.Factory { config ->
        require(config.name == NAME)
        object : SupportSQLiteOpenHelper {
            private var helper: SQLiteOpenHelper? = null
            private var key: ByteArray? = null
            private var wal = false
            override val databaseName: String? get() = config.name

            @Synchronized private fun open(): SQLiteOpenHelper {
                helper?.let { return it }
                val secret = prepare(context)
                try {
                    val callback = config.callback
                    val next = object : SQLiteOpenHelper(context, NAME, secret, null, callback.version,
                        0, noDelete, null, wal) {
                        override fun onConfigure(db: SQLiteDatabase) = callback.onConfigure(db)
                        override fun onCreate(db: SQLiteDatabase) = callback.onCreate(db)
                        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
                            callback.onUpgrade(db, oldVersion, newVersion)
                        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
                            throw IllegalStateException("Encrypted database downgrade is not supported; data kept")
                        override fun onOpen(db: SQLiteDatabase) = callback.onOpen(db)
                    }
                    key = secret
                    helper = next
                    return next
                } catch (e: Throwable) { secret.fill(0); throw e }
            }

            override val writableDatabase: SupportSQLiteDatabase get() = open().writableDatabase
            override val readableDatabase: SupportSQLiteDatabase get() = open().readableDatabase
            @Synchronized override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
                wal = enabled
                helper?.setWriteAheadLoggingEnabled(enabled)
            }
            @Synchronized override fun close() {
                helper?.close()
                helper = null
                key?.fill(0)
                key = null
            }
        }
    }
}
