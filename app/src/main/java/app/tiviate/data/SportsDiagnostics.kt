package app.tiviate.data

import android.util.Log
import app.tiviate.core.sports.Game
import javax.net.ssl.SSLException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.PKIXReason

/** Diagnostics must never include programme titles, credentials, full request URLs or exception bodies. */
internal object SportsDiagnostics {
    const val TAG = "TiviateSports"
    fun info(message: String) { Log.i(TAG, message) }
    fun failure(kind: String, key: String, error: Throwable) {
        val status = Regex("HTTP (\\d{3})").find(error.message.orEmpty())?.groupValues?.get(1)
        Log.w(TAG, "$kind $key failed=${error.javaClass.simpleName}" + (status?.let { " HTTP $it" } ?: "") + tlsDetails(error))
    }
    /** Fixed classifications only: never emit exception messages, certificates, URLs or stacks. */
    internal fun tlsDetails(error: Throwable): String {
        val chain = generateSequence(error) { it.cause }.take(8).toList()
        if (chain.none { it is SSLException }) return ""
        val validation = chain.filterIsInstance<CertPathValidatorException>().firstOrNull()
        val category = when {
            chain.any { it is CertificateExpiredException } ||
                validation?.reason == CertPathValidatorException.BasicReason.EXPIRED -> "certificate-expired"
            chain.any { it is CertificateNotYetValidException } ||
                validation?.reason == CertPathValidatorException.BasicReason.NOT_YET_VALID -> "certificate-not-yet-valid"
            validation?.reason == PKIXReason.NO_TRUST_ANCHOR ||
                chain.any { it.message.orEmpty().contains("trust anchor for certification path not found", ignoreCase = true) } -> "no-trust-anchor"
            validation?.reason == CertPathValidatorException.BasicReason.ALGORITHM_CONSTRAINED -> "certificate-algorithm-constrained"
            validation?.reason == CertPathValidatorException.BasicReason.INVALID_SIGNATURE -> "invalid-certificate-signature"
            validation != null -> "certificate-path-validation"
            chain.any { it is javax.net.ssl.SSLPeerUnverifiedException } -> "peer-unverified"
            chain.any { it is javax.net.ssl.SSLProtocolException } -> "tls-protocol"
            else -> "handshake-or-other-tls"
        }
        // Class names only; bound traversal even if the cause chain is cyclic.
        val types = chain.take(5).joinToString(">") { it.javaClass.simpleName.take(64) }
        return " tls=$category causes=$types"
    }
    fun fetch(kind: String, key: String, result: Result<List<Game>>) {
        result.fold({ info("$kind $key OK games=${it.size}") }, { failure(kind, key, it) })
    }
}
