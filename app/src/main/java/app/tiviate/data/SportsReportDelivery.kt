package app.tiviate.data

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/** User-initiated only. No automatic mail, no general logs, no upstream Tiviate report relay. */
internal object SportsReportDelivery {
    private const val NAME = "tiviate-sports-report.txt"
    fun preferences(context: Context) = context.getSharedPreferences("sports-report-delivery", Context.MODE_PRIVATE)

    suspend fun save(context: Context, text: String): String = withContext(Dispatchers.IO) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        check(bytes.size <= 4 * 1024 * 1024)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var uri: android.net.Uri? = null
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, NAME)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Tiviate")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val created = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("No Downloads")
                uri = created
                context.contentResolver.openOutputStream(created)?.use { it.write(bytes) } ?: error("Cannot write")
                val ready = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                context.contentResolver.update(created, ready, null, null)
                val actual = context.contentResolver.query(created, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: NAME
                return@withContext "Download/Tiviate/$actual"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { uri?.let { runCatching { context.contentResolver.delete(it, null, null) } } }
        }
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "Tiviate").apply { mkdirs() }
        File(dir, NAME).writeBytes(bytes)
        File(dir, NAME).absolutePath
    }

    suspend fun email(context: Context, recipient: String, text: String): Boolean {
        require(android.util.Patterns.EMAIL_ADDRESS.matcher(recipient).matches())
        val file = withContext(Dispatchers.IO) {
            File(context.cacheDir, "logs").apply { mkdirs() }.resolve(NAME).apply { writeText(text) }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_EMAIL, arrayOf(recipient))
            .putExtra(Intent.EXTRA_SUBJECT, "Tiviate sports matching report")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = android.content.ClipData.newRawUri("", uri) }
        return runCatching {
            context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
    }

    /** Optional private relay; recipient configured on the server, no SMTP secrets in the APK. */
    suspend fun relay(endpoint: String, token: String, text: String) = withContext(Dispatchers.IO) {
        val url = endpoint.toHttpUrlOrNull() ?: error("Invalid relay URL")
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        require(token.length in 32..256 && token.all { it.code in 33..126 })
        val bytes = text.toByteArray(Charsets.UTF_8)
        check(bytes.size <= 4 * 1024 * 1024)
        // Do not share IPTV HTTP interceptors or forward a private token across redirects.
        val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build()
        client.newCall(Request.Builder().url(url).header("Authorization", "Bearer $token")
            .post(bytes.toRequestBody("text/plain; charset=utf-8".toMediaType())).build()).execute().use {
            check(it.code == 200) { "Relay rejected report" }
        }
    }
}
