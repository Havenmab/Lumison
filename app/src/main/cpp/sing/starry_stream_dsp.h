#pragma once

#include <vector>

#include "kiss_fft.h"
#include "kiss_fftr.h"

namespace sing {

/**
 * StarryStream v1 streaming STFT / iSTFT front/back end.
 *
 * Mirrors starry_stream.blocks.StreamingSTFTProcessor:
 *   44.1 kHz stereo, n_fft 4096, hop 1024 (75% overlap), periodic Hann window,
 *   normalized (ortho, 1/sqrt(N)) real FFT, 2 new frames (2048 samples) per call,
 *   3072 samples of analysis history and overlap-add tail.
 *
 * Tensor layout matches the exported TFLite model: [1, 4, 2049, 2] C-order, i.e.
 * index = ((plane * 2049 + bin) * 2 + frame), plane = L.real, L.imag, R.real, R.imag.
 */
class StarryStreamDsp {
public:
    static constexpr int N_FFT = 4096;
    static constexpr int HOP = 1024;
    static constexpr int FRAMES = 2;
    static constexpr int BINS = N_FFT / 2 + 1;   // 2049
    static constexpr int BLOCK = HOP * FRAMES;   // 2048 samples per step
    static constexpr int TAIL = N_FFT - HOP;     // 3072
    static constexpr int CHANNELS = 2;
    static constexpr int PCM_SAMPLES = BLOCK * CHANNELS;           // 4096
    static constexpr int TENSOR_SIZE = 4 * BINS * FRAMES;          // 16392

    StarryStreamDsp();
    ~StarryStreamDsp();

    StarryStreamDsp(const StarryStreamDsp&) = delete;
    StarryStreamDsp& operator=(const StarryStreamDsp&) = delete;

    /** Zero the analysis history and overlap-add tail. */
    void reset();

    /** Interleaved stereo PCM [PCM_SAMPLES] -> model input tensor [TENSOR_SIZE]. */
    void analyze(const float* pcm, float* tensor);

    /** Model output tensor [TENSOR_SIZE] -> interleaved stereo PCM [PCM_SAMPLES]. */
    void synthesize(const float* tensor, float* pcm);

private:
    kiss_fftr_cfg fwd_ = nullptr;
    kiss_fftr_cfg inv_ = nullptr;
    std::vector<float> window_;      // N_FFT periodic Hann
    std::vector<float> synth_win_;   // N_FFT, window / 1.5
    std::vector<float> in_buf_;      // 2 * TAIL
    std::vector<float> ola_;         // 2 * TAIL
    std::vector<float> scratch_;     // N_FFT
    std::vector<float> cat_;         // 2 * (TAIL + BLOCK)
    std::vector<kiss_fft_cpx> cpx_;  // BINS
};

} // namespace sing
