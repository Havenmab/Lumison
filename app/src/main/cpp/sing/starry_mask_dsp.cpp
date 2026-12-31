#include "starry_mask_dsp.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace sing {

namespace {
constexpr int kCatLen = StarryMaskDsp::TAIL + StarryMaskDsp::BLOCK;  // 5120
constexpr float kForwardScale = 1.0f / 64.0f;   // 1 / sqrt(4096), torch norm=ortho
constexpr float kInverseScale = 1.0f / 64.0f;   // calibrated against torch irfft norm=ortho
constexpr float kColaSumW2 = 1.5f;              // sum of w^2 over 4 Hann frames at 75% overlap
}  // namespace

StarryMaskDsp::StarryMaskDsp(int channels) : channels_(channels > 0 ? channels : 1) {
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

    history_.assign(static_cast<size_t>(HISTORY) * channels_, 0.0f);
    down_history_.assign(static_cast<size_t>(HISTORY) * STEREO_CHANNELS, 0.0f);
    ola_.assign(static_cast<size_t>(TAIL) * channels_, 0.0f);
    cat_.assign(static_cast<size_t>(kCatLen) * channels_, 0.0f);
    scratch_.assign(N_FFT, 0.0f);
    cpx_.assign(BINS, kiss_fft_cpx{0.0f, 0.0f});
    mask_.assign(BINS, 0.0f);
    x_l_re_.assign(BINS, 0.0f);
    x_l_im_.assign(BINS, 0.0f);
    x_r_re_.assign(BINS, 0.0f);
    x_r_im_.assign(BINS, 0.0f);
}

StarryMaskDsp::~StarryMaskDsp() {
    if (fwd_ != nullptr) kiss_fftr_free(fwd_);
    if (inv_ != nullptr) kiss_fftr_free(inv_);
}

void StarryMaskDsp::reset() {
    std::fill(history_.begin(), history_.end(), 0.0f);
    std::fill(down_history_.begin(), down_history_.end(), 0.0f);
    std::fill(ola_.begin(), ola_.end(), 0.0f);
}

float StarryMaskDsp::maskForBin(float xl_re, float xl_im, float xr_re, float xr_im,
                                float yl_re, float yl_im, float yr_re, float yr_im) {
    const float e_in = xl_re * xl_re + xl_im * xl_im + xr_re * xr_re + xr_im * xr_im;
    const float e_out = yl_re * yl_re + yl_im * yl_im + yr_re * yr_re + yr_im * yr_im;
    if (!(e_in >= 0.0f) || !(e_out >= 0.0f)) return 0.0f;  // NaN guard
    float ratio = std::sqrt(e_out / (e_in + MASK_EPS));
    if (!(ratio > 0.0f)) return 0.0f;
    if (ratio > 1.0f) ratio = 1.0f;
    const float gate = (e_in >= MASK_SILENCE) ? 1.0f : (e_in / MASK_SILENCE);
    return ratio * gate;
}

void StarryMaskDsp::computeMaskFrame(int frame, const float* vocals_tensor) {
    const int offset = frame * HOP;
    for (int ch = 0; ch < STEREO_CHANNELS; ++ch) {
        const float* src = down_history_.data() + static_cast<size_t>(ch) * HISTORY + offset;
        for (int i = 0; i < N_FFT; ++i) {
            scratch_[static_cast<size_t>(i)] = src[i] * window_[static_cast<size_t>(i)];
        }
        kiss_fftr(fwd_, scratch_.data(), cpx_.data());
        if (ch == 0) {
            for (int f = 0; f < BINS; ++f) {
                x_l_re_[static_cast<size_t>(f)] = cpx_[static_cast<size_t>(f)].r * kForwardScale;
                x_l_im_[static_cast<size_t>(f)] = cpx_[static_cast<size_t>(f)].i * kForwardScale;
            }
        } else {
            for (int f = 0; f < BINS; ++f) {
                x_r_re_[static_cast<size_t>(f)] = cpx_[static_cast<size_t>(f)].r * kForwardScale;
                x_r_im_[static_cast<size_t>(f)] = cpx_[static_cast<size_t>(f)].i * kForwardScale;
            }
        }
    }
    for (int f = 0; f < BINS; ++f) {
        const size_t base = static_cast<size_t>(f) * FRAMES + frame;
        const size_t stride = static_cast<size_t>(BINS) * FRAMES;
        const float yl_re = vocals_tensor[0 * stride + base];
        const float yl_im = vocals_tensor[1 * stride + base];
        const float yr_re = vocals_tensor[2 * stride + base];
        const float yr_im = vocals_tensor[3 * stride + base];
        mask_[static_cast<size_t>(f)] = maskForBin(
                x_l_re_[static_cast<size_t>(f)], x_l_im_[static_cast<size_t>(f)],
                x_r_re_[static_cast<size_t>(f)], x_r_im_[static_cast<size_t>(f)],
                yl_re, yl_im, yr_re, yr_im);
    }
}

