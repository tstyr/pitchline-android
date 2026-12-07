package com.pitchline.android

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.sqrt
import kotlin.math.roundToInt

@Serializable
enum class TrackRole(val label: String) {
    REFERENCE("参考ボーカル"), TAKE("自分の歌唱"), PAST_TAKE("過去の歌唱"),
    BACKING("伴奏"), EDITED("編集後の歌唱"), MIDI("MIDIメロディー"),
}

@Serializable
data class SyncPoint(val reference: Double, val take: Double)

@Serializable
data class VocalSync(
    val offset: Double = 0.0,
    val ratio: Double = 1.0,
    val keyCents: Int = 0,
    val confidence: Float? = null,
    val warp: List<SyncPoint> = emptyList(),
    val anchors: List<SyncPoint> = emptyList(),
    val confirmedKeyCents: Int? = null,
) {
    // Audio and rhythm use the measured affine clock. Local DTW is only used for contour matching.
    fun audioTime(reference: Double) = offset + reference * ratio

    fun pitchTime(reference: Double): Double = when {
        anchors.isNotEmpty() -> mappedTime(reference, anchors)
        warp.isNotEmpty() -> mappedTime(reference, warp)
        else -> audioTime(reference)
    }

    fun withAnchor(point: SyncPoint): VocalSync? {
        if (!point.reference.isFinite() || !point.take.isFinite() || point.reference < 0 || point.take < 0) return null
        val points = (anchors.filter { abs(it.reference - point.reference) >= 0.02 } + point).sortedBy(SyncPoint::reference)
        return if (points.zipWithNext().all { (a, b) -> a.take < b.take }) copy(anchors = points) else null
    }

    private fun mappedTime(reference: Double, points: List<SyncPoint>): Double {
        val index = points.binarySearchBy(reference, selector = SyncPoint::reference)
        if (index >= 0) return points[index].take
        val upper = -index - 1
        if (upper == 0) return points.first().take + (reference - points.first().reference) * ratio
        if (upper == points.size) return points.last().take + (reference - points.last().reference) * ratio
        val a = points[upper - 1]
        val b = points[upper]
        return a.take + (reference - a.reference) / (b.reference - a.reference) * (b.take - a.take)
    }
}

@Serializable
data class VocalTrack(
    val id: String,
    val name: String,
    val role: TrackRole,
    val info: AudioInfo,
    val color: Int,
    val gain: Float = 0.8f,
    val muted: Boolean = false,
    val solo: Boolean = false,
    val visible: Boolean = true,
    val added: Long = System.currentTimeMillis(),
    val syncBySource: Map<String, VocalSync> = emptyMap(),
    val details: TakeDetails = TakeDetails(),
    val analysisEngine: PitchEngine? = null,
) {
    fun sync(source: String) = syncBySource[source] ?: VocalSync()
}

@Serializable
data class ComparisonProject(
    val version: Int = 1,
    val tracks: List<VocalTrack> = emptyList(),
    val baseGain: Float = 1f,
    val baseMuted: Boolean = false,
    val baseSolo: Boolean = false,
    val baseVisible: Boolean = true,
    val correctMelodyId: String? = null,
    val baselineTakeId: String? = null,
    val growthReferenceSource: String? = null,
    val phrases: List<MarkedPhrase> = emptyList(),
)

fun Analysis.pitchAt(seconds: Double, rate: Int): Float {
    val index = (seconds * rate / hop).roundToInt()
    return if (seconds >= 0 && index in f0.indices) f0[index] else 0f
}

data class PitchSummary(val lowest: Float, val highest: Float, val practicalLow: Float, val practicalHigh: Float,
                        val voicedSeconds: Double, val medianConfidence: Float)

suspend fun summarizePitch(analysis: Analysis, rate: Int): PitchSummary? {
    val context = currentCoroutineContext()
    val pitches = FloatArray(analysis.f0.size)
    val certainty = FloatArray(analysis.f0.size)
    var count = 0
    for (i in analysis.f0.indices) {
        if (i % 4096 == 0) context.ensureActive()
        if (analysis.f0[i] <= 0) continue
        pitches[count] = analysis.f0[i]
        certainty[count++] = analysis.confidence[i]
    }
    if (count == 0) return null
    pitches.sort(0, count)
    certainty.sort(0, count)
    return PitchSummary(pitches[0], pitches[count - 1], pitches[(count - 1) / 20],
        pitches[(count - 1) * 19 / 20], count * analysis.hop.toDouble() / rate, certainty[count / 2])
}

