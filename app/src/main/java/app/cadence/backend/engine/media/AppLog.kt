package app.cadence.backend.engine.media

import android.util.Log

/** Minimal retained logging facade for the MIT HLS/quality helpers used by the Hiro path. */
internal object AppLog {
    private const val TAG = "AppleMusicEngine"

    fun log(tag: String, message: String) {
        runCatching { Log.i(TAG, "$tag: $message") }
    }

    fun error(tag: String, message: String, throwable: Throwable? = null) {
        runCatching { Log.e(TAG, "$tag: $message", throwable) }
    }
}
