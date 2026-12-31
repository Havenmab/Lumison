package com.ljyh.mei.sing

import android.content.Context
import java.io.File

/** 内置的 StarryStream v1 模型（bottleneck 混合 INT8，14.69 MB）。 */
internal const val STARRY_MODEL_ASSET = "starry-stream-v1-fp32_dyn_bottleneck_int8.tflite"
internal const val STARRY_MODEL_FILE = "karaoke/starry_stream_v1_mixed.tflite"
internal const val STARRY_MODEL_BYTES = 14_691_776L

/**
 * 把内置资产复制到应用私有目录，供 LiteRT `Interpreter(File)` 打开（避免每次启动从 assets 读 15 MB）。
 * 先写 `.part` 再改名：中途失败不会留下半截模型。只在 karaoke 引擎加载线程调用。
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
