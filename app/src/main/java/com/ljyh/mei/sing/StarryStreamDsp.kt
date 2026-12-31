package com.ljyh.mei.sing

/**
 * JNI 侧的 StarryStream v1 流式 STFT / iSTFT 前后端（44.1 kHz 立体声）。
 *
 * FFT 4096、hop 1024、每步 2 帧（2048 样本）；模型输入/输出张量布局 [1, 4, 2049, 2]，
 * 平面顺序 L.real, L.imag, R.real, R.imag。一个实例对应一条播放流：seek/换歌/flush 必须 [reset]。
 */
internal class StarryStreamDsp : AutoCloseable {
    private var handle: Long = nativeCreate()

    fun reset() {
        if (handle != 0L) nativeReset(handle)
    }

    /** 2048 帧交织立体声 PCM -> 模型输入张量（[INPUT_SIZE] 个 float）。 */
    fun analyze(pcm: FloatArray, tensor: FloatArray) {
        if (handle != 0L) nativeAnalyze(handle, pcm, tensor)
    }

    /** 模型输出张量 -> 2048 帧人声 PCM（交织立体声，[BLOCK] * 2）。 */
    fun synthesize(tensor: FloatArray, vocal: FloatArray) {
        if (handle != 0L) nativeSynthesize(handle, tensor, vocal)
    }

    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeReset(handle: Long)
    private external fun nativeAnalyze(handle: Long, pcm: FloatArray, tensor: FloatArray)
    private external fun nativeSynthesize(handle: Long, tensor: FloatArray, vocal: FloatArray)

    internal companion object {
        /** 与 StarryStream v1 训练/导出配置一致。 */
        const val SAMPLE_RATE = 44_100
        const val BLOCK = 2_048
        const val LATENCY_SAMPLES = 6_144
        const val INPUT_SIZE = 4 * 2_049 * 2
        const val OUTPUT_SIZE = 4 * 2_049 * 2
        const val FRAMES = 2
        const val BINS = 2_049
        const val PLANES = 4

        init {
            System.loadLibrary("starry_stream_dsp")
        }
    }
}