private const val MAX_SYNC_FRAMES = 3600
private const val MIN_SYNC_STEP = 0.05

private fun contour(analysis: Analysis, info: AudioInfo, step: Double): FloatArray =
    FloatArray(ceil(info.seconds / step).toInt().coerceAtLeast(1)) { index ->
        val time = index * step
        val nearest = (time * info.rate / analysis.hop).roundToInt()
        val hz = analysis.pitchAt(time, info.rate)
        if (hz > 0 && analysis.confidence.getOrElse(nearest) { 0f } >= 0.69f) midi(hz) else Float.NaN
    }

suspend fun alignVocals(
    reference: Analysis, referenceInfo: AudioInfo, take: Analysis, takeInfo: AudioInfo, progress: Progress,
): VocalSync {
    val context = currentCoroutineContext()
    val step = maxOf(MIN_SYNC_STEP, maxOf(referenceInfo.seconds, takeInfo.seconds) / MAX_SYNC_FRAMES)
    val a = contour(reference, referenceInfo, step)
    val b = contour(take, takeInfo, step)
    val firstA = a.indices.firstOrNull { it + 2 < a.size && (it..it + 2).all { i -> a[i].isFinite() } }
    val firstB = b.indices.firstOrNull { it + 2 < b.size && (it..it + 2).all { i -> b[i].isFinite() } }
    if (firstA == null || firstB == null) return VocalSync(confidence = 0f)
    val lastA = a.indexOfLast(Float::isFinite)
    val lastB = b.indexOfLast(Float::isFinite)
    val durationRatio = ((lastB - firstB).toDouble() / (lastA - firstA)).coerceIn(0.7, 1.4)
    val ratios = ((-12..16).map { 1.0 + 0.025 * it } + listOf(durationRatio)).distinct()
    val hop = maxOf(1, (lastA - firstA) / 800)
    val keyScores = FloatArray(25)
    var best = -1.0
    var chosen = VocalSync(confidence = 0f)
    var bestPairs = 0
    val radius = (0.8 / step).roundToInt().coerceIn(2, 16)
    for ((position, ratio) in ratios.withIndex()) {
        context.ensureActive()
        for (delta in -radius..radius) {
            val offset = firstB - firstA * ratio + delta
            keyScores.fill(0f)
            var countA = 0
            var mismatchedVoicing = 0
            var pairs = 0
            for (i in firstA..lastA step hop) {
                val j = (offset + i * ratio).roundToInt()
                val x = a[i]
                val y = b.getOrElse(j) { Float.NaN }
                if (x.isFinite()) countA++
                if (x.isFinite() != y.isFinite()) mismatchedVoicing++
                if (!x.isFinite() || !y.isFinite()) continue
                pairs++
                val difference = y - x
                val key = difference.roundToInt()
                if (key in -12..12) keyScores[key + 12] += 1 - abs(difference - key)
            }
            if (pairs < 6) continue
            val key = keyScores.indices.maxBy { keyScores[it] }
            val coverage = pairs.toDouble() / countA
            val score = keyScores[key] / countA - 0.20 * mismatchedVoicing / countA -
                0.025 * abs(ratio - durationRatio) - 0.004 * abs(delta)
            if (score > best) {
                best = score
                bestPairs = pairs
                chosen = VocalSync(offset * step, ratio, (key - 12) * 100, coverage.toFloat())
            }
        }
        progress((position + 1f) / ratios.size * 0.72f)
    }
    if (bestPairs == 0) return chosen
    var movement = 0
    for (i in firstA + 1..lastA) {
        if (a[i].isFinite() && a[i - 1].isFinite() && abs(a[i] - a[i - 1]) >= 0.7f) movement++
    }
    // A flat section can agree at several offsets. Keep the estimate available for manual review.
    val confidence = (best * (0.52 + 0.48 * (movement / 5.0).coerceIn(0.0, 1.0)) *
        (bestPairs / 24.0).coerceIn(0.0, 1.0)).toFloat().coerceIn(0f, 1f)
    chosen = chosen.copy(confidence = confidence)
    if (confidence < 0.42f) return chosen
    return chosen.copy(warp = contourWarp(a, b, step, chosen) { progress(0.72f + 0.28f * it) })
}

