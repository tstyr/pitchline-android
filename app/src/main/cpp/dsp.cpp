#include "dsp.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <complex>
#include <limits>
#include <stdexcept>

namespace pitchline {
namespace {
constexpr double pi = 3.14159265358979323846;

float interpolate(const float* data, int frames, int channels, int channel, double frame) {
    const int a = static_cast<int>(std::floor(frame));
    const auto sample = [&](int i) { return i >= 0 && i < frames ? data[i * channels + channel] : 0.0f; };
    return sample(a) + static_cast<float>(frame - a) * (sample(a + 1) - sample(a));
}

void fft(std::vector<std::complex<float>>& a, bool inverse) {
    const auto size = static_cast<unsigned>(a.size());
    for (unsigned i = 1, j = 0; i < size; ++i) {
        unsigned bit = size >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) std::swap(a[i], a[j]);
    }
    for (unsigned width = 2; width <= size; width <<= 1) {
        const auto angle = static_cast<float>((inverse ? 2 : -2) * pi / width);
        const std::complex<float> step(std::cos(angle), std::sin(angle));
        for (unsigned i = 0; i < size; i += width) {
            std::complex<float> w(1);
            for (unsigned j = 0; j < width / 2; ++j) {
                const auto u = a[i + j];
                const auto v = a[i + j + width / 2] * w;
                a[i + j] = u + v;
                a[i + j + width / 2] = u - v;
                w *= step;
            }
        }
    }
    if (inverse) for (auto& value : a) value /= static_cast<float>(size);
}

std::vector<float> hann() {
    std::vector<float> w(fftSize);
    for (int i = 0; i < fftSize; ++i) w[i] = static_cast<float>(0.5 - 0.5 * std::cos(2 * pi * i / fftSize));
    return w;
}

int reflect(int i, int frames) {
    if (frames < 2) return 0;
    const int period = 2 * (frames - 1);
    const int wrapped = (i % period + period) % period;
    return std::min(wrapped, period - wrapped);
}
}

std::vector<Pitch> detect(const float* audio, int frames, int channels, int rate, int hop, int first, int count) {
    // Triangular anti-alias filter followed by decimation for the YIN difference function.
    const int stride = std::max(1, rate / 11500);
    const double reducedRate = static_cast<double>(rate) / stride;
    const int reducedFrames = (frames + stride - 1) / stride;
    std::vector<float> mono(reducedFrames);
    for (int i = 0; i < reducedFrames; ++i) {
        for (int d = 1 - stride; d < stride; ++d) {
            const int j = std::clamp(i * stride + d, 0, frames - 1);
            for (int c = 0; c < channels; ++c) {
                mono[i] += audio[j * channels + c] * (stride - std::abs(d));
            }
        }
        mono[i] /= channels * stride * stride;
    }
    const int minLag = std::max(2, static_cast<int>(reducedRate / 1500));
    const int maxLag = static_cast<int>(std::ceil(reducedRate / 65));
    const int width = static_cast<int>(reducedRate * 0.024);
    std::vector<Pitch> result(count);
    std::vector<float> window(width + maxLag + 2);
    std::vector<double> curve(maxLag + 2, 1);
    for (int n = 0; n < count; ++n) {
        const int start = (first + n * hop) / stride - (width + maxLag) / 2;
        for (int i = 0; i < static_cast<int>(window.size()); ++i) {
            window[i] = start + i >= 0 && start + i < reducedFrames ? mono[start + i] : 0;
        }
        double mean = 0, energy = 0;
        for (const auto sample : window) {
            mean += sample;
            energy += sample * sample;
        }
        mean /= window.size();
        if (energy / window.size() - mean * mean < 0.000007) continue;

        double sum = 0;
        for (int lag = 1; lag <= maxLag + 1; ++lag) {
            // Center each candidate's paired windows around the same analysis sample.
            const int offset = (maxLag + 1 - lag) / 2;
            double difference = 0;
            for (int i = offset; i < offset + width; ++i) {
                const float delta = window[i] - window[i + lag];
                difference += delta * delta;
            }
            sum += difference;
            curve[lag] = sum > 1e-12 ? difference * lag / sum : 1.0;
        }
        const auto minimum = [&](int lag) {
            const double slope = curve[lag - 1] - curve[lag + 1];
            const double curvature = curve[lag - 1] - 2 * curve[lag] + curve[lag + 1];
            return curvature > 1e-9 ? std::max(0.0, curve[lag] - slope * slope / (8 * curvature)) : curve[lag];
        };
        int best = minLag;
        int candidate = 0;
        for (int lag = minLag; lag <= maxLag; ++lag) {
            if (curve[lag] < curve[best]) best = lag;
            if (candidate == 0 && curve[lag] <= curve[lag - 1] && curve[lag] <= curve[lag + 1] && minimum(lag) < 0.16) {
                candidate = lag;
            }
        }
        if (candidate == 0) candidate = best;
        if (minimum(candidate) > 0.32) continue;
        // Reject half periods with a large mismatch when their doubled lag fits much better.
        const int doubled = 2 * candidate;
        if (doubled + 2 <= maxLag && minimum(candidate) > 0.065) {
            int local = doubled;
            for (int i = doubled - 2; i <= doubled + 2; ++i) if (curve[i] < curve[local]) local = i;
            if (minimum(local) < minimum(candidate) * 0.37) candidate = local;
        }
        const double left = curve[candidate - 1], mid = curve[candidate], right = curve[candidate + 1];
        const double divisor = left - 2 * mid + right;
        const double correction = divisor > 1e-9 ? std::clamp(0.5 * (left - right) / divisor, -0.5, 0.5) : 0;
        const float hz = static_cast<float>(reducedRate / (candidate + correction));
        if (hz >= 67 && hz <= 1450) result[n] = {hz, static_cast<float>(1 - minimum(candidate))};
    }
    return result;
}

