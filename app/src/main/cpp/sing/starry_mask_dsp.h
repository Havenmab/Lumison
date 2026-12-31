#pragma once

#include <vector>

#include "kiss_fft.h"
#include "kiss_fftr.h"

namespace sing {

/**
 * StarryStream v1 multi-channel vocal-mask stage for the Dolby Atmos path.
 *
 * StarryStream v1 runs on 44.1 kHz stereo: n_fft 4096, hop 1024, 2 frames per
 * 2048-sample block, periodic Hann window, ortho 1/sqrt(N) FFT scaling, and a
 * 3-frame model lookahead.  The E-AC-3 JOC decoder produces 48 kHz multi-channel
 * PCM; the processor resamples every channel into the 44.1 kHz model domain
 * before this stage and back after mixing, so this class only ever sees the
 * model grid.  The stereo path keeps using StarryStreamDsp directly.
 *
 * Alignment contract (mirrors StarryStreamDsp, verified on host):
 *   - One call consumes a 2048-frame block starting at absolute model-domain
 *     sample S and receives the model output tensor for the *same* call.
 *   - That output tensor describes song positions [S - 6144, S - 4096):
 *       STFT/iSTFT delay  3072 = 3 hops  (output frame k is OLA-ed at S + k*1024)
 *       model lookahead   3072 = 3 frames (output frame k belongs to input frame
 *                                         three frames earlier, i.e. window start
 *                                         W_k = S - 6144 + k*1024).
 *   - `apply` therefore emits the vocal component of every channel for
 *     [S - 6144, S - 4096).  The caller writes it at `start - 6144` in its stem
 *     ring, exactly like the stereo path (`writeStemsLocked`).
 *
 * Mask:
 *   The stereo input STFT X(W_k) is recomputed here from a 6144-sample downmix
 *   history (the same stereo downmix that entered StarryStreamDsp::analyze three
 *   frames earlier), paired with model frame Y_k.  Per (bin, frame) a single real
 *   scalar mask is derived from stereo energy and applied identically to every
 *   channel before iSTFT/OLA, so inter-channel level and phase differences
 *   (the spatial layout) are preserved.  See `maskForBin` for the formula.
 *
 * Cost per block: 2 stereo FFTs for the downmix + 4 FFTs per channel
 * (12 channels = 50 real 4096-point FFTs), no dynamic allocation.
 */
class StarryMaskDsp {
public:
    static constexpr int N_FFT = 4096;
    static constexpr int HOP = 1024;
    static constexpr int FRAMES = 2;
    static constexpr int BINS = N_FFT / 2 + 1;            // 2049
    static constexpr int STEREO_CHANNELS = 2;
    static constexpr int BLOCK = HOP * FRAMES;            // 2048
    static constexpr int TAIL = N_FFT - HOP;              // 3072
    static constexpr int MODEL_DELAY = 6144;              // 3072 STFT + 3072 lookahead
    static constexpr int HISTORY = MODEL_DELAY;           // samples kept per channel
    static constexpr int CAT_LEN = TAIL + BLOCK;          // 5120
    static constexpr int TENSOR_SIZE = 4 * BINS * FRAMES; // 16392

    // Energy floor for the ratio and a silence gate: when the downmix bin is
    // below MASK_SILENCE, model noise must not turn into a full-removal mask on
    // a channel whose content cancelled out of the downmix.  Above the gate the
    // ratio is untouched, so an exact-mask (Y=X) reconstruction stays clean.
    static constexpr float MASK_EPS = 1e-12f;
    static constexpr float MASK_SILENCE = 1e-8f;

    explicit StarryMaskDsp(int channels);
    ~StarryMaskDsp();

    StarryMaskDsp(const StarryMaskDsp&) = delete;
    StarryMaskDsp& operator=(const StarryMaskDsp&) = delete;

    int channels() const { return channels_; }

    /** Zero the input histories and the overlap-add tail (seek / flush / re-arm). */
    void reset();

    /**
     * pcm:           interleaved 44.1 kHz PCM [BLOCK * channels] for [S, S+BLOCK).
     * downmix:       interleaved stereo 44.1 kHz downmix [BLOCK * 2] of the same
     *                block (the array fed to StarryStreamDsp::analyze for it).
     * vocals_tensor: model output [TENSOR_SIZE], layout
     *                ((plane * BINS + bin) * FRAMES + frame) with planes
     *                L.real, L.imag, R.real, R.imag.
     * out:           interleaved vocal component [BLOCK * channels] for
     *                [S - MODEL_DELAY, S - MODEL_DELAY + BLOCK).
     * `out` must not alias `pcm` or `downmix`.
     */
    void apply(const float* pcm, const float* downmix,
               const float* vocals_tensor, float* out);

    /**
     * Scalar vocal mask in [0, 1] for one bin from aligned stereo X (input STFT)
     * and Y (model vocal STFT):
     *   eX = |XL|^2 + |XR|^2,  eY = |YL|^2 + |YR|^2
     *   ratio = min(1, sqrt(eY / (eX + MASK_EPS)))
     *   gate  = (eX >= MASK_SILENCE) ? 1 : eX / MASK_SILENCE
     *   mask  = ratio * gate
     * Exposed so host tests can check the formula directly.
     */
    static float maskForBin(float xl_re, float xl_im, float xr_re, float xr_im,
                            float yl_re, float yl_im, float yr_re, float yr_im);

private:
    /** Compute mask_[] for one frame from the downmix history and the model tensor. */
    void computeMaskFrame(int frame, const float* vocals_tensor);
    /** Window + FFT + mask + iFFT + OLA of one frame for every channel. */
    void synthesizeFrame(int frame);

    const int channels_;
    kiss_fftr_cfg fwd_ = nullptr;
    kiss_fftr_cfg inv_ = nullptr;

    std::vector<float> window_;        // N_FFT periodic Hann
    std::vector<float> synth_win_;     // N_FFT, window / 1.5
    std::vector<float> history_;       // HISTORY * channels, samples [S-HISTORY, S)
    std::vector<float> down_history_;  // HISTORY * 2, downmix [S-HISTORY, S)
    std::vector<float> ola_;           // TAIL * channels, [W_0, W_0 + TAIL)
    std::vector<float> cat_;           // CAT_LEN * channels
    std::vector<float> scratch_;       // N_FFT
    std::vector<kiss_fft_cpx> cpx_;    // BINS
    std::vector<float> mask_;          // BINS
    std::vector<float> x_l_re_, x_l_im_, x_r_re_, x_r_im_;  // BINS each
};

}  // namespace sing