private suspend fun contourWarp(
    a: FloatArray, b: FloatArray, step: Double, sync: VocalSync, progress: Progress,
): List<SyncPoint> {
    val context = currentCoroutineContext()
    val radius = (0.42 / step).roundToInt().coerceIn(2, 12)
    val width = radius * 2 + 1
    val from = maxOf(0, ceil(-sync.offset / sync.ratio / step).toInt())
    val to = minOf(a.lastIndex, ((b.lastIndex - sync.offset / step) / sync.ratio).toInt())
    if (to - from < 5) return emptyList()
    val moves = ByteArray((to - from + 1) * width)
    fun center(i: Int) = (sync.audioTime(i * step) / step).roundToInt()
    var prior = FloatArray(width) { Float.POSITIVE_INFINITY }
    var row = prior.copyOf()
    for (i in from..to) {
        if (i % 64 == 0) {
            context.ensureActive()
            progress((i - from).toFloat() / (to - from))
        }
        val center = center(i)
        val priorCenter = if (i == from) center else center(i - 1)
        row.fill(Float.POSITIVE_INFINITY)
        for (j in 0 until width) {
            val index = center + j - radius
            if (index !in b.indices) continue
            val x = a[i]
            val y = b[index]
            val distance = when {
                x.isFinite() && y.isFinite() -> abs(y - x - sync.keyCents / 100f).coerceAtMost(3.2f)
                !x.isFinite() && !y.isFinite() -> 0f
                else -> 1.65f
            }
            val cost = distance + abs(j - radius) * 0.035f
            if (i == from) {
                row[j] = cost + abs(j - radius) * 0.5f
                continue
            }
            val p = center - priorCenter + j
            val diagonal = prior.getOrElse(p - 1) { Float.POSITIVE_INFINITY }
            val vertical = prior.getOrElse(p) { Float.POSITIVE_INFINITY } + 0.36f
            val horizontal = row.getOrElse(j - 1) { Float.POSITIVE_INFINITY } + 0.36f
            val move = when {
                diagonal <= vertical && diagonal <= horizontal -> 1
                vertical <= horizontal -> 2
                else -> 3
            }
            row[j] = cost + minOf(diagonal, vertical, horizontal)
            moves[(i - from) * width + j] = move.toByte()
        }
        val swap = prior
        prior = row
        row = swap
    }
    var j = prior.indices.minBy { prior[it] + abs(it - radius) * 0.5f }
    if (!prior[j].isFinite()) return emptyList()
    var i = to
    val knots = ArrayList<SyncPoint>()
    val interval = (0.15 / step).roundToInt().coerceAtLeast(1)
    while (i >= from && j in 0 until width) {
        val y = center(i) + j - radius
        val move = moves[(i - from) * width + j].toInt()
        if (move != 3 && (i == from || i == to || (i - from) % interval == 0)) {
            knots += SyncPoint(i * step, y * step)
        }
        if (i == from || move == 0) break
        if (move == 3) {
            j--
        } else {
            i--
            j = y - (if (move == 1) 1 else 0) - center(i) + radius
        }
    }
    progress(1f)
    return knots.asReversed()
}

enum class PracticeFinding(val label: String) {
    SHARP("音程が高い"), FLAT("音程が低い"), LATE("歌い出しが遅い"), EARLY("歌い出しが早い"),
    UNSTEADY("持続音の揺れが大きい"), JUMP("跳躍時の音程差"), LANDING("音程への着地が遅い"),
    LEVEL("音量の急変"), RHYTHM("音の長さが異なる"), TIMBRE("音色の変化"),
}

data class PracticeRegion(
    val start: Double, val end: Double, val type: PracticeFinding, val value: Double, val confidence: Float,
)