std::vector<PitchEstimate> trackPitch(const float* audio, int frames, int channels, int rate, int hop,
                                      int first, int count, bool precise) {
    if (frames <= 0 || channels < 1 || channels > 2 || rate < 8000 || hop <= 0 || count < 0) {
        throw std::invalid_argument("Invalid pitch analysis parameters");
    }
    constexpr int states = 9; // unvoiced plus the eight strongest period candidates
    struct Candidate {
        Pitch pitch;
        float cost = 0;
        float semitones = 0;
    };
    const int stride = std::max(1, rate / 11500);
    const double reducedRate = static_cast<double>(rate) / stride;
    const int reducedFrames = (frames + stride - 1) / stride;
    std::vector<std::array<float, 2>> reduced(reducedFrames);
    for (int i = 0; i < reducedFrames; ++i) {
        for (int d = 1 - stride; d < stride; ++d) {
            const int j = std::clamp(i * stride + d, 0, frames - 1);
            for (int c = 0; c < channels; ++c) reduced[i][c] += audio[j * channels + c] * (stride - std::abs(d));
        }
        for (int c = 0; c < channels; ++c) reduced[i][c] /= stride * stride;
    }
    const int minLag = std::max(2, static_cast<int>(reducedRate / 1500));
    const int maxLag = static_cast<int>(std::ceil(reducedRate / 65));
    const int maximumWidth = static_cast<int>(reducedRate * 0.032);
    const int radius = (maximumWidth + maxLag + 3) / 2 + 1;
    std::vector<float> window(2 * radius + 1);
    std::vector<double> curve(maxLag + 2, 1);
    std::vector<PitchEstimate> output(count);
    std::vector<std::array<Candidate, states>> lattice(precise ? count : 0);
    std::vector<std::array<unsigned char, states>> previous(precise ? count : 0);
    std::array<float, states> costs{};
    for (int n = 0; n < count; ++n) {
        const int center = (first + n * hop + stride / 2) / stride;
        const auto sample = [&](int i) {
            return i >= 0 && i < reducedFrames ? reduced[i] : std::array<float, 2>{};
        };
        double leftEnergy = 0, rightEnergy = 0, mixEnergy = 0;
        const int core = std::max(1, static_cast<int>(reducedRate * 0.006));
        for (int i = center - core; i <= center + core; ++i) {
            const auto values = sample(i);
            leftEnergy += values[0] * values[0];
            rightEnergy += values[1] * values[1];
            const float sum = values[0] + values[1];
            mixEnergy += 0.25 * sum * sum;
        }
        const double strongest = std::max(leftEnergy, rightEnergy);
        const int channel = channels == 1 ? 0 :
            (mixEnergy < 0.15 * strongest ? (leftEnergy >= rightEnergy ? 0 : 1) : -1);
        std::array<Candidate, states> row{};
        const double rms = std::sqrt(strongest / (2 * core + 1));
        const float unvoicedCost = static_cast<float>(0.32 + 0.035 * std::clamp(std::log10(std::max(rms, 1e-7)) + 3, -2.0, 1.0));
        row[0].cost = rms < 0.00012 ? 0 : unvoicedCost;
        for (int i = 1; i < states; ++i) row[i].cost = std::numeric_limits<float>::infinity();
        int used = 1;
        if (rms >= 0.00012) {
            for (int i = -radius; i <= radius; ++i) {
                const auto values = sample(center + i);
                window[i + radius] = channel >= 0 ? values[channel] : 0.5f * (values[0] + values[1]);
            }
            double sum = 0;
            for (int lag = 1; lag <= maxLag + 1; ++lag) {
                // About 24 ms at high F0, up to 32 ms for low voices.
                const int width = std::clamp(2 * lag, static_cast<int>(reducedRate * 0.024), maximumWidth);
                const int begin = radius - (width + lag) / 2;
                double squared = 0;
                for (int i = begin; i < begin + width; ++i) {
                    const float delta = window[i] - window[i + lag];
                    squared += delta * delta;
                }
                const double difference = squared / width;
                sum += difference;
                curve[lag] = sum > 1e-15 ? difference * lag / sum : 1.0;
            }
            for (int lag = minLag; lag <= maxLag; ++lag) {
                const double left = curve[lag - 1], middle = curve[lag], right = curve[lag + 1];
                if (middle > left || middle > right || middle > 0.46) continue;
                const double curvature = left - 2 * middle + right;
                const double correction = curvature > 1e-9 ? std::clamp(0.5 * (left - right) / curvature, -0.5, 0.5) : 0;
                const double mismatch = std::max(0.0, middle - 0.5 * curvature * correction * correction);
                const double period = lag + correction;
                const auto hz = static_cast<float>(reducedRate / period);
                if (hz < 67 || hz > 1450 || mismatch > 0.36) continue;
                // Prefer the shortest period when repeated periods fit nearly equally well.
                const auto cost = static_cast<float>(mismatch + 0.034 * std::log2(period / minLag));
                if (cost >= row.back().cost) continue;
                int index = std::min(used++, states - 1);
                used = std::min(used, states);
                while (index > 1 && cost < row[index - 1].cost) {
                    row[index] = row[index - 1];
                    --index;
                }
                row[index] = {{hz, static_cast<float>(1 - mismatch)}, cost, 12 * std::log2(hz)};
            }
        }
        output[n].raw = row[row[1].cost < row[0].cost ? 1 : 0].pitch;
        if (!precise) {
            output[n].selected = output[n].raw;
            continue;
        }
        lattice[n] = row;
        if (n == 0) {
            for (int j = 0; j < states; ++j) costs[j] = row[j].cost;
            continue;
        }
        std::array<float, states> next;
        next.fill(std::numeric_limits<float>::infinity());
        for (int j = 0; j < used; ++j) {
            for (int k = 0; k < states && std::isfinite(lattice[n - 1][k].cost); ++k) {
                const float jump = std::abs(row[j].semitones - lattice[n - 1][k].semitones);
                // Cap the cost of real leaps. Never replace a candidate with an interpolated pitch.
                const float transition = j == 0 || k == 0 ? (j == k ? 0.0f : 0.12f)
                    : std::min(0.175f, 0.030f * jump);
                const float candidate = costs[k] + transition + row[j].cost;
                if (candidate < next[j]) {
                    next[j] = candidate;
                    previous[n][j] = static_cast<unsigned char>(k);
                }
            }
        }
        const float offset = *std::min_element(next.begin(), next.end());
        for (int j = 0; j < states; ++j) costs[j] = next[j] - offset;
    }
    if (precise && count > 0) {
        int chosen = static_cast<int>(std::min_element(costs.begin(), costs.end()) - costs.begin());
        for (int n = count - 1; n >= 0; --n) {
            output[n].selected = lattice[n][chosen].pitch;
            chosen = previous[n][chosen];
        }
    }
    return output;
}

