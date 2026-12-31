package com.havenmab.lumison.tflitebench;

/** JNI bridge to sing::StarryStreamDsp (same core + kissfft as the production sing pipeline). */
final class StarryDsp implements AutoCloseable {
    static final int SAMPLE_RATE = 44_100;
    static final int CHANNELS = 2;
    static final int PCM_FRAMES = 2_048;
    static final int PCM_SAMPLES = PCM_FRAMES * CHANNELS;
    static final int TENSOR_SIZE = 16_392;

    static {
        System.loadLibrary("starry_dsp");
    }

    private long handle = nativeCreate();

    void reset() {
        if (handle != 0L) {
            nativeReset(handle);
        }
    }

    void analyze(float[] pcm, float[] tensor) {
        if (handle != 0L) {
            nativeAnalyze(handle, pcm, tensor);
        }
    }

    void synthesize(float[] tensor, float[] pcm) {
        if (handle != 0L) {
            nativeSynthesize(handle, tensor, pcm);
        }
    }

    @Override
    public void close() {
        if (handle != 0L) {
            nativeDestroy(handle);
            handle = 0L;
        }
    }

    private static native long nativeCreate();

    private static native void nativeDestroy(long handle);

    private static native void nativeReset(long handle);

    private static native void nativeAnalyze(long handle, float[] pcm, float[] tensor);

    private static native void nativeSynthesize(long handle, float[] tensor, float[] pcm);
}
