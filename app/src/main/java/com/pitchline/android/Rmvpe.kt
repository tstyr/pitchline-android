package com.pitchline.android

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.TensorInfo
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.floor
import kotlin.math.roundToInt

object RmvpeModel {
    const val BYTES = 185_845_903L
    private const val FILENAME = "rmvpe-scicom-v1.onnx"
    private const val ASSET_DIRECTORY = "optional-models"
    private const val SHA256 = "648e1a7bf3795f39498841d35c2a100ab4997c045e7d5ed555b02aef0f3dfa32"
    private const val URL = "https://huggingface.co/Scicom-intl/rmvpe-onnx/resolve/df25b8a1296f183d0bd8ddabeb616f0dcbf26d54/rmvpe.onnx?download=true"
    private val gate = Mutex()

    private fun file(context: Context) = File(context.noBackupFilesDir, "pitch-models/$FILENAME")
    fun downloaded(context: Context) = local(context) != null
    fun bundled(context: Context) = context.assets.list(ASSET_DIRECTORY)?.contains(FILENAME) == true
    fun available(context: Context) = downloaded(context) || bundled(context)
    fun local(context: Context): File? = file(context).takeIf { it.isFile && it.length() == BYTES }
    suspend fun delete(context: Context) = gate.withLock {
        RmvpeWorker.deleteModel(file(context))
    }

    suspend fun prepare(context: Context, progress: (ModelProgress) -> Unit): File = gate.withLock {
        val file = file(context)
        if (!downloaded(context)) {
            check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true) { "モデル用フォルダーを作成できません" }
            require(file.parentFile!!.usableSpace >= BYTES + 32 * 1024 * 1024) { "AIモデルを取得する空き容量が不足しています" }
            if (bundled(context)) {
                val coroutine = currentCoroutineContext()
                withContext(Dispatchers.IO) {
                    context.assets.open("$ASSET_DIRECTORY/$FILENAME").use { input ->
                        storeVerifiedModel(input, file, BYTES, SHA256, "同梱モデルを展開中", progress) { coroutine.ensureActive() }
                    }
                }
            } else ModelDownload(deadlineMs = 240_000).fetch(URL, file, BYTES, SHA256, progress)
        }
        file
    }
}

private const val MODEL_RATE = 16000
private const val MODEL_HOP = 160
private const val BINS = 360
private const val CORE = 200
private const val TRACK_CONTEXT = 12
internal const val RMVPE_MODEL_REQUIRED = "RMVPEモデルを取得してから、もう一度解析してください。"
internal class RmvpeAnalysisException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal object RmvpeSession {
    private val lock = Mutex()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var active: OrtSession? = null
    private var modelPath: String? = null
    private var reducedMemory = false
    private var evict: Job? = null

    internal fun create(model: File, xnnpack: Boolean = false, reduceMemory: Boolean = false): OrtSession =
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(if (xnnpack || reduceMemory) 1 else 2)
            options.setInterOpNumThreads(1)
            options.addConfigEntry("session.intra_op.allow_spinning", "0")
            // Graph rewriting temporarily holds several copies of the RMVPE weights during startup.
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
            options.setMemoryPatternOptimization(false)
            options.setCPUArenaAllocator(false)
            if (xnnpack) options.addXnnpack(mapOf("intra_op_num_threads" to "2"))
            OrtEnvironment.getEnvironment().createSession(model.path, options)
        }

    private fun close() {
        active?.close()
        active = null
        modelPath = null
    }

    suspend fun release() = lock.withLock {
        evict?.cancel()
        close()
    }

    suspend fun <T> use(model: File, reduceMemory: Boolean, block: suspend (OrtSession) -> T): T = lock.withLock {
        evict?.cancel()
        if (modelPath != model.path || reducedMemory != reduceMemory) close()
        val session = active ?: create(model, reduceMemory = reduceMemory).also {
            active = it
            modelPath = model.path
            reducedMemory = reduceMemory
        }
        try {
            block(session)
        } catch (error: Throwable) {
            close()
            throw error
        } finally {
            evict = scope.launch {
                delay(12_000)
                lock.withLock { close() }
            }
        }
    }
}

