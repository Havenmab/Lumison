package com.ljyh.mei.sing

/**
 * JNI-side streaming STFT / iSTFT stage for StarryStream v1 (44.1 kHz stereo).
 *
 * FFT 4096, hop 1024, 2 frames per step (2048 samples); model input/output tensor
 * layout [1, 4, 2049, 2], plane order L.real, L.imag, R.real, R.imag. One instance
 * corresponds to one playback stream: seek / track change / flush must call [reset].
 */
internal class StarryStreamDsp : AutoCloseable {
    private var handle: Long = nativeCreate()

    fun reset() {
        if (handle != 0L) nativeReset(handle)
    }

    /** 2048 frames of interleaved stereo PCM -> model input tensor ([INPUT_SIZE] floats). */
    fun analyze(pcm: FloatArray, tensor: FloatArray) {
        if (handle != 0L) nativeAnalyze(handle, pcm, tensor)
    }

    /** Model output tensor -> 2048 frames of vocal PCM (interleaved stereo, [BLOCK] * 2). */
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
        /** Matches the StarryStream v1 training/export configuration. */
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