void StarryMaskDsp::synthesizeFrame(int frame) {
    const int offset = frame * HOP;
    for (int ch = 0; ch < channels_; ++ch) {
        const float* src = history_.data() + static_cast<size_t>(ch) * HISTORY + offset;
        for (int i = 0; i < N_FFT; ++i) {
            scratch_[static_cast<size_t>(i)] = src[i] * window_[static_cast<size_t>(i)];
        }
        kiss_fftr(fwd_, scratch_.data(), cpx_.data());
        for (int f = 0; f < BINS; ++f) {
            // Same tensor scaling as StarryStreamDsp::analyze (F / sqrt(N)); the
            // scalar mask is applied in that domain, then iFFT + ortho 1/sqrt(N)
            // + synthesis window mirror StarryStreamDsp::synthesize.
            const float gain = mask_[static_cast<size_t>(f)] * kForwardScale;
            cpx_[static_cast<size_t>(f)].r *= gain;
            cpx_[static_cast<size_t>(f)].i *= gain;
        }
        kiss_fftri(inv_, cpx_.data(), scratch_.data());
        float* dst = cat_.data() + static_cast<size_t>(ch) * kCatLen + offset;
        for (int i = 0; i < N_FFT; ++i) {
            dst[i] += scratch_[static_cast<size_t>(i)] * kInverseScale * synth_win_[static_cast<size_t>(i)];
        }
    }
}

void StarryMaskDsp::apply(const float* pcm, const float* downmix,
                          const float* vocals_tensor, float* out) {
    // 1. Seed the OLA scratch with the previous block's tail and two zero frames.
    for (int ch = 0; ch < channels_; ++ch) {
        float* dst = cat_.data() + static_cast<size_t>(ch) * kCatLen;
        std::memcpy(dst, ola_.data() + static_cast<size_t>(ch) * TAIL, sizeof(float) * TAIL);
        std::memset(dst + TAIL, 0, sizeof(float) * BLOCK);
    }

    // 2. Frames k=0,1 of this block belong to input window starts
    //    W_k = S - MODEL_DELAY + k*HOP.  Both windows sit entirely inside the
    //    6144-sample history, matching the model output frame pairing.
    for (int k = 0; k < FRAMES; ++k) {
        computeMaskFrame(k, vocals_tensor);
        synthesizeFrame(k);
    }

    // 3. Emit [W_0, W_0 + BLOCK) and keep [W_0 + BLOCK, W_0 + TAIL) for the next call.
    for (int i = 0; i < BLOCK; ++i) {
        for (int ch = 0; ch < channels_; ++ch) {
            out[static_cast<size_t>(i) * channels_ + ch] =
                    cat_[static_cast<size_t>(ch) * kCatLen + i];
        }
    }
    for (int ch = 0; ch < channels_; ++ch) {
        std::memcpy(ola_.data() + static_cast<size_t>(ch) * TAIL,
                    cat_.data() + static_cast<size_t>(ch) * kCatLen + BLOCK,
                    sizeof(float) * TAIL);
    }

    // 4. Advance histories with this block so future calls see [S, S+BLOCK).
    for (int ch = 0; ch < channels_; ++ch) {
        float* hist = history_.data() + static_cast<size_t>(ch) * HISTORY;
        std::memmove(hist, hist + BLOCK, sizeof(float) * (HISTORY - BLOCK));
        for (int i = 0; i < BLOCK; ++i) {
            hist[HISTORY - BLOCK + i] = pcm[static_cast<size_t>(i) * channels_ + ch];
        }
    }
    for (int ch = 0; ch < STEREO_CHANNELS; ++ch) {
        float* hist = down_history_.data() + static_cast<size_t>(ch) * HISTORY;
        std::memmove(hist, hist + BLOCK, sizeof(float) * (HISTORY - BLOCK));
        for (int i = 0; i < BLOCK; ++i) {
            hist[HISTORY - BLOCK + i] = downmix[static_cast<size_t>(i) * STEREO_CHANNELS + ch];
        }
    }
}

}  // namespace sing