enum class PitchProfile(val label: String, val description: String) {
    FAST("高速", "YINで解析"),
    HIGH("高精度", "RMVPEで解析"),
    MAXIMUM("最高精度", "HQ分離とRMVPEの追跡強化");

    val engine get() = when (this) {
        FAST -> PitchEngine.FAST
        HIGH -> PitchEngine.RMVPE
        MAXIMUM -> PitchEngine.RMVPE_HQ
    }
}

suspend fun analyzeForProfile(
    context: Context, audio: File, info: AudioInfo, profile: PitchProfile, isolatedVocal: Boolean,
    downloadIfMissing: Boolean = false, progress: (String, Float) -> Unit,
): Analysis {
    if (profile == PitchProfile.FAST) {
        return Processing.analyze(audio, info, PitchEngine.FAST) { progress("YINで音程を解析中", it) }
    }
    if (!downloadIfMissing && !RmvpeModel.available(context)) throw RmvpeAnalysisException(RMVPE_MODEL_REQUIRED)
    val model = try {
        RmvpeModel.local(context) ?: RmvpeModel.prepare(context) { progress(it.text, it.fraction ?: 0f) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        throw RmvpeAnalysisException("RMVPEモデルを準備できませんでした。 ${error.message.orEmpty()}".trimEnd(), error)
    }
    val manager = context.getSystemService(ActivityManager::class.java)
    val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
    var startedAt = System.currentTimeMillis()
    suspend fun run(reduceMemory: Boolean) =
        RmvpeWorker.analyze(context, model, audio, info, profile.engine, isolatedVocal, reduceMemory) {
            progress("RMVPEで音程を解析中", it)
        }

    progress("RMVPEを初期化中", 0f)
    return try {
        try {
            run(memory.lowMemory)
        } catch (error: RmvpeWorkerException) {
            if (!error.retryable || memory.lowMemory) throw error
            Log.w("PitchlinePitch", "Retrying RMVPE with smaller chunks", error)
            progress("RMVPEを短い区間で再試行中", 0f)
            startedAt = System.currentTimeMillis()
            run(true)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: RmvpeWorkerException) {
        currentCoroutineContext().ensureActive()
        Log.w("PitchlinePitch", "RMVPE failed", error)
        val reason = if (error.workerDied) workerExitReason(context, manager, startedAt) ?: error.message else error.message
        throw RmvpeAnalysisException(reason, error)
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Log.w("PitchlinePitch", "RMVPE failed", error)
        throw RmvpeAnalysisException("RMVPEの解析を完了できませんでした。時間をおいて再試行してください。", error)
    } catch (error: OutOfMemoryError) {
        throw RmvpeAnalysisException("RMVPEのメモリが不足しています。ほかのアプリを閉じて再試行してください。", error)
    }
}

private fun workerExitReason(context: Context, manager: ActivityManager, startedAt: Long): String? {
    if (Build.VERSION.SDK_INT < 30) return null
    val exit = runCatching {
        manager.getHistoricalProcessExitReasons(context.packageName, 0, 10).firstOrNull {
            it.processName == "${context.packageName}:rmvpe" && it.timestamp >= startedAt
        }
    }.getOrNull() ?: return null
    Log.w("PitchlinePitch", "RMVPE worker exit reason=${exit.reason} status=${exit.status}")
    return when (exit.reason) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Androidがメモリ不足でRMVPEを終了しました。ほかのアプリを閉じて再試行してください。"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "RMVPEのネイティブ処理がクラッシュしました。"
        ApplicationExitInfo.REASON_ANR -> "RMVPEが応答を停止しました。再試行してください。"
        else -> null
    }
}

suspend fun analyzeRmvpe(
    model: File, audio: File, info: AudioInfo, engine: PitchEngine = PitchEngine.RMVPE, isolatedVocal: Boolean = false,
    reduceMemory: Boolean = false, progress: Progress,
): Analysis = RmvpeSession.use(model, reduceMemory) { session ->
    trackRmvpe(session, audio, info, engine, isolatedVocal, if (reduceMemory) CORE / 2 else CORE, progress)
}

internal suspend fun trackRmvpe(
    session: OrtSession, audio: File, info: AudioInfo, engine: PitchEngine, isolatedVocal: Boolean,
    coreFrames: Int = CORE, progress: Progress,
): Analysis = coroutineScope {
    require(engine.usesRmvpe)
    val strict = engine == PitchEngine.RMVPE_HQ
    val hop = (info.rate / 100.0).roundToInt()
    val measure = Processing.analyze(audio, info, detectPitch = false, hop = hop) { progress(0.10f * it) }
    val raw = requireNotNull(measure.rawF0)
    val rawConfidence = requireNotNull(measure.rawConfidence)
    val rms = requireNotNull(measure.rms)
    val count = kotlin.math.ceil(info.seconds * 100).toInt()
    val contextFrames = if (strict) 64 else 48
    fun analysisFrame(modelFrame: Int) = (modelFrame * info.rate.toDouble() / (100.0 * hop)).roundToInt()
    fun modelFrame(analysisFrame: Int) = (analysisFrame * hop.toDouble() * 100 / info.rate).roundToInt()
    val maxSamples = (coreFrames + 2 * contextFrames) * MODEL_HOP
    val tensor = ByteBuffer.allocateDirect(maxSamples * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
    val environment = OrtEnvironment.getEnvironment()
    var earlier = FloatArray(0)
    var destination = 0
    OrtSession.RunOptions().use { options ->
        // Signal the active native inference when its owner is cancelled, before closing RunOptions.
        val stop = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { runCatching { options.setTerminate(true) } }
        }
        try {
            PcmReader(audio, info.channels).use { reader ->
                for (first in 0 until count step coreFrames) {
                    ensureActive()
                    val until = minOf(first + coreFrames, count)
                    val left = maxOf(0, first - TRACK_CONTEXT)
                    val right = minOf(count, until + TRACK_CONTEXT)
                    val origin = maxOf(0, first - contextFrames)
                    val last = minOf(kotlin.math.ceil(info.seconds * MODEL_RATE).toLong(), (until + contextFrames).toLong() * MODEL_HOP)
                    val chunk = rmvpeInput(reader, info, origin.toLong() * MODEL_HOP, (last - origin.toLong() * MODEL_HOP).toInt().coerceAtLeast(1024))
                    tensor.clear()
                    tensor.put(chunk)
                    tensor.flip()
                    val pitch = OnnxTensor.createTensor(environment, tensor, longArrayOf(1, chunk.size.toLong())).use { input ->
                        session.run(mapOf("audio" to input), options).use { result ->
                            val output = result[0] as OnnxTensor
                            val shape = (output.info as TensorInfo).shape
                            require(shape.size == 3 && shape[0] == 1L && shape[2] == BINS.toLong() &&
                                shape[1] >= right - origin) { "AIモデルの出力形式が一致しません" }
                            val activations = FloatArray((right - left) * BINS)
                            val buffer = output.floatBuffer
                            buffer.position((left - origin) * BINS)
                            buffer.get(activations)
                            val level = FloatArray(right - left) { rms[analysisFrame(left + it).coerceIn(rms.indices)] }
                            val tracked = NativeDsp.trackSalience(activations, earlier, level, strict,
                                chunk.takeIf { isolatedVocal }, (left - origin) * MODEL_HOP)
                            earlier = if (until < count) activations.copyOfRange((until - TRACK_CONTEXT - left) * BINS, activations.size)
                                else FloatArray(0)
                            tracked
                        }
                    }
                    while (destination < measure.f0.size) {
                        val frame = modelFrame(destination).coerceAtMost(count - 1)
                        if (frame >= until) break
                        val at = 4 * (frame - left)
                        raw[destination] = pitch[at]
                        rawConfidence[destination] = pitch[at + 1]
                        measure.f0[destination] = pitch[at + 2]
                        measure.confidence[destination] = pitch[at + 3]
                        destination++
                    }
                    progress(0.10f + 0.90f * until / count)
                }
            }
        } finally {
            withContext(NonCancellable) { stop.cancelAndJoin() }
        }
    }
    measure.copy(engine = engine)
}

internal fun hasXnnpack() = OrtProvider.XNNPACK in OrtEnvironment.getAvailableProviders()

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
