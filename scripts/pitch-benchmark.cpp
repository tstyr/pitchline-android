#include "dsp.h"
#include <algorithm>
#include <cmath>
#include <vector>

extern "C" void estimate(const float* audio, int frames, int rate, int engine, float* hz) {
    int hop = std::lround(rate * 0.012);
    int count = (frames + hop - 1) / hop;
    const int stride = std::max(1, rate / 11500);
    std::vector<float> confidence(count);
    for (int first = 0; first < count; first += 160) {
        const int length = std::min(160, count - first);
        const int context = engine == 2 ? 24 : 0;
        const int left = std::max(0, first - context);
        const int right = std::min(count, first + length + context);
        int base = std::max(0, left * hop - rate / 20);
        base -= base % stride;
        const int end = std::min(frames, right * hop + rate / 20);
        if (engine == 0) {
            const auto track = pitchline::detect(audio + base, end - base, 1, rate, hop, left * hop - base, right - left);
            for (int i = 0; i < length; ++i) {
                hz[first + i] = track[i].hz;
                confidence[first + i] = track[i].confidence;
            }
        } else {
            const auto track = pitchline::trackPitch(audio + base, end - base, 1, rate, hop, left * hop - base, right - left, engine == 2);
            for (int i = 0; i < length; ++i) hz[first + i] = track[first - left + i].selected.hz;
        }
    }
    if (engine != 0) return;
    const std::vector<float> raw(hz, hz + count);
    for (int i = 0; i < count; ++i) {
        if (confidence[i] < 0.71) hz[i] = 0;
        if (i == 0 || i == count - 1 || raw[i] <= 0 || raw[i - 1] <= 0 || raw[i + 1] <= 0) continue;
        if (std::abs(12 * std::log2(raw[i - 1] / raw[i + 1])) >= 0.45) continue;
        const auto neighbors = std::sqrt(raw[i - 1] * raw[i + 1]);
        if (std::abs(std::abs(12 * std::log2(raw[i] / neighbors)) - 12) < 0.55 && confidence[i] < 0.96) hz[i] = neighbors;
    }
}

extern "C" void rmvpe_track(const float* scores, const float* earlier, int overlap, const float* rms,
                            int count, bool strict, float* hz, const float* audio, int samples, int first, bool isolated) {
    const auto pitch = pitchline::trackSalience(scores, earlier, overlap, rms, count, strict, audio, samples, first, isolated);
    for (int i = 0; i < count; ++i) hz[i] = pitch[i].selected.hz;
}

extern "C" void rmvpe_resample(const float* audio, int frames, int rate, int count, float* out) {
    const auto pcm = pitchline::resample(audio, frames, 1, rate, 16000, 0, count);
    std::copy(pcm.begin(), pcm.end(), out);
}
