package app.tiviate.data.sync

/** Publish the first nonempty batch immediately; avoid invalidating every visible Room pager
 * on every small server page. Completion and non-cancellation failure still flush the tail. */
internal object CatalogueBatchPolicy {
    const val ROWS = 500
    const val INTERVAL_NS = 5_000_000_000L

    fun shouldFlush(saved: Int, pending: Int, elapsedNs: Long): Boolean =
        pending > 0 && (saved == 0 || pending >= ROWS || elapsedNs >= INTERVAL_NS)
}