namespace {
constexpr int rmvpeRate = 16000;
constexpr int rmvpeHop = 160;

float periodicityAt(const float* mono, int samples, int center, float hz) {
    if (!mono || hz <= 0) return 0;
    const float period = rmvpeRate / hz;
    const int width = std::clamp(static_cast<int>(1.5f * period), 320, 480);
    const int lo = std::max(2, static_cast<int>(std::floor(period * 0.975f)));
    const int hi = static_cast<int>(std::ceil(period * 1.025f));
    float best = 0;
    for (int lag = lo; lag <= hi; ++lag) {
        const int left = center - (width + lag) / 2;
        const int end = std::min(left + width, samples - lag);
        const int start = std::max(0, left);
        const int count = end - start;
        if (count < width / 2) continue;

        float a = 0, b = 0, aa = 0, bb = 0, ab = 0;
        for (int i = start; i < end; ++i) {
            const float x = mono[i], y = mono[i + lag];
            a += x;
            b += y;
            aa += x * x;
            bb += y * y;
            ab += x * y;
        }
        // Remove DC so that offset or near-silence cannot look periodic.
        const float variance = (aa - a * a / count) * (bb - b * b / count);
        if (variance > 1e-16f && aa > a * a / count && bb > b * b / count) {
            best = std::max(best, (ab - a * b / count) / std::sqrt(variance));
        }
    }
    return std::min(1.f, best);
}
}

