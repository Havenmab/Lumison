package app.cadence.backend.engine.media

/**
 * Per-segment key URI map retained from Cadence's MIT media utilities. The decrypted path only
 * needs the key-to-adamId mapping; key acquisition itself is done by the Kotlin Hiro engine.
 */
data class KeyPlan(val adamId: String, val segments: List<SegmentKey>) {
    data class SegmentKey(val keyUri: String, val adamId: String)

    companion object {
        /** Apple uses the prefetch key when the asset id is 0. */
        fun isPrefetch(keyUri: String): Boolean = keyUri.contains("P000000000")

        fun adamIdFor(trackId: String, keyUri: String): String = if (isPrefetch(keyUri)) "0" else trackId
    }
}
