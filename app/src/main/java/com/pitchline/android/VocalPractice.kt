package com.pitchline.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Serializable
enum class VocalExercise(val label: String) {
    MATCH("単音"), LEAP("音程跳躍"), SCALE("スケール"), HOLD("ロングトーン"),
    RISE("上昇"), FALL("下降"), LAND("音程着地"), CONSISTENCY("同じ音を繰り返す"),
}

data class PracticeTarget(val midi: Int, val seconds: Double)

fun vocalTargets(exercise: VocalExercise, low: Int, high: Int): List<PracticeTarget> {
    require(low <= high)
    val root = (low + (high - low) / 3).coerceAtMost(maxOf(low, high - 5))
    val third = minOf(high, root + 4)
    val fifth = minOf(high, root + 7)
    fun notes(seconds: Double, vararg midi: Int) = midi.map { PracticeTarget(it.coerceIn(low, high), seconds) }
    return when (exercise) {
        VocalExercise.MATCH -> notes(4.0, root)
        VocalExercise.LEAP -> notes(1.65, root, fifth, root, third, root)
        VocalExercise.SCALE -> notes(0.95, root, root + 2, third, root + 5, fifth, root + 5, third, root + 2, root)
        VocalExercise.HOLD -> notes(8.0, root)
        VocalExercise.RISE -> notes(1.5, low, root, third, fifth)
        VocalExercise.FALL -> notes(1.5, fifth, third, root, low)
        VocalExercise.LAND -> notes(2.0, root, third, root, fifth)
        VocalExercise.CONSISTENCY -> notes(2.0, root, root, root)
    }
}

@Serializable
data class PracticeRecording(
    val id: String, val exercise: VocalExercise, val added: Long, val seconds: Double,
    val medianErrorCents: Float?, val voicedSeconds: Double, val pitchVariationCents: Float?,
    val levelVariationDb: Float?, val lowMidi: Int, val highMidi: Int,
    val timbreVariationHz: Float? = null,
) {
    val label get() = "${exercise.label} ${java.text.DateFormat.getDateTimeInstance(
        java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(added))}"
}

class RecordingStore(context: Context) {
    private val root = File(context.filesDir, "practice-recordings").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true }

    fun audio(id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(root, "practice-$id.wav")
    }

    fun uri(id: String): Uri = Uri.fromFile(audio(id))

    fun recent(): List<PracticeRecording> = root.listFiles { file -> file.extension == "json" }.orEmpty()
        .mapNotNull { file ->
            runCatching { json.decodeFromString<PracticeRecording>(file.readText()) }
                .getOrNull()?.takeIf { runCatching { audio(it.id).isFile }.getOrDefault(false) }
        }.sortedByDescending(PracticeRecording::added)

    fun save(recording: PracticeRecording) {
        val file = AtomicFile(File(root, "${recording.id}.json"))
        val stream = file.startWrite()
        try {
            stream.write(json.encodeToString(recording).toByteArray())
            file.finishWrite(stream)
        } catch (error: Throwable) {
            file.failWrite(stream)
            throw error
        }
    }

    fun delete(id: String) {
        audio(id).delete()
        AtomicFile(File(root, "$id.json")).delete()
    }
}

data class PitchTrace(val time: Double, val pitch: Float?)

data class VocalPracticeState(
    val exercise: VocalExercise = VocalExercise.MATCH,
    val low: Int = 53,
    val high: Int = 65,
    val recording: Boolean = false,
    val elapsed: Double = 0.0,
    val target: Int? = null,
    val pitch: Float? = null,
    val trace: List<PitchTrace> = emptyList(),
    val recent: List<PracticeRecording> = emptyList(),
    val message: String? = null,
)

private const val RECORD_RATE = 16000
private const val RECORD_BLOCK = 640
private const val LIVE_WINDOW = 1280
private const val LIVE_CENTER = LIVE_WINDOW - 448

class VocalPracticeModel(private val app: Application) : AndroidViewModel(app) {
    private val preferences = app.getSharedPreferences("vocal_practice", Context.MODE_PRIVATE)
    private val store = RecordingStore(app)
    private val mutable = MutableStateFlow(VocalPracticeState(low = preferences.getInt("low", 53),
        high = preferences.getInt("high", 65)))
    val state = mutable.asStateFlow()
    @Volatile private var requestedStop = false

    init {
        viewModelScope.launch(Dispatchers.IO) { mutable.update { it.copy(recent = store.recent()) } }
    }

    fun exercise(value: VocalExercise) {
        if (!state.value.recording) mutable.update { it.copy(exercise = value, pitch = null, elapsed = 0.0, target = null, trace = emptyList()) }
    }

    fun range(low: Int, high: Int) {
        if (state.value.recording || low !in 36..84 || high !in low..84) return
        preferences.edit().putInt("low", low).putInt("high", high).apply()
        mutable.update { it.copy(low = low, high = high, pitch = null, elapsed = 0.0, target = null, trace = emptyList()) }
    }