std::vector<PitchEstimate> trackSalience(const float* salience, const float* overlap, int overlapFrames,
                                       const float* rms, int frames, bool strict, const float* mono, int samples, int first, bool isolated) {
    constexpr int states = 5;
    constexpr float missing = 1e6f;
    struct Candidate {
        float cents = 0;
        float score = 0;
        float periodicity = 0;
        float evidence = 0;
    };
    const auto decode = [](const float* activations, int peak) {
        float weight = 0, sum = 0;
        for (int bin = std::max(0, peak - 4); bin <= std::min(rmvpeBins - 1, peak + 4); ++bin) {
            const float activation = std::max(0.f, activations[bin]);
            weight += activation;
            sum += activation * bin;
        }
        return Candidate{1997.3794f + 20 * (weight > 0 ? sum / weight : peak), activations[peak]};
    };
    const auto hz = [](float cents) { return 10 * std::exp2(cents / 1200); };
    std::vector<PitchEstimate> result(frames);
    if (frames == 0) return result;
    // Strong periodicity can recover weak model activations for a known isolated vocal.
    // Leave it disabled for a mix, where a pitched instrument is also periodic.
    const auto periodic = isolated && mono ? trackPitch(mono, samples, 1, rmvpeRate, rmvpeHop, first, frames, true)
                                          : std::vector<PitchEstimate>{};
    std::vector<float> detail(mono ? samples : 0);
    for (int i = 2; i < static_cast<int>(detail.size()); ++i) detail[i] = mono[i] - mono[i - 2];
    std::vector<float> levels(rms, rms + frames);
    std::sort(levels.begin(), levels.end());
    const float noise = std::min(levels[frames / 5], 0.20f * levels[frames * 4 / 5]);
    std::vector<std::array<Candidate, states>> candidates(frames);
    std::vector<Candidate> dominant(frames);
    std::vector<std::array<int, states>> history(frames);
    std::array<float, states> costs{}, next{};
    for (int frame = 0; frame < frames; ++frame) {
        const auto* raw = salience + frame * rmvpeBins;
        const int peak = std::max_element(raw, raw + rmvpeBins) - raw;
        const auto model = decode(raw, peak);
        result[frame].raw = {model.score >= 0.12f ? hz(model.cents) : 0, model.score};
        std::array<float, rmvpeBins> mixed;
        const float* scores = raw;
        if (frame < overlapFrames) {
            const auto* earlier = overlap + frame * rmvpeBins;
            const float weight = (frame + 0.5f) / overlapFrames;
            for (int bin = 0; bin < rmvpeBins; ++bin) mixed[bin] = earlier[bin] + weight * (raw[bin] - earlier[bin]);
            scores = mixed.data();
        }
        auto& row = candidates[frame];
        const auto add = [&](Candidate candidate) {
            for (int slot = 1; slot < states; ++slot) {
                if (candidate.score > row[slot].score) {
                    for (int tail = states - 1; tail > slot; --tail) row[tail] = row[tail - 1];
                    row[slot] = candidate;
                    break;
                }
            }
        };
        for (int bin = 0; bin < rmvpeBins; ++bin) {
            if (scores[bin] < 0.16f || (bin > 0 && scores[bin - 1] >= scores[bin]) ||
                (bin + 1 < rmvpeBins && scores[bin + 1] > scores[bin])) continue;
            add(decode(scores, bin));
        }
        if (!periodic.empty() && row[1].score < 0.41f && frame >= 2 && frame + 2 < frames) {
            const auto center = periodic[frame].selected;
            const auto begin = periodic.begin() + frame - 2;
            if (center.hz > 0 && std::all_of(begin, begin + 5, [&](const PitchEstimate& item) {
                const auto point = item.selected;
                return point.confidence >= 0.97f && point.hz > 0 && std::abs(std::log2(point.hz / center.hz)) <= 0.075f;
            })) {
                add({1200 * std::log2(center.hz / 10), 0.53f});
            }
        }
        const float level = std::max(rms[frame], frame > 0 ? rms[frame - 1] : 0.f);
        const float quiet = std::clamp(1 - level / std::max(0.00012f, 2.2f * noise), 0.f, 1.f);
        for (int state = 1; state < states; ++state) {
            auto& candidate = row[state];
            if (candidate.score == 0 || level < 0.000012f) continue;
            candidate.periodicity = periodicityAt(mono, samples, first + frame * rmvpeHop, hz(candidate.cents));
            // Periodic accompaniment can compete with the singer. Treat low periodicity as
            // evidence against ambiguous model peaks, while allowing strong RMVPE detections.
            const float required = 0.30f + 0.55f * std::max(0.f, 0.72f - candidate.score) + 0.16f * quiet;
            float support = candidate.periodicity;
            if (mono && support < 0.65f) {
                // A quiet voice can be periodic above a louder, low-pitched accompaniment.
                // Keep the broadband measure for octave decisions.
                const float upper = periodicityAt(detail.data(), samples, first + frame * rmvpeHop, hz(candidate.cents));
                support = std::max(support, upper - 0.08f);
            }
            if (mono && candidate.score < 0.72f + 0.08f * quiet && support < required) continue;
            candidate.evidence = mono ? std::clamp(candidate.score + 0.08f * (support - 0.65f)
                        - 0.08f * quiet * (1 - candidate.periodicity), 0.f, 1.f) : candidate.score;
        }
        dominant[frame] = row[1];
    }
    if (mono) {
        // Repair short octave excursions only when both sides support the same octave
        // and the alternate period is present in this frame's audio.
        for (int frame = 0; frame < frames; ++frame) {
            const auto current = dominant[frame];
            if (current.evidence == 0) continue;
            const auto anchor = [&](int direction) {
                for (int step = 1; step <= 8; ++step) {
                    const int at = frame + step * direction;
                    const int next = at + direction;
                    if (next < 0 || next >= frames) break;
                    const auto a = dominant[at], b = dominant[next];
                    const float jump = std::abs(a.cents - current.cents);
                    if (jump >= 1100 && jump <= 1300 && a.evidence > 0 && b.evidence > 0 &&
                        a.periodicity >= 0.65f && b.periodicity >= 0.65f &&
                        a.score >= 0.62f && b.score >= 0.62f && std::abs(a.cents - b.cents) <= 85) {
                        return Candidate{0.5f * (a.cents + b.cents), 0.5f * (a.score + b.score)};
                    }
                }
                return Candidate{};
            };
            const auto before = anchor(-1), after = anchor(1);
            if (before.score == 0 || after.score == 0 || std::abs(before.cents - after.cents) > 100 ||
                current.score + 0.035f >= 0.5f * (before.score + after.score)) continue;
            const bool raise = before.cents > current.cents;
            const float corrected = current.cents + (raise ? 1200 : -1200);
            const float alternate = periodicityAt(mono, samples, first + frame * rmvpeHop, hz(corrected));
            // A period also repeats at twice its length. Require stronger evidence
            // to lower an estimated pitch than to prefer the shorter period.
            if (alternate < 0.68f || alternate < current.periodicity + (raise ? -0.12f : 0.12f)) continue;
            auto& row = candidates[frame];
            row[1] = {corrected, current.score, alternate, current.evidence};
        }
    }
    for (int frame = 0; frame < frames; ++frame) {
        const auto& row = candidates[frame];
        const float threshold = strict ? 0.39f : 0.37f;
        for (int state = 0; state < states; ++state) {
            auto& predecessor = history[frame][state];
            if (state != 0 && row[state].evidence == 0) {
                next[state] = missing;
                continue;
            }
            const float emission = state == 0 ? 0 : threshold - row[state].evidence;
            if (frame == 0) {
                next[state] = emission;
                continue;
            }
            next[state] = missing;
            for (int previous = 0; previous < states; ++previous) {
                float transition = 0;
                if ((previous == 0) != (state == 0)) {
                    transition = 0.14f;
                } else if (state != 0) {
                    const float jump = std::abs(row[state].cents - candidates[frame - 1][previous].cents);
                    transition = std::min(0.38f, std::max(0.f, jump - 75) * 0.00048f);
                    if (jump > 1060 && jump < 1340) {
                        const auto left = candidates[frame - 1][previous];
                        const auto right = row[state];
                        const float support = std::min({left.score, left.periodicity, right.score, right.periodicity});
                        const float reliable = std::clamp((support - 0.70f) / 0.20f, 0.f, 1.f);
                        transition += (strict ? 0.26f : 0.22f) * (1 - 0.65f * reliable);
                    }
                }
                const float cost = costs[previous] + transition + emission;
                if (cost < next[state]) {
                    next[state] = cost;
                    predecessor = previous;
                }
            }
        }
        costs = next;
    }
    int state = std::min_element(costs.begin(), costs.end()) - costs.begin();
    for (int frame = frames - 1; frame >= 0; --frame) {
        candidates[frame][0] = candidates[frame][state];
        state = history[frame][state];
    }
    for (int start = 0; start < frames;) {
        if (candidates[start][0].evidence == 0) {
            ++start;
            continue;
        }
        int end = start + 1;
        while (end < frames && candidates[end][0].evidence > 0) ++end;
        const bool isolatedWeak = mono && end - start <= 2 &&
            std::all_of(candidates.begin() + start, candidates.begin() + end, [](const auto& row) {
                return row[0].score < 0.72f && row[0].periodicity < 0.78f;
            });
        if (!isolatedWeak) {
            for (int frame = start; frame < end; ++frame) {
                const auto chosen = candidates[frame][0];
                result[frame].selected = {hz(chosen.cents), chosen.evidence};
            }
        }
        start = end;
    }
    return result;
}

