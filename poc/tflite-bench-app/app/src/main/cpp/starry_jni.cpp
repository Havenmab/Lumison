#include <jni.h>

#include "starry_stream_dsp.h"

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_havenmab_lumison_tflitebench_StarryDsp_nativeCreate(JNIEnv*, jclass) {
    return reinterpret_cast<jlong>(new sing::StarryStreamDsp());
}

JNIEXPORT void JNICALL
Java_com_havenmab_lumison_tflitebench_StarryDsp_nativeDestroy(JNIEnv*, jclass, jlong handle) {
    if (handle != 0) {
        delete reinterpret_cast<sing::StarryStreamDsp*>(handle);
    }
}

JNIEXPORT void JNICALL
Java_com_havenmab_lumison_tflitebench_StarryDsp_nativeReset(JNIEnv*, jclass, jlong handle) {
    if (handle != 0) {
        reinterpret_cast<sing::StarryStreamDsp*>(handle)->reset();
    }
}

JNIEXPORT void JNICALL
Java_com_havenmab_lumison_tflitebench_StarryDsp_nativeAnalyze(
    JNIEnv* env, jclass, jlong handle, jfloatArray pcmArray, jfloatArray tensorArray) {
    if (handle == 0) {
        return;
    }
    auto* dsp = reinterpret_cast<sing::StarryStreamDsp*>(handle);
    jfloat* pcm = env->GetFloatArrayElements(pcmArray, nullptr);
    jfloat* tensor = env->GetFloatArrayElements(tensorArray, nullptr);
    if (pcm != nullptr && tensor != nullptr) {
        dsp->analyze(pcm, tensor);
    }
    if (pcm != nullptr) {
        env->ReleaseFloatArrayElements(pcmArray, pcm, JNI_ABORT);
    }
    if (tensor != nullptr) {
        env->ReleaseFloatArrayElements(tensorArray, tensor, 0);
    }
}

JNIEXPORT void JNICALL
Java_com_havenmab_lumison_tflitebench_StarryDsp_nativeSynthesize(
    JNIEnv* env, jclass, jlong handle, jfloatArray tensorArray, jfloatArray pcmArray) {
    if (handle == 0) {
        return;
    }
    auto* dsp = reinterpret_cast<sing::StarryStreamDsp*>(handle);
    jfloat* tensor = env->GetFloatArrayElements(tensorArray, nullptr);
    jfloat* pcm = env->GetFloatArrayElements(pcmArray, nullptr);
    if (pcm != nullptr && tensor != nullptr) {
        dsp->synthesize(tensor, pcm);
    }
    if (tensor != nullptr) {
        env->ReleaseFloatArrayElements(tensorArray, tensor, JNI_ABORT);
    }
    if (pcm != nullptr) {
        env->ReleaseFloatArrayElements(pcmArray, pcm, 0);
    }
}

}  // extern "C"
