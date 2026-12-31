// JNI bridge for the StarryStream v1 multi-channel vocal-mask stage (Atmos path).

#include <jni.h>

#include "starry_mask_dsp.h"

namespace {
sing::StarryMaskDsp* maskOf(jlong handle) {
    return reinterpret_cast<sing::StarryMaskDsp*>(handle);
}
}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_ljyh_mei_sing_StarryMaskDsp_nativeCreate(JNIEnv* /*env*/, jobject /*thiz*/, jint channels) {
    if (channels <= 0) return 0;
    return reinterpret_cast<jlong>(new sing::StarryMaskDsp(static_cast<int>(channels)));
}

JNIEXPORT void JNICALL
Java_com_ljyh_mei_sing_StarryMaskDsp_nativeDestroy(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    delete maskOf(handle);
}

JNIEXPORT void JNICALL
Java_com_ljyh_mei_sing_StarryMaskDsp_nativeReset(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    if (auto* dsp = maskOf(handle)) dsp->reset();
}

JNIEXPORT void JNICALL
Java_com_ljyh_mei_sing_StarryMaskDsp_nativeApply(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray pcm, jfloatArray downmix,
        jfloatArray vocalsStft, jfloatArray out) {
    auto* dsp = maskOf(handle);
    if (dsp == nullptr || pcm == nullptr || downmix == nullptr || vocalsStft == nullptr || out == nullptr) {
        return;
    }
    const jsize frames = static_cast<jsize>(sing::StarryMaskDsp::BLOCK * dsp->channels());
    if (env->GetArrayLength(pcm) < frames || env->GetArrayLength(out) < frames ||
        env->GetArrayLength(downmix) < sing::StarryMaskDsp::BLOCK * sing::StarryMaskDsp::STEREO_CHANNELS ||
        env->GetArrayLength(vocalsStft) < sing::StarryMaskDsp::TENSOR_SIZE) {
        return;
    }
    jfloat* pcmData = env->GetFloatArrayElements(pcm, nullptr);
    if (pcmData == nullptr) return;
    jfloat* downmixData = env->GetFloatArrayElements(downmix, nullptr);
    if (downmixData == nullptr) {
        env->ReleaseFloatArrayElements(pcm, pcmData, JNI_ABORT);
        return;
    }
    jfloat* tensorData = env->GetFloatArrayElements(vocalsStft, nullptr);
    if (tensorData == nullptr) {
        env->ReleaseFloatArrayElements(pcm, pcmData, JNI_ABORT);
        env->ReleaseFloatArrayElements(downmix, downmixData, JNI_ABORT);
        return;
    }
    jfloat* outData = env->GetFloatArrayElements(out, nullptr);
    if (outData == nullptr) {
        env->ReleaseFloatArrayElements(pcm, pcmData, JNI_ABORT);
        env->ReleaseFloatArrayElements(downmix, downmixData, JNI_ABORT);
        env->ReleaseFloatArrayElements(vocalsStft, tensorData, JNI_ABORT);
        return;
    }
    dsp->apply(pcmData, downmixData, tensorData, outData);
    env->ReleaseFloatArrayElements(pcm, pcmData, JNI_ABORT);
    env->ReleaseFloatArrayElements(downmix, downmixData, JNI_ABORT);
    env->ReleaseFloatArrayElements(vocalsStft, tensorData, JNI_ABORT);
    env->ReleaseFloatArrayElements(out, outData, 0);
}

}  // extern "C"
