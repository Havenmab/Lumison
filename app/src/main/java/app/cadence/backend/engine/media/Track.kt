package app.cadence.backend.engine.media

/** Minimal track identity retained for the MIT HLS/quality helpers. */
data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val trackNumber: Int,
    val discNumber: Int,
    val durationMs: Long,
    val hlsUrl: String?,
)