std::vector<float> resynthesize(const float* audio, int frames, int channels, int rate, int hop,
                                int origin, const float* f0, const float* cents, const float* formant, int count) {
    std::vector<float> out(audio, audio + frames * channels);
    std::vector<float> wet(frames * channels);
    std::vector<float> weights(frames);
    std::vector<float> mono(frames);
    for (int i = 0; i < frames; ++i) {
        for (int c = 0; c < channels; ++c) mono[i] += audio[i * channels + c] / channels;
    }
    if (channels == 2) {
        double mixEnergy = 0, leftEnergy = 0, rightEnergy = 0;
        for (int i = 0; i < frames; ++i) {
            mixEnergy += mono[i] * mono[i];
            leftEnergy += audio[2 * i] * audio[2 * i];
            rightEnergy += audio[2 * i + 1] * audio[2 * i + 1];
        }
        if (mixEnergy < 0.15 * std::max(leftEnergy, rightEnergy)) {
            const int channel = leftEnergy >= rightEnergy ? 0 : 1;
            for (int i = 0; i < frames; ++i) mono[i] = audio[2 * i + channel];
        }
    }
    const auto sampleTrack = [count, hop, origin](const float* track, double frame) {
        const double position = std::clamp((frame - origin) / hop, 0.0, static_cast<double>(count - 1));
        const int j = static_cast<int>(position);
        return track[j] + (track[std::min(j + 1, count - 1)] - track[j]) * (position - j);
    };
    // Close short gaps around zero crossings of a continuous edit so phase is not mixed twice per vibrato cycle.
    std::vector<float> editedRegion(count);
    const int maximumGap = std::max(1, static_cast<int>(0.12 * rate / hop));
    for (int i = 0, previous = -maximumGap - 1; i < count; ++i) {
        if (f0[i] <= 0) { previous = -maximumGap - 1; continue; }
        if (std::abs(cents[i]) <= 0.15f && std::abs(formant[i]) <= 0.15f) continue;
        if (i - previous <= maximumGap) std::fill(editedRegion.begin() + previous, editedRegion.begin() + i, 1.0f);
        editedRegion[i] = 1.0f;
        previous = i;
    }
    const auto pulse = [&](int previous, int estimate, double period, int end) {
        const int reach = std::max(1, static_cast<int>(period * 0.18));
        const int radius = std::max(2, static_cast<int>(period * 0.31));
        int best = estimate;
        double bestScore = -10;
        for (int test = std::max(previous + 1, estimate - reach); test <= std::min(end - 1, estimate + reach); ++test) {
            double product = 0, a = 1e-10, b = 1e-10;
            for (int d = -radius; d <= radius; d += 2) {
                const float x = mono[std::clamp(previous + d, 0, frames - 1)];
                const float y = mono[std::clamp(test + d, 0, frames - 1)];
                product += x * y;
                a += x * x;
                b += y * y;
            }
            const double score = product / std::sqrt(a * b) - 0.035 * std::abs(test - estimate) / reach;
            if (score > bestScore) { bestScore = score; best = test; }
        }
        return best;
    };

    for (int a = 0; a < count;) {
        if (f0[a] <= 0) { ++a; continue; }
        int b = a + 1;
        while (b < count && f0[b] > 0) ++b;
        bool edited = false;
        for (int i = a; i < b; ++i) {
            if (std::abs(cents[i]) > 0.15 || std::abs(formant[i]) > 0.15) { edited = true; break; }
        }
        const int begin = std::max(0, origin + a * hop);
        const int end = std::min(frames, origin + b * hop);
        a = b;
        if (!edited || end - begin < hop) continue;

        std::vector<int> marks;
        const int initialPeriod = static_cast<int>(rate / sampleTrack(f0, begin));
        const int initialEnd = std::min(end, begin + initialPeriod);
        int mark = static_cast<int>(std::max_element(mono.begin() + begin, mono.begin() + initialEnd) - mono.begin());
        marks.push_back(mark);
        while (true) {
            const double period = rate / std::max(67.0, sampleTrack(f0, mark));
            const int estimate = mark + static_cast<int>(std::lround(period));
            if (estimate >= end) break;
            mark = pulse(mark, estimate, period, end);
            marks.push_back(mark);
        }

        size_t nearest = 0;
        for (double target = marks.front(); target < end;) {
            const double hz = std::max(67.0, sampleTrack(f0, target));
            const double sourcePeriod = rate / hz;
            const double ratio = std::exp2(std::clamp(sampleTrack(cents, target), -1200.0, 1200.0) / 1200);
            const double grainRatio = std::exp2(std::clamp(sampleTrack(formant, target), -600.0, 600.0) / 1200);
            while (nearest + 1 < marks.size() && std::abs(marks[nearest + 1] - target) < std::abs(marks[nearest] - target)) {
                ++nearest;
            }

            // Calibrate fractional-period bias against phase-aligned marks over a short window.
            const size_t radiusMarks = static_cast<size_t>(std::clamp(rate * 0.022 / sourcePeriod, 2.0, 9.0));
            const size_t firstMark = nearest > radiusMarks ? nearest - radiusMarks : 0;
            const size_t lastMark = std::min(nearest + radiusMarks, marks.size() - 1);
            double expected = 0;
            for (size_t index = firstMark; index < lastMark; ++index) {
                const double center = (marks[index] + marks[index + 1]) * 0.5;
                expected += rate / std::max(67.0, sampleTrack(f0, center));
            }
            const double adjustment = expected > 0 ? (marks[lastMark] - marks[firstMark]) / expected : 1.0;
            const double targetPeriod = sourcePeriod * std::clamp(adjustment, 0.98, 1.02) / ratio;
            const double radius = std::max(sourcePeriod / grainRatio, targetPeriod * 0.73);
            const int low = std::max(begin, static_cast<int>(std::ceil(target - radius)));
            const int high = std::min(end, static_cast<int>(std::ceil(target + radius)));
            for (int i = low; i < high; ++i) {
                const double delta = i - target;
                const float weight = static_cast<float>(0.5 + 0.5 * std::cos(pi * delta / radius));
                const double source = marks[nearest] + delta * grainRatio;
                if (source < begin - initialPeriod || source >= end + initialPeriod || source < 0 || source >= frames) continue;
                for (int c = 0; c < channels; ++c) {
                    wet[i * channels + c] += weight * interpolate(audio, frames, channels, c, source);
                }
                weights[i] += weight;
            }
            target += targetPeriod;
        }
        const double fade = std::max(1.0, rate * 0.012);
        for (int i = begin; i < end; ++i) {
            if (weights[i] < 0.035f) continue;
            const double position = std::min({1.0, (i - begin) / fade, (end - 1 - i) / fade,
                                              sampleTrack(editedRegion.data(), i)});
            const float mix = static_cast<float>(0.5 - 0.5 * std::cos(pi * position));
            for (int c = 0; c < channels; ++c) {
                const int index = i * channels + c;
                out[index] += mix * (wet[index] / weights[i] - audio[index]);
            }
        }
    }
    return out;
}

