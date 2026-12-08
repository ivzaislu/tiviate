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
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/** User-initiated only. No automatic mail, no general logs, no upstream Tiviate report relay. */
internal object SportsReportDelivery {
    private const val NAME = "tiviate-sports-report.txt"
    const val DEFAULT_RELAY = "https://p01--report-mailer--564f9lc6sy59.code.run/report"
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

    /** HTTP is accepted only for literal RFC1918 IPv4 addresses on trusted local networks. */
    internal fun relayUrl(endpoint: String): HttpUrl? {
        val url = endpoint.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) return null
        if (url.isHttps) return url
        val parts = url.host.split('.')
        if (parts.size != 4) return null
        val ip = parts.map { it.toIntOrNull()?.takeIf { n -> n in 0..255 && n.toString() == it } ?: return null }
        val privateAddress = ip[0] == 10 || ip[0] == 172 && ip[1] in 16..31 || ip[0] == 192 && ip[1] == 168
        return url.takeIf { privateAddress }
    }

    internal class DeliveryFailure(val statusCode: Int) : Exception("Mail relay HTTP " + statusCode)

    internal fun relayRequest(endpoint: String, token: String, text: String): Request {
        val url = relayUrl(endpoint) ?: throw DeliveryFailure(400)
        val hosted = url == DEFAULT_RELAY.toHttpUrlOrNull()
        val keyLength = if (hosted) 1..1024 else 32..256
        if (token.length !in keyLength || token.any { it.code !in 33..126 }) throw DeliveryFailure(401)
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) throw DeliveryFailure(400)
        if (bytes.size > (if (hosted) 1 else 4) * 1024 * 1024) throw DeliveryFailure(413)
        return Request.Builder().url(url)
            .header(if (hosted) "X-API-Key" else "Authorization", if (hosted) token else "Bearer " + token)
            .post(bytes.toRequestBody("text/plain; charset=utf-8".toMediaType())).build()
    }

    /** Optional private relay; recipient configured on the server, no SMTP secrets in the APK. */
    suspend fun relay(endpoint: String, token: String, text: String) = withContext(Dispatchers.IO) {
        val request = relayRequest(endpoint, token, text)
        val url = request.url
        // Do not share IPTV HTTP interceptors or forward a private token across redirects.
        val builder = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
        // Direct LAN requests must not send the report/token through a configured HTTP proxy.
        if (!url.isHttps) builder.proxy(java.net.Proxy.NO_PROXY)
        val client = builder.build()
        client.newCall(request).execute().use {
            if (it.code != 200) throw DeliveryFailure(it.code)
            if (url == DEFAULT_RELAY.toHttpUrlOrNull()) {
                // A proxy's HTML 200 is not confirmation from report-mailer.
                val body = runCatching { org.json.JSONObject(it.peekBody(4096).string()) }.getOrNull()
                if (body?.optString("status") != "sent") throw DeliveryFailure(502)
            }
        }
    }
}