suspend fun findPracticeRegions(
    reference: Analysis, referenceInfo: AudioInfo, take: Analysis, takeInfo: AudioInfo, sync: VocalSync,
): List<PracticeRegion> {
    val context = currentCoroutineContext()
    val confidence = sync.confidence ?: if (sync.anchors.isEmpty() && sync == VocalSync()) 0f else 0.6f
    val pitchConfidence = if (sync.anchors.isNotEmpty()) maxOf(0.6f, confidence) else confidence
    if (confidence < 0.42f && sync.anchors.isEmpty()) return emptyList()
    val result = ArrayList<PracticeRegion>()
    val step = maxOf(0.024, referenceInfo.seconds / 100_000)
    var start = 0.0
    var type: PracticeFinding? = null
    var sum = 0.0
    var count = 0
    var minQuality = 1f
    fun finish(end: Double) {
        val kind = type
        if (kind != null && end - start >= 0.12 && count > 0) {
            result += PracticeRegion(start, end, kind, sum / count, minOf(pitchConfidence, minQuality))
        }
    }
    val takeOnsets = ArrayList<Double>()
    val takeStep = take.hop.toDouble() / takeInfo.rate
    for (i in take.f0.indices) {
        if (i % 2048 == 0) context.ensureActive()
        if (isOnset(take, i)) takeOnsets += i * takeStep
    }
    val stable = ArrayDeque<Double>()
    var stableStart = 0.0
    var previousUnsteady = -10.0
    var previousVolumeChange = -10.0
    var previousOnset = -1
    var time = 0.0
    var tick = 0
    while (time < referenceInfo.seconds) {
        if (tick++ % 2048 == 0) context.ensureActive()
        val referenceFrame = (time * referenceInfo.rate / reference.hop).roundToInt()
        val takeFrame = (sync.pitchTime(time) * takeInfo.rate / take.hop).roundToInt()
        val refHz = reference.f0.getOrElse(referenceFrame) { 0f }
        val takeHz = take.f0.getOrElse(takeFrame) { 0f }
        val quality = minOf(reference.confidence.getOrElse(referenceFrame) { 0f }, take.confidence.getOrElse(takeFrame) { 0f })
        val error = if (refHz > 0 && takeHz > 0 && quality >= 0.71f) {
            ((midi(takeHz) - midi(refHz)) * 100 - (sync.confirmedKeyCents ?: 0)).toDouble()
        } else 0.0
        val candidate = when {
            error >= 50 -> PracticeFinding.SHARP
            error <= -50 -> PracticeFinding.FLAT
            else -> null
        }
        if (candidate != type) {
            finish(time)
            type = candidate
            start = time
            sum = 0.0
            count = 0
            minQuality = 1f
        }
        if (candidate != null) {
            sum += error
            count++
            minQuality = minOf(minQuality, quality)
        }
        if (refHz > 0 && takeHz > 0 && quality >= 0.8f) {
            if (stable.isEmpty()) stableStart = time
            stable.addLast(error)
            while (stable.size > maxOf(8, (0.36 / step).toInt())) stable.removeFirst()
            val compareFrom = reference.pitchAt(time - 0.34, referenceInfo.rate)
            if (stable.size >= 8 && time - stableStart >= 0.34 && time - previousUnsteady > 0.8 &&
                compareFrom > 0 && abs(midi(refHz) - midi(compareFrom)) < 0.35f) {
                val mean = stable.average()
                val wobble = sqrt(stable.sumOf { (it - mean) * (it - mean) } / stable.size)
                if (wobble >= 39) {
                    result += PracticeRegion(time - 0.34, time + step, PracticeFinding.UNSTEADY, wobble,
                        pitchConfidence * 0.72f)
                    previousUnsteady = time
                }
            }
            val referenceBefore = ((time - 0.10) * referenceInfo.rate / reference.hop).roundToInt()
            val takeBefore = (sync.audioTime(time - 0.10) * takeInfo.rate / take.hop).roundToInt()
            val clockFrame = (sync.audioTime(time) * takeInfo.rate / take.hop).roundToInt()
            if (time - previousVolumeChange > 0.65 && reference.f0.getOrElse(referenceBefore) { 0f } > 0 &&
                take.f0.getOrElse(takeBefore) { 0f } > 0 && take.f0.getOrElse(clockFrame) { 0f } > 0) {
                val refDelta = amplitudeChange(reference, referenceBefore, referenceFrame)
                val takeDelta = amplitudeChange(take, takeBefore, clockFrame)
                if (takeDelta != null && refDelta != null && abs(takeDelta) >= 10 && abs(takeDelta - refDelta) >= 9) {
                    result += PracticeRegion(time - 0.1, time + step, PracticeFinding.LEVEL, takeDelta, confidence * 0.7f)
                    previousVolumeChange = time
                }
            }
        } else stable.clear()
        // Detect onset delay on the original time axis. Neither DTW nor a manual local anchor removes delay.
        val search = 1 + (step * referenceInfo.rate / reference.hop).toInt()
        if (confidence >= 0.42f) for (i in maxOf(0, referenceFrame - search)..referenceFrame) {
            if (i <= previousOnset || !isOnset(reference, i)) continue
            previousOnset = i
            val referenceTime = i * reference.hop.toDouble() / referenceInfo.rate
            val expected = sync.audioTime(referenceTime)
            val at = takeOnsets.binarySearch(expected).let { if (it >= 0) it else -it - 1 }
            val nearest = listOfNotNull(takeOnsets.getOrNull(at - 1), takeOnsets.getOrNull(at))
                .minByOrNull { abs(it - expected) } ?: continue
            val delay = nearest - expected
            if (abs(delay) in 0.085..0.32) {
                val kind = if (delay > 0) PracticeFinding.LATE else PracticeFinding.EARLY
                result += PracticeRegion(referenceTime, minOf(referenceInfo.seconds, referenceTime + 0.55),
                    kind, delay * 1000, confidence * 0.8f)
            }
            val takeIndex = (nearest / takeStep).roundToInt()
            val referenceLength = voicedLength(reference, i, reference.hop.toDouble() / referenceInfo.rate)
            val takeLength = voicedLength(take, takeIndex, takeStep) / sync.ratio
            val lengthError = takeLength - referenceLength
            if (referenceLength in 0.18..1.2 && takeLength in 0.16..1.5 && abs(lengthError) >= 0.16) {
                result += PracticeRegion(referenceTime, minOf(referenceInfo.seconds, referenceTime + referenceLength),
                    PracticeFinding.RHYTHM, lengthError * 1000, confidence * 0.72f)
            }
        }
        time += step
    }
    finish(referenceInfo.seconds)
    if (pitchConfidence >= 0.42f) {
        val notes = segment(reference, referenceInfo.rate)
        val noteStep = reference.hop.toDouble() / referenceInfo.rate
        for ((previous, next) in notes.zipWithNext()) {
            context.ensureActive()
            if ((next.start - previous.end) * noteStep > 0.22 || abs(next.center - previous.center) < 3.5) continue
            val onset = next.start * noteStep
            val end = minOf(next.end * noteStep, onset + 0.35)
            if (end - onset < 0.16) continue
            val startError = pitchDifference(reference, referenceInfo, take, takeInfo, sync, onset + 0.055)
            val lateError = pitchDifference(reference, referenceInfo, take, takeInfo, sync, end - 0.025)
            if (startError == null || lateError == null || abs(startError) < 65) continue
            if (abs(lateError) >= 60) {
                result += PracticeRegion(onset, end, PracticeFinding.JUMP, lateError, pitchConfidence * 0.8f)
            } else {
                val landing = (2..12).map { onset + it * 0.024 }.firstOrNull { t ->
                    t < end - 0.048 && (0..2).all { j ->
                        pitchDifference(reference, referenceInfo, take, takeInfo, sync, t + j * 0.024)
                            ?.let { abs(it) <= 45 } == true
                    }
                }
                if (landing != null && landing - onset >= 0.12) {
                    result += PracticeRegion(onset, end, PracticeFinding.LANDING, (landing - onset) * 1000,
                        pitchConfidence * 0.73f)
                }
            }
        }
    }
    return result.sortedByDescending { (it.end - it.start) * it.confidence }.take(100).sortedBy(PracticeRegion::start)
}

