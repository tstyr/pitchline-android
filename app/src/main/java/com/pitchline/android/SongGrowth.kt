package com.pitchline.android

import android.content.Context
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Serializable
enum class SeparationUsed(val label: String) {
    UNKNOWN("未記録"), NO("なし"), YES("あり"),
}

@Serializable
data class TakeDetails(
    val recordedOn: String = "",
    val keyChange: Int? = null,
    val processedKeyChange: Int? = null,
    val microphone: String = "",
    val surroundings: String = "",
    val separation: SeparationUsed = SeparationUsed.UNKNOWN,
    val selfRating: Int? = null,
    val memo: String = "",
)

data class GrowthValues(
    val pitchError: Double?,
    val motionError: Double?,
    val sustainVariation: Double?,
    val lowMidi: Double?,
    val highMidi: Double?,
    val toneHz: Double?,
    val midiAccuracy: Double?,
    val midiCoverage: Double?,
)

data class GrowthRow(val track: VocalTrack, val engine: PitchEngine, val date: String, val values: GrowthValues)

data class GrowthReport(val reference: String, val rows: List<GrowthRow>)

data class ScoreMelody(val pitch: Analysis, val info: AudioInfo, val clock: VocalSync)

suspend fun growthValues(
    reference: Analysis, master: AudioInfo, take: Analysis, track: VocalTrack, clock: VocalSync,
    file: File? = null, score: ScoreMelody? = null,
): GrowthValues {
    val context = currentCoroutineContext()
    val summary = summarizePitch(take, track.info.rate)
    val sampling = maxOf(0.036, master.seconds / 32_000)
    val keys = clock.confirmedKeyCents ?: 0
    val validAlignment = clock.confidence?.let { it >= 0.42f } ?: (clock != VocalSync())
    val errors = ArrayList<Double>()
    val motion = ArrayList<Double>()
    val sustained = ArrayList<Double>()
    val toneTimes = ArrayList<Double>()
    val steady = ArrayDeque<Pair<Double, Double>>()
    val steadyCount = (0.42 / sampling).roundToInt().coerceAtLeast(6)
    var lastTone = -30.0
    var lastSustain = -2.0
    var priorRef = Double.NaN
    var priorTake = Double.NaN
    var scoreFrames = 0
    var scoreVoiced = 0
    var scoreHits = 0
    var time = 0.0
    var index = 0
    while (time < master.seconds) {
        if (index++ % 1024 == 0) context.ensureActive()
        val refHz = reference.pitchAt(time, master.rate)
        val takeTime = clock.pitchTime(time)
        val takeHz = take.pitchAt(takeTime, track.info.rate)
        val frame = (takeTime * track.info.rate / take.hop).roundToInt()
        if (takeHz > 0 && take.confidence.getOrElse(frame) { 0f } >= 0.8f) {
            if (time - lastTone > maxOf(1.5, master.seconds / 22)) {
                toneTimes += takeTime
                lastTone = time
            }
        }
        if (refHz > 0 && takeHz > 0 && validAlignment) {
            val a = 100.0 * midi(refHz)
            val b = 100.0 * midi(takeHz) - keys
            errors += abs(b - a)
            if (priorRef.isFinite() && priorTake.isFinite()) motion += abs((b - priorTake) - (a - priorRef)) / sampling
            priorRef = a
            priorTake = b
            steady.addLast(a to b)
            if (steady.size > steadyCount) steady.removeFirst()
            if (steady.size == steadyCount && time - lastSustain >= 0.4 &&
                steady.maxOf { it.first } - steady.minOf { it.first } <= 55) {
                val mean = steady.sumOf { it.second } / steady.size
                sustained += sqrt(steady.sumOf { (it.second - mean) * (it.second - mean) } / steady.size)
                lastSustain = time
            }
        } else {
            steady.clear()
            priorRef = Double.NaN
            priorTake = Double.NaN
        }
        if (score != null) {
            val expected = score.pitch.pitchAt(score.clock.audioTime(time), score.info.rate)
            if (expected > 0) {
                scoreFrames++
                val found = take.pitchAt(clock.audioTime(time), track.info.rate)
                if (found > 0) {
                    scoreVoiced++
                    val tune = (midi(found) - midi(expected)) * 100 - keys + (score.clock.confirmedKeyCents ?: 0)
                    if (abs(tune) <= 50) scoreHits++
                }
            }
        }
        time += sampling
    }
    val tone = if (file == null) emptyList() else toneTimes.mapNotNull {
        context.ensureActive()
        analyzeSpectrum(file, track.info, take, it)?.centroidHz
    }
    return GrowthValues(
        errors.median(12), motion.median(12), sustained.median(2),
        summary?.let { midi(it.practicalLow).toDouble() }, summary?.let { midi(it.practicalHigh).toDouble() }, tone.median(3),
        if (scoreFrames < 12) null else 100.0 * scoreHits / scoreFrames,
        if (scoreFrames < 12) null else 100.0 * scoreVoiced / scoreFrames,
    )
}

private fun List<Double>.median(minimum: Int): Double? {
    if (size < minimum) return null
    val ordered = sorted()
    return (ordered[(size - 1) / 2] + ordered[size / 2]) / 2
}

data class DailyPractice(val date: String, val correct: Int, val attempts: Int)

fun addPracticeResult(context: Context, projectId: String?, correct: Boolean) {
    if (projectId == null) return
    val prefs = context.getSharedPreferences("song_training", Context.MODE_PRIVATE)
    val today = LocalDate.now().toString()
    val entries = loadPracticeResults(context, projectId).associateBy(DailyPractice::date).toMutableMap()
    val current = entries[today] ?: DailyPractice(today, 0, 0)
    entries[today] = current.copy(correct = current.correct + if (correct) 1 else 0, attempts = current.attempts + 1)
    prefs.edit().putString(projectId, entries.values.sortedBy(DailyPractice::date).takeLast(180).joinToString(";") {
        "${it.date},${it.correct},${it.attempts}"
    }).apply()
}

fun loadPracticeResults(context: Context, projectId: String): List<DailyPractice> =
    context.getSharedPreferences("song_training", Context.MODE_PRIVATE).getString(projectId, null).orEmpty()
        .split(';').mapNotNull { entry ->
            val values = entry.split(',')
            if (values.size != 3) null else {
                val correct = values[1].toIntOrNull()
                val attempts = values[2].toIntOrNull()
                if (correct == null || attempts == null || attempts <= 0 || correct !in 0..attempts) null
                else DailyPractice(values[0], correct, attempts)
            }
        }
