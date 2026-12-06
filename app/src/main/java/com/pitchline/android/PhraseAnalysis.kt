package com.pitchline.android

import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class RangeTone(val low: Int, val high: Int, val centroidHz: Double, val relativeH2Db: Double?)

data class PhraseReport(
    val firstVoiced: Double,
    val lastVoiced: Double,
    val voicedSeconds: Double,
    val longestSustain: Double,
    val meanGap: Double?,
    val pitchMovePerSecond: Double?,
    val chromaticOffset: Double,
    val pitchSpreadCents: Double?,
    val levelSpreadDb: Double?,
    val attack: PitchAttack?,
    val tailCents: Double?,
    val vibrato: VibratoSection?,
    val notes: List<Pair<Int, Double>>,
    val bands: List<RangeTone>,
)

data class PitchAttack(val landingMs: Double?, val overshoot: Double, val undershoot: Double)
data class VibratoSection(val start: Double, val length: Double, val initial: VibratoEstimate, val final: VibratoEstimate)

suspend fun analyzePhrase(file: File, info: AudioInfo, pitch: Analysis, from: Double, to: Double): PhraseReport? {
    val context = currentCoroutineContext()
    val step = pitch.hop.toDouble() / info.rate
    val first = (from.coerceAtLeast(0.0) / step).toInt()
    val last = (ceil(minOf(to, info.seconds) / step).toInt()).coerceAtMost(pitch.f0.size)
    if (last <= first || last - first < 3) return null
    val runs = ArrayList<IntRange>()
    val histogram = DoubleArray(128)
    val levelStats = RunningVariation()
    val movement = RunningVariation()
    var grid = 0.0
    var count = 0
    var currentStart = -1
    var previous = Float.NaN
    for (index in first until last) {
        if (index % 2048 == 0) context.ensureActive()
        val hz = pitch.f0[index]
        if (hz <= 0 || pitch.confidence[index] < 0.70f) {
            if (currentStart >= 0) runs += currentStart until index
            currentStart = -1
            previous = Float.NaN
            continue
        }
        if (currentStart < 0) currentStart = index
        val note = midi(hz)
        val rounded = note.roundToInt().coerceIn(0, 127)
        histogram[rounded] += step
        grid += abs(note - rounded) * 100
        count++
        if (previous.isFinite()) movement.add(abs(note - previous) * 100 / step)
        previous = note
        pitch.rms?.get(index)?.takeIf { it > 0.0001f }?.let { levelStats.add(20 * log10(it.toDouble())) }
    }
    if (currentStart >= 0) runs += currentStart until last
    if (runs.isEmpty()) return null
    val longest = runs.maxBy { it.last - it.first }
    val stable = pitchSpread(pitch, longest, step)
    val vibrato = vibratoSection(pitch, info.rate, longest)
    val tailLength = (0.09 / step).roundToInt().coerceAtLeast(2)
    val tail = if (longest.last - longest.first >= 2 * tailLength) {
        fun mean(from: Int, until: Int) = (from until until).map { midi(pitch.f0[it]).toDouble() }.average()
        (mean(longest.last - tailLength + 1, longest.last + 1) -
            mean(longest.last - 2 * tailLength + 1, longest.last - tailLength + 1)) * 100
    } else null
    val tones = listOf(0..53, 54..65, 66..127).mapNotNull { band ->
        val estimates = ArrayList<VoiceSpectrum>()
        var prior = -5.0
        val stride = maxOf(1, (last - first) / 800)
        for (index in first until last step stride) {
            val time = index * step
            val hz = pitch.f0[index]
            if (time - prior < 0.3 || hz <= 0 || midi(hz).roundToInt() !in band || pitch.confidence[index] < 0.82f) continue
            // Compare steady regions at similar pitch. Very short onsets and noise rarely have a stable neighboring F0.
            val neighbor = pitch.pitchAt(time + 0.035, info.rate)
            if (neighbor <= 0 || abs(midi(neighbor) - midi(hz)) > 0.35f) continue
            context.ensureActive()
            val estimate = analyzeSpectrum(file, info, pitch, time) ?: continue
            if (estimate.centroidHz != null) estimates += estimate
            prior = time
            if (estimates.size == 7) break
        }
        if (estimates.size < 2) null else {
            val harmonics = estimates.mapNotNull { it.harmonics.getOrNull(1)?.toDouble() }
            RangeTone(band.first, band.last, estimates.mapNotNull(VoiceSpectrum::centroidHz).average(),
                harmonics.takeIf(List<Double>::isNotEmpty)?.average())
        }
    }
    val gaps = runs.zipWithNext { a, b -> (b.first - a.last - 1) * step }
    return PhraseReport(runs.first().first * step, runs.last().last * step, count * step,
        (longest.last - longest.first + 1) * step, gaps.takeIf(List<Double>::isNotEmpty)?.average(),
        movement.mean.takeIf { movement.count > 2 }, grid / count, stable, levelStats.deviation(), pitchAttack(pitch, longest, step),
        tail, vibrato, histogram.indices.sortedByDescending { histogram[it] }.filter { histogram[it] > 0 }.take(12)
            .map { it to histogram[it] * 100 / (step * count) }, tones)
}

