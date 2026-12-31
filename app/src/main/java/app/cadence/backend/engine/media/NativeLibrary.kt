package app.cadence.backend.engine.media

import android.os.Build
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Loads the app's own native library (`libcadence-codecs.so`) once, remembers the outcome, and
 * reports a precise cause when the system linker refuses it. Never throws from [load].
 */
object NativeLibrary {
    enum class Cause(val meaning: String) {
        ABI_MISMATCH("this device runs a CPU architecture the app ships no native libraries for"),
        MISSING_SYSTEM_SYMBOL("the library needs a system function this Android version does not provide"),
        WRONG_BITNESS("the library's bitness (32/64-bit) does not match this process"),
        MISSING_DEPENDENCY("a library this one depends on could not be found"),
        OTHER("the system linker refused the library for another reason"),
    }

    data class Report(val name: String, val loaded: Boolean, val cause: Cause?, val linkerMessage: String)

    private val reports = ConcurrentHashMap<String, Report>()

    /** Loads `lib<name>.so` once. Never throws; the outcome is logged and remembered. */
    fun load(name: String, loader: (String) -> Unit = System::loadLibrary): Report =
        reports.getOrPut(name) { attempt(name, loader) }

    /** For `init {}` blocks: throws the usual UnsatisfiedLinkError with the cause in its message. */
    fun loadOrThrow(name: String) {
        val r = load(name)
        if (!r.loaded) throw UnsatisfiedLinkError("lib$name.so unavailable: ${r.cause?.name} | ${r.linkerMessage}")
    }

    fun available(name: String): Boolean = load(name).loaded

    private fun attempt(name: String, loader: (String) -> Unit): Report {
        val abis = runCatching { Build.SUPPORTED_ABIS.toList() }.getOrDefault(emptyList())
        return try {
            loader(name)
            Log.i(TAG, "lib$name.so ok sdk=${Build.VERSION.SDK_INT} abis=$abis")
            Report(name, true, null, "")
        } catch (t: Throwable) {
            val message = t.message.orEmpty()
            val cause = classify(message)
            Log.e(TAG, "lib$name.so FAILED cause=${cause.name}: ${cause.meaning} | sdk=${Build.VERSION.SDK_INT} abis=$abis | linker: ${message.take(400)}")
            Report(name, false, cause, message.take(400))
        }
    }

    internal fun classify(message: String): Cause {
        val m = message
        return when {
            Regex("cannot locate symbol").containsMatchIn(m) -> Cause.MISSING_SYSTEM_SYMBOL
            Regex("is (32|64)-bit instead of (32|64)-bit").containsMatchIn(m) -> Cause.WRONG_BITNESS
            Regex("library \"[^\"]+\" not found|needed by").containsMatchIn(m) -> Cause.MISSING_DEPENDENCY
            Regex("couldn't find \"[^\"]+").containsMatchIn(m) -> Cause.ABI_MISMATCH
            else -> Cause.OTHER
        }
    }

    private const val TAG = "NativeLibrary"
}