std::vector<float> magnitudeSpectrum(const float* audio, int frames, int channels) {
    if (frames < 8 || frames > 16384 || channels < 1 || channels > 2) {
        throw std::invalid_argument("Invalid spectrum window");
    }
    size_t size = 1;
    while (size < static_cast<size_t>(frames) * 2) size <<= 1;
    std::vector<std::complex<float>> samples(size);
    int channel = 0;
    if (channels == 2) {
        double balance = 0;
        for (int i = 0; i < frames; ++i) {
            const double left = audio[2 * i], right = audio[2 * i + 1];
            balance += left * left - right * right;
        }
        channel = balance < 0 ? 1 : 0;
    }
    double weightSum = 0;
    for (int i = 0; i < frames; ++i) {
        const double weight = 0.5 - 0.5 * std::cos(2 * pi * i / (frames - 1));
        weightSum += weight;
        samples[i] = static_cast<float>(audio[i * channels + channel] * weight);
    }
    fft(samples, false);
    std::vector<float> result(size / 2 + 1);
    for (size_t i = 0; i < result.size(); ++i) result[i] = static_cast<float>(2 * std::abs(samples[i]) / weightSum);
    return result;
}

float cepstralProminence(const float* magnitudes, int bins, int sampleRate, float hz) {
    if (bins < 33 || bins > 16385 || sampleRate <= 0 || hz <= 0) return 0;
    const int size = 2 * (bins - 1);
    if ((size & (size - 1)) != 0) return 0;
    std::vector<std::complex<float>> cepstrum(size);
    for (int i = 0; i < bins; ++i) {
        const float value = 20 * std::log10(std::max(1e-6f, magnitudes[i]));
        cepstrum[i] = value;
        if (i > 0 && i < bins - 1) cepstrum[size - i] = value;
    }
    fft(cepstrum, true);
    const float period = sampleRate / hz;
    const int low = std::max(2, static_cast<int>(sampleRate * 0.002));
    const int high = std::min(size / 2 - 1, static_cast<int>(sampleRate * 0.017));
    const int nearLow = std::max(low, static_cast<int>(period * 0.83f));
    const int nearHigh = std::min(high, static_cast<int>(period * 1.17f));
    if (nearLow >= nearHigh) return 0;
    int peak = nearLow;
    for (int i = nearLow + 1; i <= nearHigh; ++i) if (cepstrum[i].real() > cepstrum[peak].real()) peak = i;
    double sumX = 0, sumY = 0, sumXX = 0, sumXY = 0;
    int count = 0;
    for (int i = low; i <= high; ++i) {
        if (i >= nearLow && i <= nearHigh) continue;
        const double y = cepstrum[i].real();
        sumX += i;
        sumY += y;
        sumXX += static_cast<double>(i) * i;
        sumXY += i * y;
        ++count;
    }
    const double variance = count * sumXX - sumX * sumX;
    if (count < 5 || variance <= 0) return 0;
    const double slope = (count * sumXY - sumX * sumY) / variance;
    const double baseline = (sumY - slope * sumX) / count + slope * peak;
    return static_cast<float>(std::max(0.0, cepstrum[peak].real() - baseline));
}