private class RunningVariation {
    var count = 0
        private set
    var mean = 0.0
        private set
    private var rest = 0.0
    fun add(x: Double) {
        val delta = x - mean
        mean += delta / ++count
        rest += delta * (x - mean)
    }
    fun deviation() = if (count < 4) null else sqrt((rest / count).coerceAtLeast(0.0))
}

private fun pitchSpread(pitch: Analysis, run: IntRange, step: Double): Double? {
    if ((run.last - run.first) * step < 0.32) return null
    if (run.maxOf { midi(pitch.f0[it]) } - run.minOf { midi(pitch.f0[it]) } > 2.3f) return null
    val stats = RunningVariation()
    for (index in run) stats.add(midi(pitch.f0[index]) * 100.0)
    return stats.deviation()
}

private fun pitchAttack(pitch: Analysis, run: IntRange, step: Double): PitchAttack? {
    val stableFrames = (0.14 / step).roundToInt().coerceAtLeast(4)
    if (run.last - run.first <= stableFrames * 2) return null
    val settled = (run.last - stableFrames + 1..run.last).map { midi(pitch.f0[it]) }.sorted()
    if (settled.last() - settled.first() > 0.75f) return null
    val center = settled[settled.size / 2]
    val until = minOf(run.last - stableFrames, run.first + (0.55 / step).roundToInt())
    val early = (run.first..until).map { (midi(pitch.f0[it]) - center) * 100.0 }
    // Broad pitch changes indicate a melody crossing the interval rather than a single note attack.
    if (early.max() - early.min() > 360) return null
    val at = (0..early.size - 4).firstOrNull { i -> (i..i + 3).all { abs(early[it]) <= 35 } }
    val peak = early.take(maxOf(1, (at ?: early.size) + 1))
    return PitchAttack(at?.let { it * step * 1000 }, peak.max().coerceAtLeast(0.0), peak.min().coerceAtMost(0.0))
}

private fun vibratoSection(pitch: Analysis, rate: Int, run: IntRange): VibratoSection? {
    val step = pitch.hop.toDouble() / rate
    val width = ceil(0.68 / step).toInt()
    val hop = maxOf(1, (0.18 / step).roundToInt())
    var first = -1
    var last = -1
    var leading: VibratoEstimate? = null
    var trailing: VibratoEstimate? = null
    for (at in run.first..run.last - width + 1 step hop) {
        val estimate = estimateVibrato(Note(0L, at, at + width, midi(pitch.f0[at])), pitch, rate)
        if (estimate == null) {
            if (leading != null) break
            continue
        }
        if (leading == null) { first = at; leading = estimate }
        last = at + width
        trailing = estimate
    }
    return if (leading == null || trailing == null || last <= first) null
        else VibratoSection((first - run.first) * step, (last - first) * step, leading, trailing)
}
