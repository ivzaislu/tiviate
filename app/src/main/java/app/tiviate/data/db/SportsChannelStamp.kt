package app.tiviate.data.db

/** Projection for catalogue invalidation. It intentionally excludes playback links and credentials. */
data class SportsChannelStamp(
    val id: Long,
    val epgRef: String?,
    val stableKey: String,
    val name: String,
    val groupName: String?,
    val sortIndex: Int,
    val syncStamp: Long,
    val catchupDays: Int?,
    val catchupType: String?,
)
