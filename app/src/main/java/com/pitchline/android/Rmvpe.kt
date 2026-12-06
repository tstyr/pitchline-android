package com.pitchline.android

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.nio.FloatBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

object RmvpeModel {
    const val BYTES = 185_845_903L
    private const val SHA256 = "648e1a7bf3795f39498841d35c2a100ab4997c045e7d5ed555b02aef0f3dfa32"
    private const val URL = "https://huggingface.co/Scicom-intl/rmvpe-onnx/resolve/df25b8a1296f183d0bd8ddabeb616f0dcbf26d54/rmvpe.onnx?download=true"
    private val gate = Mutex()

    private fun file(context: Context) = File(context.noBackupFilesDir, "pitch-models/rmvpe-scicom-v1.onnx")
    fun downloaded(context: Context) = file(context).let { it.isFile && it.length() == BYTES }
    fun delete(context: Context) = file(context).delete()

    suspend fun prepare(context: Context, progress: (ModelProgress) -> Unit): File = gate.withLock {
        val file = file(context)
        if (!downloaded(context)) {
            check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true) { "モデル用フォルダーを作成できません" }
            require(file.parentFile!!.usableSpace >= BYTES + 32 * 1024 * 1024) { "AIモデルを取得する空き容量が不足しています" }
            ModelDownload(deadlineMs = 240_000).fetch(URL, file, BYTES, SHA256, progress)
        }
        file
    }
}

private const val MODEL_RATE = 16000
private const val MODEL_HOP = 160
private const val BINS = 360
private const val CONTEXT_SECONDS = 0.48
private const val CHUNK_SECONDS = 2.0

data class RmvpePitch(val hz: Float, val salience: Float)

fun decodeRmvpe(buffer: FloatBuffer, position: Int): RmvpePitch {
    var peak = 0
    for (i in 1 until BINS) if (buffer[position + i] > buffer[position + peak]) peak = i
    val confidence = buffer[position + peak].coerceIn(0f, 1f)
    if (confidence <= 0f) return RmvpePitch(0f, 0f)
    var sum = 0.0
    var weighted = 0.0
    for (offset in -4..4) {
        val bin = (peak + offset).coerceIn(0, BINS - 1)
        val activation = buffer[position + bin].coerceAtLeast(0f)
        sum += activation
        weighted += activation * (1997.3794084376191 + 20.0 * bin)
    }
    return RmvpePitch((10 * 2.0.pow(weighted / sum / 1200)).toFloat(), confidence)
}

suspend fun analyzeRmvpe(model: File, audio: File, info: AudioInfo, progress: Progress): Analysis {
    val measure = Processing.analyze(audio, info, detectPitch = false) { progress(0.12f * it) }
    val raw = requireNotNull(measure.rawF0)
    val rawConfidence = requireNotNull(measure.rawConfidence)
    val context = currentCoroutineContext()
    val environment = OrtEnvironment.getEnvironment()
    val step = (CHUNK_SECONDS * info.rate / measure.hop).roundToInt().coerceAtLeast(1)
    OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(2)
        options.setInterOpNumThreads(1)
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
        options.setMemoryPatternOptimization(false)
        options.setCPUArenaAllocator(false)
        environment.createSession(model.path, options).use { session ->
            PcmReader(audio, info.channels).use { reader ->
                for (first in measure.f0.indices step step) {
                    context.ensureActive()
                    val until = minOf(first + step, measure.f0.size)
                    val sample = first.toLong() * measure.hop
                    val start = maxOf(0.0, sample.toDouble() / info.rate - CONTEXT_SECONDS)
                    // Pin chunk time to the model's 10 ms grid so adjacent chunks have the same origin.
                    val origin = floor(start * (MODEL_RATE / MODEL_HOP)).toLong() * MODEL_HOP
                    val lastTime = minOf(info.seconds, until.toLong() * measure.hop.toDouble() / info.rate + CONTEXT_SECONDS)
                    val last = (lastTime * MODEL_RATE).roundToLong()
                    val chunk = rmvpeInput(reader, info, origin, (last - origin).toInt().coerceAtLeast(1024))
                    OnnxTensor.createTensor(environment, FloatBuffer.wrap(chunk), longArrayOf(1, chunk.size.toLong())).use { input ->
                        session.run(mapOf("audio" to input)).use { result ->
                            val output = (result[0] as OnnxTensor).floatBuffer
                            require(output.limit() >= BINS && output.limit() % BINS == 0) { "AIモデルの出力形式が一致しません" }
                            for (i in first until until) {
                                val at = (i.toLong() * measure.hop * MODEL_RATE.toDouble() / info.rate - origin) / MODEL_HOP
                                val frame = at.roundToInt().coerceIn(0, output.limit() / BINS - 1)
                                val estimate = decodeRmvpe(output, frame * BINS)
                                raw[i] = if (estimate.salience >= 0.12f) estimate.hz else 0f
                                rawConfidence[i] = estimate.salience
                                if (estimate.salience >= 0.35f) {
                                    measure.f0[i] = estimate.hz
                                    measure.confidence[i] = estimate.salience
                                }
                            }
                        }
                    }
                    progress(0.12f + 0.88f * until / measure.f0.size)
                }
            }
        }
    }
    return measure.copy(engine = PitchEngine.RMVPE)
}

private fun rmvpeInput(reader: PcmReader, info: AudioInfo, origin: Long, frames: Int): FloatArray {
    val first = origin * info.rate.toDouble() / MODEL_RATE
    val last = first + frames * info.rate.toDouble() / MODEL_RATE
    val low = (floor(first).toLong() - 384).coerceAtLeast(0)
    val high = minOf(info.frames, last.toLong() + 385)
    val input = reader.read(low, (high - low).toInt())
    val mono = if (info.channels == 1) input else {
        var left = 0.0
        var right = 0.0
        var middle = 0.0
        for (i in 0 until input.size / 2) {
            val a = input[2 * i]
            val b = input[2 * i + 1]
            left += a * a
            right += b * b
            val mixed = 0.5 * (a + b)
            middle += mixed * mixed
        }
        FloatArray(input.size / 2) {
            if (middle < 0.15 * maxOf(left, right)) input[2 * it + if (left >= right) 0 else 1]
            else (input[2 * it] + input[2 * it + 1]) * 0.5f
        }
    }
    return NativeDsp.resample(mono, 1, info.rate, MODEL_RATE, first - low, frames)
}
