#include "starry_stream_dsp.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace sing {

namespace {
constexpr int kCatLen = StarryStreamDsp::TAIL + StarryStreamDsp::BLOCK; // 5120
constexpr float kForwardScale = 1.0f / 64.0f;   // 1 / sqrt(4096), torch norm=ortho
constexpr float kInverseScale = 1.0f / 64.0f;   // calibrated against torch irfft norm=ortho
constexpr float kColaSumW2 = 1.5f;
} // namespace

StarryStreamDsp::StarryStreamDsp() {
    fwd_ = kiss_fftr_alloc(N_FFT, 0, nullptr, nullptr);
    inv_ = kiss_fftr_alloc(N_FFT, 1, nullptr, nullptr);
    window_.resize(N_FFT);
    synth_win_.resize(N_FFT);
    for (int i = 0; i < N_FFT; ++i) {
        const float phase = 2.0f * 3.14159265358979323846f * static_cast<float>(i) / static_cast<float>(N_FFT);
        const float w = 0.5f - 0.5f * std::cos(phase);
        window_[static_cast<size_t>(i)] = w;
        synth_win_[static_cast<size_t>(i)] = w / kColaSumW2;
    }
    in_buf_.assign(static_cast<size_t>(CHANNELS * TAIL), 0.0f);
    ola_.assign(static_cast<size_t>(CHANNELS * TAIL), 0.0f);
    scratch_.resize(N_FFT);
    cat_.resize(static_cast<size_t>(CHANNELS * kCatLen));
    cpx_.resize(BINS);
}

StarryStreamDsp::~StarryStreamDsp() {
    if (fwd_ != nullptr) {
        kiss_fftr_free(fwd_);
    }
    if (inv_ != nullptr) {
        kiss_fftr_free(inv_);
    }
}

void StarryStreamDsp::reset() {
    std::fill(in_buf_.begin(), in_buf_.end(), 0.0f);
    std::fill(ola_.begin(), ola_.end(), 0.0f);
}

void StarryStreamDsp::analyze(const float* pcm, float* tensor) {
    for (int ch = 0; ch < CHANNELS; ++ch) {
        float* dst = cat_.data() + ch * kCatLen;
        const float* hist = in_buf_.data() + ch * TAIL;
        std::memcpy(dst, hist, sizeof(float) * TAIL);
        for (int i = 0; i < BLOCK; ++i) {
            dst[TAIL + i] = pcm[i * CHANNELS + ch];
        }
    }
    for (int k = 0; k < FRAMES; ++k) {
        for (int ch = 0; ch < CHANNELS; ++ch) {
            const float* src = cat_.data() + ch * kCatLen + k * HOP;
            for (int i = 0; i < N_FFT; ++i) {
                scratch_[static_cast<size_t>(i)] = src[i] * window_[static_cast<size_t>(i)];
            }
            kiss_fftr(fwd_, scratch_.data(), cpx_.data());
            const int base_re = (ch * 2 + 0) * BINS * FRAMES + k;
            const int base_im = (ch * 2 + 1) * BINS * FRAMES + k;
            for (int f = 0; f < BINS; ++f) {
                tensor[base_re + f * FRAMES] = cpx_[static_cast<size_t>(f)].r * kForwardScale;
                tensor[base_im + f * FRAMES] = cpx_[static_cast<size_t>(f)].i * kForwardScale;
            }
        }
    }
    for (int ch = 0; ch < CHANNELS; ++ch) {
        std::memmove(in_buf_.data() + ch * TAIL, cat_.data() + ch * kCatLen + BLOCK, sizeof(float) * TAIL);
    }
}

void StarryStreamDsp::synthesize(const float* tensor, float* pcm) {
    for (int ch = 0; ch < CHANNELS; ++ch) {
        float* dst = cat_.data() + ch * kCatLen;
        std::memcpy(dst, ola_.data() + ch * TAIL, sizeof(float) * TAIL);
        std::memset(dst + TAIL, 0, sizeof(float) * BLOCK);
    }
    for (int k = 0; k < FRAMES; ++k) {
        for (int ch = 0; ch < CHANNELS; ++ch) {
            const int base_re = (ch * 2 + 0) * BINS * FRAMES + k;
            const int base_im = (ch * 2 + 1) * BINS * FRAMES + k;
            for (int f = 0; f < BINS; ++f) {
                cpx_[static_cast<size_t>(f)].r = tensor[base_re + f * FRAMES];
                cpx_[static_cast<size_t>(f)].i = tensor[base_im + f * FRAMES];
            }
            kiss_fftri(inv_, cpx_.data(), scratch_.data());
            float* dst = cat_.data() + ch * kCatLen + k * HOP;
            for (int i = 0; i < N_FFT; ++i) {
                dst[i] += scratch_[static_cast<size_t>(i)] * kInverseScale * synth_win_[static_cast<size_t>(i)];
            }
        }
    }
    for (int i = 0; i < BLOCK; ++i) {
        for (int ch = 0; ch < CHANNELS; ++ch) {
            pcm[i * CHANNELS + ch] = cat_[static_cast<size_t>(ch * kCatLen + i)];
        }
    }
    for (int ch = 0; ch < CHANNELS; ++ch) {
        std::memcpy(ola_.data() + ch * TAIL, cat_.data() + ch * kCatLen + BLOCK, sizeof(float) * TAIL);
    }
}

} // namespace sing