std::vector<float> resample(const float* audio, int frames, int channels, int sourceRate,
                            int destinationRate, double firstSourceFrame, int outputFrames) {
    std::vector<float> output(outputFrames * channels);
    const double step = static_cast<double>(sourceRate) / destinationRate;
    const double cutoff = std::min(1.0, 1.0 / step) * 0.96;
    const int radius = static_cast<int>(std::ceil(18 / cutoff));
    constexpr int phases = 1024;
    const int width = 2 * radius;
    std::vector<float> kernel((phases + 1) * width);
    for (int phase = 0; phase <= phases; ++phase) {
        const double fraction = static_cast<double>(phase) / phases;
        double sum = 0;
        auto* row = kernel.data() + phase * width;
        for (int k = 0; k < width; ++k) {
            const double x = fraction + radius - 1 - k;
            if (std::abs(x) >= radius) continue;
            const double angle = pi * x;
            const double weight = (std::abs(angle) < 1e-7 ? cutoff : std::sin(angle * cutoff) / angle) *
                (0.42 + 0.5 * std::cos(angle / radius) + 0.08 * std::cos(2 * angle / radius));
            row[k] = static_cast<float>(weight);
            sum += weight;
        }
        for (int k = 0; k < width; ++k) row[k] /= static_cast<float>(sum);
    }
    for (int i = 0; i < outputFrames; ++i) {
        const double p = firstSourceFrame + step * i;
        const int center = static_cast<int>(std::floor(p));
        const int phase = std::clamp(static_cast<int>(std::lround((p - center) * phases)), 0, phases);
        const auto* row = kernel.data() + phase * width;
        for (int k = 0; k < width; ++k) {
            const int at = std::clamp(center - radius + 1 + k, 0, frames - 1);
            for (int c = 0; c < channels; ++c) output[i * channels + c] += row[k] * audio[at * channels + c];
        }
    }
    return output;
}

