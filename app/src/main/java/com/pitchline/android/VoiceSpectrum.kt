package com.pitchline.android

import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

data class VoiceSpectrum(
    val hz: Float,
    val bins: FloatArray,
    val binHz: Float,
    val harmonics: List<Float?>,
    val centroidHz: Double?,
    val slopeDbOctave: Double?,
    val estimatedFormants: List<Int>,
    val vibrato: VibratoEstimate?,
    val hnrDb: Double?,
    val cppDb: Float?,
)

fun analyzeSpectrum(file: File, info: AudioInfo, analysis: Analysis, time: Double): VoiceSpectrum? {
    if (time < 0 || time >= info.seconds) return null
    val length = (info.rate * 0.060).roundToInt()
    val start = (time * info.rate).roundToLong() - length / 2
    val low = start.coerceAtLeast(0)
    val high = minOf(info.frames, start + length)
    if (high <= low) return null
    val pcm = FloatArray(length * info.channels)
    PcmReader(file, info.channels).use {
        it.read(low, (high - low).toInt()).copyInto(pcm, ((low - start) * info.channels).toInt())
    }
    val bins = NativeDsp.magnitudeSpectrum(pcm, info.channels)
    val binHz = info.rate.toFloat() / (2 * (bins.size - 1))
    val center = (time * info.rate / analysis.hop).roundToInt().coerceIn(0, analysis.f0.lastIndex)
    val hz = analysis.f0[center]
    val maximum = bins.max()
    if (maximum < 0.000025f) return null
    val amplitudes = if (hz <= 0 || analysis.confidence[center] < 0.75f) emptyList() else (1..16).map { harmonic ->
        val peak = hz * harmonic / binHz
        val radius = (maxOf(1.5f * binHz, 0.02f * harmonic * hz) / binHz)
        if (peak + radius >= bins.lastIndex) null else {
            val first = maxOf(1, (peak - radius).roundToInt())
            val last = minOf(bins.lastIndex, (peak + radius).roundToInt())
            (first..last).maxOfOrNull { bins[it] }?.takeIf { it > maximum * 0.001f }
        }
    }
    val fundamental = amplitudes.firstOrNull()
    val harmonics = amplitudes.map { if (it == null || fundamental == null) null else 20f * log10(it / fundamental) }
    var total = 0.0
    var weighted = 0.0
    for (i in 1 until bins.size) {
        val magnitude = bins[i]
        if (magnitude < maximum * 0.001f) continue
        val power = magnitude.toDouble() * magnitude
        total += power
        weighted += power * i * binHz
    }
    val points = harmonics.mapIndexedNotNull { i, db -> db?.let { log2(i + 1.0) to it.toDouble() } }
    val slope = if (points.size < 4) null else {
        val x = points.map { it.first }.average()
        val y = points.map { it.second }.average()
        points.sumOf { (a, b) -> (a - x) * (b - y) } / points.sumOf { (a, _) -> (a - x) * (a - x) }
    }
    val formants = if (hz in 70f..330f && analysis.confidence[center] >= 0.82f && info.rate >= 10000) {
        estimateFormants(pcm, info.channels, info.rate)
    } else emptyList()
    val periodic = hz in 68f..500f && analysis.confidence[center] >= 0.80f
    return VoiceSpectrum(hz, bins, binHz, harmonics, if (total > 0) weighted / total else null, slope,
        formants, vibratoAround(analysis, center, info.rate),
        if (periodic) periodicHnr(pcm, info, hz) else null,
        if (periodic) NativeDsp.cepstralProminence(bins, info.rate, hz).takeIf { it > 0 } else null)
}

private fun periodicHnr(pcm: FloatArray, info: AudioInfo, hz: Float): Double? {
    val frames = pcm.size / info.channels
    val period = info.rate / hz
    val skip = maxOf(1, info.rate / 22000)
    var best = 0.0
    for (lag in (period * 0.96f).roundToInt()..(period * 1.04f).roundToInt() step skip) {
        var correlation = 0.0
        var squareA = 0.0
        var squareB = 0.0
        for (channel in 0 until info.channels) {
            val mean = (0 until frames).sumOf { pcm[it * info.channels + channel].toDouble() } / frames
            for (i in lag until frames step skip) {
                val a = pcm[i * info.channels + channel] - mean
                val b = pcm[(i - lag) * info.channels + channel] - mean
                correlation += a * b
                squareA += a * a
                squareB += b * b
            }
        }
        val normal = sqrt(squareA * squareB)
        if (normal > 1e-10) best = maxOf(best, correlation / normal)
    }
    return if (best < 0.12) null else best.coerceAtMost(0.999).let { 10 * log10(it / (1 - it)) }
}

private fun vibratoAround(analysis: Analysis, center: Int, rate: Int): VibratoEstimate? {
    val pitch = analysis.f0[center].takeIf { it > 0 }?.let(::midi) ?: return null
    val reach = (rate * 1.2 / analysis.hop).roundToInt()
    fun stable(index: Int) = analysis.f0[index] > 0 && abs(midi(analysis.f0[index]) - pitch) < 1.5
    var first = center
    var last = center
    while (first > maxOf(0, center - reach) && stable(first - 1)) first--
    while (last < minOf(analysis.f0.lastIndex, center + reach) && stable(last + 1)) last++
    return estimateVibrato(Note(0, first, last + 1, pitch), analysis, rate)
}