private fun pitchDifference(
    reference: Analysis, referenceInfo: AudioInfo, take: Analysis, takeInfo: AudioInfo, sync: VocalSync, time: Double,
): Double? {
    val a = reference.pitchAt(time, referenceInfo.rate)
    val b = take.pitchAt(sync.pitchTime(time), takeInfo.rate)
    return if (a > 0 && b > 0) ((midi(b) - midi(a)) * 100 - (sync.confirmedKeyCents ?: 0)).toDouble() else null
}

private fun voicedLength(analysis: Analysis, start: Int, step: Double): Double {
    var end = start
    val limit = minOf(analysis.f0.size, start + (1.6 / step).roundToInt())
    while (end < limit && analysis.f0[end] > 0) end++
    return (end - start) * step
}

private fun amplitudeChange(analysis: Analysis, before: Int, after: Int): Double? {
    val initial = analysis.rms?.getOrNull(before) ?: return null
    val final = analysis.rms.getOrNull(after) ?: return null
    return if (initial > 0.0001 && final > 0.0001) 20 * log10(final.toDouble() / initial) else null
}

private fun isOnset(analysis: Analysis, index: Int): Boolean = index in 5 until analysis.f0.lastIndex &&
    analysis.f0[index] > 0 && analysis.f0[index + 1] > 0 && (index - 5 until index).all { analysis.f0[it] <= 0 }

val comparisonColors = listOf(0xFF83ACFF.toInt(), 0xFFFFAB76.toInt(), 0xFFC4A1F3.toInt(),
    0xFFF18CA7.toInt(), 0xFFF3D570.toInt(), 0xFF86C9C0.toInt())
