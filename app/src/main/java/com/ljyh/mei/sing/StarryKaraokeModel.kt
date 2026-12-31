package com.ljyh.mei.sing

import android.content.Context
import java.io.File

/** Bundled StarryStream v1 model (bottleneck mixed INT8, 14.69 MB). */
internal const val STARRY_MODEL_ASSET = "starry-stream-v1-fp32_dyn_bottleneck_int8.tflite"
internal const val STARRY_MODEL_FILE = "karaoke/starry_stream_v1_mixed.tflite"
internal const val STARRY_MODEL_BYTES = 14_691_776L

/**
 * Copy the bundled asset into the app-private directory for LiteRT
 * `Interpreter(File)` to open (avoids reading 15 MB from assets on every start).
 * Write `.part` first and then rename: a mid-copy failure never leaves a truncated
 * model. Only called on the karaoke engine loader thread.
 */
internal object StarryKaraokeModelStore {
    @Synchronized
    fun ensure(context: Context): File {
        val target = File(context.filesDir, STARRY_MODEL_FILE)
        if (target.isFile && target.length() == STARRY_MODEL_BYTES) return target
        target.parentFile?.mkdirs()
        val partial = File(target.absolutePath + ".part")
        partial.delete()
        context.assets.open(STARRY_MODEL_ASSET).use { input ->
            partial.outputStream().use { output -> input.copyTo(output) }
        }
        val copied = partial.length()
        check(copied == STARRY_MODEL_BYTES) {
            "bundled StarryStream model is truncated: $copied != $STARRY_MODEL_BYTES"
        }
        if (target.exists() && !target.delete()) error("cannot replace cached StarryStream model")
        check(partial.renameTo(target)) { "cannot stage StarryStream model" }
        return target
    }
}