private fun estimateFormants(input: FloatArray, channels: Int, rate: Int): List<Int> {
    val order = 12
    val targetRate = 10000
    val frames = input.size / channels
    val channel = if (channels == 1) 0 else {
        val balance = (0 until frames).sumOf {
            val left = input[2 * it].toDouble()
            val right = input[2 * it + 1].toDouble()
            left * left - right * right
        }
        if (balance >= 0) 0 else 1
    }
    val mono = FloatArray(frames) { input[it * channels + channel] }
    val samples = NativeDsp.resample(mono, 1, rate, targetRate, 0.0, (frames.toDouble() * targetRate / rate).toInt())
    val windowed = DoubleArray(samples.size) { i ->
        (samples[i] - 0.96 * samples.getOrElse(i - 1) { 0f }) * (0.54 - 0.46 * cos(2 * PI * i / (samples.size - 1)))
    }
    val correlation = DoubleArray(order + 1) { lag ->
        (lag until windowed.size).sumOf { windowed[it] * windowed[it - lag] }
    }
    var power = correlation[0]
    if (power < 1e-9) return emptyList()
    val coefficients = DoubleArray(order + 1).apply { this[0] = 1.0 }
    for (step in 1..order) {
        val sum = (1 until step).sumOf { coefficients[it] * correlation[step - it] }
        val reflection = -(correlation[step] + sum) / power
        if (abs(reflection) >= 0.99) return emptyList()
        val previous = coefficients.copyOf()
        for (i in 1 until step) coefficients[i] = previous[i] + reflection * previous[step - i]
        coefficients[step] = reflection
        power *= 1 - reflection * reflection
    }
    val resolution = 25
    val response = DoubleArray(targetRate / 2 / resolution) { bin ->
        val theta = 2 * PI * bin * resolution / targetRate
        val real = coefficients.indices.sumOf { coefficients[it] * cos(it * theta) }
        val imaginary = coefficients.indices.sumOf { coefficients[it] * sin(it * theta) }
        -10 * log10((real * real + imaginary * imaginary).coerceAtLeast(1e-10))
    }
    val minima = listOf(180, 550, 1400)
    val maxima = listOf(1100, 3000, 4200)
    val estimates = ArrayList<Int>(3)
    for (i in minima.indices) {
        val first = ceil(maxOf(minima[i], (estimates.lastOrNull() ?: 0) + 240).toDouble() / resolution).toInt()
        val last = minOf(response.size - 5, maxima[i] / resolution)
        val peak = (first..last).firstOrNull { j ->
            response[j] > response[j - 1] && response[j] >= response[j + 1] &&
                response[j] - maxOf(response[j - 4], response[j + 4]) >= 1.0
        } ?: break
        estimates += peak * resolution
    }
    return estimates
}

suspend fun toneFindings(
    referenceFile: File, referenceInfo: AudioInfo, reference: Analysis, takeFile: File, track: VocalTrack,
    take: Analysis, sync: VocalSync,
): List<PracticeRegion> {
    val confidence = sync.confidence ?: if (sync != VocalSync()) 0.6f else 0f
    if (confidence < 0.42f) return emptyList()
    val context = currentCoroutineContext()
    val regions = ArrayList<PracticeRegion>()
    val gap = maxOf(0.25, referenceInfo.seconds / 90)
    var time = 0.12
    var prior = -1.0
    while (time + 0.12 < referenceInfo.seconds && regions.size < 24) {
        context.ensureActive()
        val before = time - 0.10
        val after = time + 0.10
        val takeBefore = sync.pitchTime(before)
        val takeAfter = sync.pitchTime(after)
        fun steady(pitch: Analysis, info: AudioInfo, a: Double, b: Double): Float? {
            val x = pitch.pitchAt(a, info.rate)
            val y = pitch.pitchAt(b, info.rate)
            val p = (a * info.rate / pitch.hop).roundToInt()
            val q = (b * info.rate / pitch.hop).roundToInt()
            return if (x > 0f && y > 0f && abs(midi(x) - midi(y)) < 0.50f &&
                minOf(pitch.confidence.getOrElse(p) { 0f }, pitch.confidence.getOrElse(q) { 0f }) >= 0.80f) x else null
        }
        val a = steady(reference, referenceInfo, before, after)
        val b = steady(take, track.info, takeBefore, takeAfter)
        if (a != null && b != null && abs(midi(a) - midi(b) + (sync.confirmedKeyCents ?: 0) / 100f) < 0.65f && time - prior >= 0.65) {
            val refA = analyzeSpectrum(referenceFile, referenceInfo, reference, before)?.centroidHz
            val refB = analyzeSpectrum(referenceFile, referenceInfo, reference, after)?.centroidHz
            val takeA = analyzeSpectrum(takeFile, track.info, take, takeBefore)?.centroidHz
            val takeB = analyzeSpectrum(takeFile, track.info, take, takeAfter)?.centroidHz
            if (refA != null && refB != null && takeA != null && takeB != null && refA > 0 && takeA > 0) {
                val referenceDelta = refB / refA - 1
                val takeDelta = takeB / takeA - 1
                if (abs(referenceDelta) < 0.20 && abs(takeDelta) > 0.36 && abs(takeDelta - referenceDelta) > 0.4) {
                    regions += PracticeRegion(before, after, PracticeFinding.TIMBRE, 100 * takeDelta, confidence * 0.65f)
                    prior = time
                }
            }
        }
        time += gap
    }
    return regions
}