    fun start() {
        val settings = state.value
        if (settings.recording) return
        requestedStop = false
        mutable.update { it.copy(recording = true, message = null, pitch = null, elapsed = 0.0, target = null, trace = emptyList()) }
        viewModelScope.launch {
            try {
                val recording = withContext(Dispatchers.IO) { collect(settings) }
                if (recording != null) mutable.update { it.copy(recent = listOf(recording) + it.recent) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutable.update { it.copy(message = error.message ?: "録音を開始できません") }
            } finally {
                mutable.update { it.copy(recording = false, pitch = null) }
            }
        }
    }

    fun stop() { requestedStop = true }

    fun delete(id: String) {
        if (state.value.recording) return
        viewModelScope.launch(Dispatchers.IO) {
            store.delete(id)
            mutable.update { it.copy(recent = it.recent.filterNot { record -> record.id == id }) }
        }
    }

    fun recordingUri(id: String) = store.uri(id)

    @SuppressLint("MissingPermission")
    private suspend fun collect(settings: VocalPracticeState): PracticeRecording? {
        require(ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "発声練習にはマイクの許可が必要です"
        }
        val bufferSize = AudioRecord.getMinBufferSize(RECORD_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        require(bufferSize > 0) { "この端末では練習用のマイク設定を利用できません" }
        val recorder = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RECORD_RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(bufferSize, 4 * RECORD_BLOCK)).build()
        val targets = vocalTargets(settings.exercise, settings.low, settings.high)
        val edges = targets.runningFold(0.0) { time, step -> time + step.seconds }
        val total = (edges.last() * RECORD_RATE).roundToInt()
        val id = UUID.randomUUID().toString()
        val final = store.audio(id)
        val temporary = File(final.parentFile, "${final.name}.part")
        val samples = ShortArray(RECORD_BLOCK)
        val window = FloatArray(LIVE_WINDOW)
        val bytes = ByteBuffer.allocate(2 * RECORD_BLOCK).order(ByteOrder.LITTLE_ENDIAN)
        val errors = ArrayList<Float>()
        val levels = ArrayList<Float>()
        val spectralCenters = ArrayList<Float>()
        var frames = 0
        var filled = 0
        var complete = false
        try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED) { "マイクを初期化できません" }
            RandomAccessFile(temporary, "rw").use { out ->
                out.write(ByteArray(44))
                if (requestedStop) return null
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "マイクを開始できません" }
                var lastData = SystemClock.elapsedRealtime()
                while (!requestedStop && frames < total) {
                    val count = recorder.read(samples, filled, minOf(RECORD_BLOCK - filled, total - frames - filled),
                        AudioRecord.READ_NON_BLOCKING)
                    require(count >= 0) { "マイクの読み取りに失敗しました ($count)" }
                    if (count > 0) lastData = SystemClock.elapsedRealtime()
                    check(SystemClock.elapsedRealtime() - lastData < 8000) { "マイクから入力がありません" }
                    filled += count
                    if (filled < RECORD_BLOCK && frames + filled < total) {
                        delay(8)
                        continue
                    }
                    bytes.clear()
                    for (i in 0 until filled) bytes.putShort(samples[i])
                    out.write(bytes.array(), 0, filled * 2)
                    window.copyInto(window, 0, filled)
                    for (i in 0 until filled) window[window.size - filled + i] = samples[i] / 32768f
                    frames += filled
                    filled = 0
                    val t = ((frames - LIVE_WINDOW + LIVE_CENTER).toDouble() / RECORD_RATE).coerceAtLeast(0.0)
                    val targetIndex = (0 until targets.lastIndex).firstOrNull { t < edges[it + 1] } ?: targets.lastIndex
                    val target = targets[targetIndex].midi
                    val pitch = NativeDsp.trackPitch(window, 1, RECORD_RATE, RECORD_BLOCK, LIVE_CENTER, 1, false)
                    val current = pitch[0].takeIf { it > 0f && pitch[1] >= 0.78f }?.let(::midi)
                    if (current != null) {
                        errors += (current - target) * 100
                        val energy = window.sumOf { it.toDouble() * it } / window.size
                        levels += (10 * kotlin.math.log10(energy.coerceAtLeast(1e-10))).toFloat()
                        if (settings.exercise == VocalExercise.CONSISTENCY && errors.size % 4 == 0) {
                            val bins = NativeDsp.magnitudeSpectrum(window, 1)
                            var weighted = 0.0
                            var energySum = 0.0
                            for (i in 1 until bins.size) {
                                val power = bins[i].toDouble() * bins[i]
                                weighted += power * i
                                energySum += power
                            }
                            if (energySum > 0) spectralCenters += (weighted / energySum * RECORD_RATE / (2 * bins.lastIndex)).toFloat()
                        }
                    }
                    mutable.update { it.copy(elapsed = frames.toDouble() / RECORD_RATE, target = target, pitch = current,
                        trace = it.trace + PitchTrace(t, current)) }
                }
                if (frames < RECORD_RATE / 4) return null
                val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                header.put("RIFF".toByteArray()).putInt(frames * 2 + 36).put("WAVEfmt ".toByteArray())
                    .putInt(16).putShort(1).putShort(1).putInt(RECORD_RATE).putInt(RECORD_RATE * 2)
                    .putShort(2).putShort(16).put("data".toByteArray()).putInt(frames * 2)
                out.seek(0)
                out.write(header.array())
            }
            val sorted = errors.map(::abs).sorted()
            val record = PracticeRecording(id, settings.exercise, System.currentTimeMillis(), frames.toDouble() / RECORD_RATE,
                sorted.getOrNull(sorted.size / 2), errors.size * RECORD_BLOCK.toDouble() / RECORD_RATE,
                variation(errors), variation(levels), settings.low, settings.high, variation(spectralCenters))
            check(temporary.renameTo(final)) { "録音を保存できません" }
            store.save(record)
            complete = true
            return record
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } finally {
                recorder.release()
                if (!complete) {
                    temporary.delete()
                    final.delete()
                }
            }
        }
    }

    private fun variation(values: List<Float>): Float? {
        if (values.size < 5) return null
        val mean = values.average()
        return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size).toFloat()
    }
}
