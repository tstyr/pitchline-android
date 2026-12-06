package com.pitchline.android

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val ANALYZE = 1
private const val PROGRESS = 2
private const val FINISHED = 3
private const val FAILED = 4

internal class RmvpeWorkerException(override val message: String) : IOException(message)

internal object RmvpeWorker {
    private val gate = Mutex()

    suspend fun deleteModel(model: File) = gate.withLock { model.delete() }

    suspend fun analyze(
        context: Context, model: File, audio: File, info: AudioInfo, engine: PitchEngine,
        isolatedVocal: Boolean, progress: Progress,
    ): Analysis = gate.withLock {
        withContext(Dispatchers.IO) {
            val result = File.createTempFile("rmvpe-", ".bin", context.cacheDir)
            try {
                val request = Bundle().apply {
                    putString("model", model.absolutePath)
                    putString("audio", audio.absolutePath)
                    putInt("rate", info.rate)
                    putInt("channels", info.channels)
                    putLong("frames", info.frames)
                    putString("engine", engine.name)
                    putBoolean("isolated", isolatedVocal)
                }
                runWorker(context.applicationContext, result, request, progress)
                readPitchAnalysis(result.inputStream()).also {
                    require(it.engine == engine) { "RMVPEの解析結果が正しくありません" }
                }
            } finally {
                result.delete()
            }
        }
    }

    private suspend fun runWorker(context: Context, result: File, request: Bundle, progress: Progress) {
        val ready = CompletableDeferred<Messenger>()
        val updates = Channel<Float>(Channel.CONFLATED)
        val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
            when (message.what) {
                PROGRESS -> updates.trySend(Float.fromBits(message.arg1))
                FINISHED -> updates.close()
                FAILED -> updates.close(RmvpeWorkerException(
                    message.data.getString("reason") ?: "RMVPEを実行できませんでした",
                ))
            }
            true
        })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                ready.complete(Messenger(service))
            }

            override fun onServiceDisconnected(name: ComponentName) = disconnected()
            override fun onBindingDied(name: ComponentName) = disconnected()
            override fun onNullBinding(name: ComponentName) = disconnected()

            private fun disconnected() {
                val error = RmvpeWorkerException("RMVPEの処理が中断されました")
                ready.completeExceptionally(error)
                updates.close(error)
            }
        }
        val bound = context.bindService(Intent(context, RmvpeWorkerService::class.java), connection, Context.BIND_AUTO_CREATE)
        try {
            if (!bound) throw RmvpeWorkerException("RMVPEを開始できませんでした")
            val remote = withTimeoutOrNull(15_000) { ready.await() }
                ?: throw RmvpeWorkerException("RMVPEの起動がタイムアウトしました")
            // Long clips can exceed Binder's transaction limit. Transfer the result through a file descriptor.
            ParcelFileDescriptor.open(result, ParcelFileDescriptor.MODE_WRITE_ONLY).use { output ->
                request.putParcelable("output", output)
                remote.send(Message.obtain(null, ANALYZE).apply {
                    data = request
                    replyTo = reply
                })
            }
            for (fraction in updates) progress(fraction)
        } finally {
            updates.cancel()
            context.unbindService(connection)
        }
    }
}

class RmvpeWorkerService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val messenger = Messenger(Handler(Looper.getMainLooper(), ::receive))
    private var task: Job? = null

    override fun onBind(intent: Intent): IBinder = messenger.binder

    private fun receive(message: Message): Boolean {
        if (message.what != ANALYZE) return false
        val request = message.data
        val reply = message.replyTo
        @Suppress("DEPRECATION")
        val output = request.getParcelable<ParcelFileDescriptor>("output")
        if (output == null || reply == null || task?.isActive == true) {
            output?.close()
            reply?.let { sendFailure(it, "RMVPEを開始できませんでした") }
            return true
        }

        task = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(output).use { stream ->
                    withContext(Dispatchers.IO) {
                        val model = File(requireNotNull(request.getString("model")))
                        val audio = File(requireNotNull(request.getString("audio")))
                        val info = AudioInfo(request.getInt("rate"), request.getInt("channels"), request.getLong("frames"))
                        val engine = PitchEngine.valueOf(requireNotNull(request.getString("engine")))
                        val isolatedVocal = request.getBoolean("isolated")
                        val analysis = try {
                            analyzeRmvpe(model, audio, info, engine, isolatedVocal) {
                                reply.send(Message.obtain(null, PROGRESS, it.toRawBits(), 0))
                            }
                        } finally {
                            withContext(NonCancellable) { RmvpeSession.release() }
                        }
                        ensureActive()
                        writePitchAnalysis(stream, analysis)
                    }
                }
                reply.send(Message.obtain(null, FINISHED))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                Log.w("PitchlinePitch", "RMVPE worker failed", error)
                val reason = when (error) {
                    is OutOfMemoryError -> "RMVPEのメモリ不足"
                    is LinkageError -> "RMVPEランタイムを読み込めませんでした"
                    else -> "RMVPEを実行できませんでした"
                }
                sendFailure(reply, reason)
            }
        }
        return true
    }

    private fun sendFailure(reply: Messenger, reason: String) {
        runCatching {
            reply.send(Message.obtain(null, FAILED).apply {
                data = Bundle().apply { putString("reason", reason) }
            })
        }
    }

    override fun onUnbind(intent: Intent): Boolean {
        task?.cancel()
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