int spectralFrames(int frames) { return frames / spectralHop + 1; }

std::vector<float> stft(const float* audio, int frames) {
    const auto window = hann();
    std::vector<float> output(spectralFrames(frames) * 2 * bins * 2);
    std::vector<std::complex<float>> spectrum(fftSize);
    for (int t = 0; t < spectralFrames(frames); ++t) {
        const int start = t * spectralHop - fftSize / 2;
        for (int c = 0; c < 2; ++c) {
            for (int i = 0; i < fftSize; ++i) spectrum[i] = audio[2 * reflect(start + i, frames) + c] * window[i];
            fft(spectrum, false);
            for (int b = 0; b < bins; ++b) {
                const int index = ((t * 2 + c) * bins + b) * 2;
                output[index] = spectrum[b].real();
                output[index + 1] = spectrum[b].imag();
            }
        }
    }
    return output;
}

std::vector<float> istft(const float* spectrum, const float* estimate, int frames) {
    const auto window = hann();
    std::vector<float> output(frames * 2);
    std::vector<float> weights(frames);
    std::vector<std::complex<float>> layer(fftSize);
    for (int t = 0; t < spectralFrames(frames); ++t) {
        const int start = t * spectralHop - fftSize / 2;
        const int low = std::max(0, -start);
        const int high = std::min(fftSize, frames - start);
        for (int c = 0; c < 2; ++c) {
            for (int b = 0; b < bins; ++b) {
                const int index = (t * 2 + c) * bins + b;
                const std::complex<float> x(spectrum[index * 2], spectrum[index * 2 + 1]);
                const float magnitude = std::abs(x);
                // Soft mask with the unexplained mixture magnitude as the second source.
                const float vocal = std::clamp(estimate[index], 0.0f, magnitude);
                const float remaining = magnitude - vocal;
                const float mask = vocal * vocal / (vocal * vocal + remaining * remaining + 1e-12f);
                layer[b] = x * mask;
                if (b > 0 && b < fftSize / 2) layer[fftSize - b] = std::conj(layer[b]);
            }
            fft(layer, true);
            for (int i = low; i < high; ++i) output[(start + i) * 2 + c] += layer[i].real() * window[i];
        }
        for (int i = low; i < high; ++i) weights[start + i] += window[i] * window[i];
    }
    for (int i = 0; i < frames; ++i) {
        output[i * 2] /= weights[i];
        output[i * 2 + 1] /= weights[i];
    }
    return output;
}
}
