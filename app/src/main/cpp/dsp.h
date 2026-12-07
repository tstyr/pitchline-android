#pragma once

#include <vector>

namespace pitchline {
struct Pitch {
    float hz = 0;
    float confidence = 0;
};

struct PitchEstimate {
    Pitch raw;
    Pitch selected;
};

std::vector<PitchEstimate> trackPitch(const float* audio, int frames, int channels, int rate, int hop,
                                      int first, int count, bool precise);
std::vector<Pitch> detect(const float* audio, int frames, int channels, int rate, int hop, int first, int count);
constexpr int rmvpeBins = 360;
std::vector<PitchEstimate> trackSalience(const float* salience, const float* overlap, int overlapFrames,
                                       const float* rms, int frames, bool strict,
                                       const float* mono = nullptr, int samples = 0, int first = 0, bool isolated = false);
std::vector<float> resynthesize(const float* audio, int frames, int channels, int rate, int hop,
                                int origin, const float* f0, const float* cents, const float* formant, int count);
float cepstralProminence(const float* magnitudes, int bins, int sampleRate, float hz);
std::vector<float> magnitudeSpectrum(const float* audio, int frames, int channels);
std::vector<float> resample(const float* audio, int frames, int channels, int sourceRate,
                            int destinationRate, double firstSourceFrame, int outputFrames);
constexpr int fftSize = 4096;
constexpr int spectralHop = 1024;
constexpr int bins = fftSize / 2 + 1;
int spectralFrames(int frames);
std::vector<float> stft(const float* audio, int frames);
std::vector<float> istft(const float* spectrum, const float* estimate, int frames);
}
