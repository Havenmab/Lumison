// JNI bridge for the StarryStream streaming STFT / iSTFT front/back end.

#include <jni.h>

#include "starry_stream_dsp.h"

namespace {
sing::StarryStreamDsp* dspOf(jlong handle) {
    return reinterpret_cast<sing::StarryStreamDsp*>(handle);
}
}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_ljyh_mei_sing_StarryStreamDsp_nativeCreate(JNIEnv* /*env*/, jobject /*thiz*/) {
    return reinterpret_cast<jlong>(new sing::StarryStreamDsp());
}

JNIEXPORT void JNICALL
Java_com_ljyh_mei_sing_StarryStreamDsp_nativeDestroy(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    delete dspOf(handle);
}

JNIEXPORT void JNICALL
Java_com_ljyh_mei_sing_StarryStreamDsp_nativeReset(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    if (auto* dsp = dspOf(handle)) dsp->reset();
}

JNIEXPORT void JNICALL
Java_com_ljyh_mei_sing_StarryStreamDsp_nativeAnalyze(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray pcm, jfloatArray tensor) {
    auto* dsp = dspOf(handle);
    if (dsp == nullptr || pcm == nullptr || tensor == nullptr) return;
    if (env->GetArrayLength(pcm) < sing::StarryStreamDsp::PCM_SAMPLES ||
        env->GetArrayLength(tensor) < sing::StarryStreamDsp::TENSOR_SIZE) {
        return;
    }
    jfloat* pcmData = env->GetFloatArrayElements(pcm, nullptr);
    if (pcmData == nullptr) return;
    jfloat* tensorData = env->GetFloatArrayElements(tensor, nullptr);
    if (tensorData == nullptr) {
        env->ReleaseFloatArrayElements(pcm, pcmData, JNI_ABORT);
        return;
    }
    dsp->analyze(pcmData, tensorData);
    env->ReleaseFloatArrayElements(pcm, pcmData, JNI_ABORT);
    env->ReleaseFloatArrayElements(tensor, tensorData, 0);
}

JNIEXPORT void JNICALL
Java_com_ljyh_mei_sing_StarryStreamDsp_nativeSynthesize(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray tensor, jfloatArray vocal) {
    auto* dsp = dspOf(handle);
    if (dsp == nullptr || tensor == nullptr || vocal == nullptr) return;
    if (env->GetArrayLength(tensor) < sing::StarryStreamDsp::TENSOR_SIZE ||
        env->GetArrayLength(vocal) < sing::StarryStreamDsp::PCM_SAMPLES) {
        return;
    }
    jfloat* tensorData = env->GetFloatArrayElements(tensor, nullptr);
    if (tensorData == nullptr) return;
    jfloat* vocalData = env->GetFloatArrayElements(vocal, nullptr);
    if (vocalData == nullptr) {
        env->ReleaseFloatArrayElements(tensor, tensorData, JNI_ABORT);
        return;
    }
    dsp->synthesize(tensorData, vocalData);
    env->ReleaseFloatArrayElements(tensor, tensorData, JNI_ABORT);
    env->ReleaseFloatArrayElements(vocal, vocalData, 0);
}

}  // extern "C"
