package app.tiviate.data

import android.util.Log
import app.tiviate.core.sports.Game

/** Diagnostics must never include programme titles, credentials, full request URLs or exception bodies. */
internal object SportsDiagnostics {
    const val TAG = "TiviateSports"
    fun info(message: String) { Log.i(TAG, message) }
    fun failure(kind: String, key: String, error: Throwable) {
        val status = Regex("HTTP (\\d{3})").find(error.message.orEmpty())?.groupValues?.get(1)
        Log.w(TAG, "$kind $key failed=${error.javaClass.simpleName}" + (status?.let { " HTTP $it" } ?: ""))
    }
    fun fetch(kind: String, key: String, result: Result<List<Game>>) {
        result.fold({ info("$kind $key OK games=${it.size}") }, { failure(kind, key, it) })
    }
}
