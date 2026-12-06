package com.pitchline.android

import android.app.ActivityManager
import android.content.ContextWrapper
import android.net.Uri
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class DeviceAudioTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val context get() = test.targetContext

    @Test fun importsAppleAndroidAndLosslessFormatsAndMeasuresTheirPitch() = runBlocking {
        val directory = File(context.cacheDir, "import-tests").apply { mkdirs() }
        try {
            for (extension in listOf("wav", "mp3", "flac", "m4a", "ogg")) {
                val fixture = fixture(directory, extension)
                val pcm = File(directory, "$extension.pcm")
                val info = AudioImport.decode(context, Uri.fromFile(fixture), pcm) {}
                val pitch = Processing.analyze(pcm, info) {}
                assertEquals(extension, 48000, info.rate)
                assertEquals(extension, 2, info.channels)
                assertEquals(extension, 1.2, info.seconds, 0.08)
                assertEquals(extension, 215f, pitch.f0[45], 1.3f)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun reopenAndEncodeAnActuallyEditedTrack() = runBlocking {
        val store = ProjectStore(context)
        val id = store.newId()
        val directory = store.directory(id).apply { mkdirs() }
        try {
            val input = fixture(directory, "wav")
            val info = AudioImport.decode(context, Uri.fromFile(input), store.original(id)) {}
            val analysis = Processing.analyze(store.original(id), info) {}
            val original = segment(analysis, info.rate)
            val edited = original.map { it.copy(controls = Controls(semitones = 1, cents = 50f)) }
            val history = NoteHistory(original).edit(original, edited)
            val project = Project(id, Uri.fromFile(input).toString(), input.name, info, history)
            store.writeAnalysis(id, "original", analysis)
            store.save(project)
            val reopened = ProjectStore(context).load(id)
            assertEquals(original, reopened.history.back().notes)
            val restored = store.readAnalysis(reopened)
            val target = targetCurve(restored, reopened.history.notes, info.rate)
            val preview = File(directory, "preview.pcm")
            Processing.render(store.original(id), preview, info, restored, target, true) {}
            val expected = frequency(midi(215f) + 1.5f)
            for (format in ExportFormat.entries) {
                val exported = File(directory, "export.${format.extension}")
                MixReader(store, reopened, preview, Listen.MIX).use {
                    AudioExport.encode(exported, info, it, format) {}
                }
                val roundTrip = File(directory, "export.pcm")
                val decoded = AudioImport.decode(context, Uri.fromFile(exported), roundTrip) {}
                val outputPitch = Processing.analyze(roundTrip, decoded) {}
                assertEquals(format.name, expected, outputPitch.f0[45], 1.4f)
                assertEquals(format.name, info.seconds, decoded.seconds, 0.075)
                if (format == ExportFormat.WAV) assertEquals(info.frames, decoded.frames)
            }
        } finally {
            store.deleteProject(id)
        }
    }

    @Test fun bothCpuModelsDownloadVerifiedWeightsAndProduceAlignedStems() = runBlocking {
        val models = ModelStore(context)
        val directory = File(context.cacheDir, "separation-test").apply { mkdirs() }
        try {
            val fixture = fixture(directory, "wav")
            val source = File(directory, "original.pcm")
            val info = AudioImport.decode(context, Uri.fromFile(fixture), source) {}
            for (mode in SeparationMode.entries) {
                val graph = models.prepare(mode) {}
                assertTrue("Verified model must be cached", models.downloaded(mode))
                val vocals = File(directory, "vocals.pcm")
                val backing = File(directory, "backing.pcm")
                Separator.separate(graph, source, vocals, backing, info, mode) {}
                assertEquals(source.length(), vocals.length())
                assertEquals(source.length(), backing.length())
                val raw = PcmReader(source, info.channels).use { it.read(12000, 16000) }
                val voice = PcmReader(vocals, info.channels).use { it.read(12000, 16000) }
                val base = PcmReader(backing, info.channels).use { it.read(12000, 16000) }
                assertTrue(voice.all(Float::isFinite))
                assertTrue(voice.any { abs(it) > 0.000001f })
                assertTrue(base.any { abs(it) > 0.000001f })
                assertTrue(raw.indices.all { abs(raw[it] - (voice[it] + base[it])) < 0.000002f })
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun rmvpeDownloadsAndRunsOnAndroidCpu(): Unit = runBlocking {
        val directory = File(context.cacheDir, "rmvpe-test").apply { mkdirs() }
        try {
            val fixture = fixture(directory, "wav")
            val source = File(directory, "vocal.pcm")
            val info = AudioImport.decode(context, Uri.fromFile(fixture), source) {}
            val model = RmvpeModel.prepare(context) {}
            assertTrue(RmvpeModel.downloaded(context))
            val start = android.os.SystemClock.elapsedRealtime()
            val result = analyzeRmvpe(model, source, info) {}
            val elapsed = android.os.SystemClock.elapsedRealtime() - start
            val memory = File("/proc/self/status").useLines { lines -> lines.firstOrNull { it.startsWith("VmHWM") } }
            val warmStart = android.os.SystemClock.elapsedRealtime()
            val warm = analyzeRmvpe(model, source, info) {}
            val warmElapsed = android.os.SystemClock.elapsedRealtime() - warmStart
            android.util.Log.i("PitchlineBenchmark", "RMVPE Android: ${info.seconds} s CPU cold ${elapsed} ms, warm ${warmElapsed} ms, $memory; bundled=${RmvpeModel.bundled(context)}")
            assertEquals(PitchEngine.RMVPE, result.engine)
            assertEquals(info.rate / 100, result.hop)
            assertTrue(result.f0.contentEquals(warm.f0))
            assertTrue(result.f0.count { it in 207f..224f } >= 45)
            assertTrue(result.rawConfidence!!.any { it > 0.5f })
            RmvpeSession.release()
            if (hasXnnpack()) {
                val timing = android.os.SystemClock.elapsedRealtime()
                try {
                    val alternative = RmvpeSession.create(model, xnnpack = true).use { session ->
                        trackRmvpe(session, source, info, PitchEngine.RMVPE, false) {}
                    }
                    val delta = result.f0.zip(alternative.f0).count { (cpu, xnnpack) -> abs(cpu - xnnpack) > 1f }
                    android.util.Log.i("PitchlineBenchmark", "XNNPACK with CPU fallback allowed: ${android.os.SystemClock.elapsedRealtime() - timing} ms including setup, $delta frames differing by >1 Hz")
                } catch (error: Exception) {
                    android.util.Log.i("PitchlineBenchmark", "XNNPACK could not run RMVPE: $error")
                }
            } else android.util.Log.i("PitchlineBenchmark", "XNNPACK is unavailable in this Android ABI")
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun highPrecisionRequiresRmvpeAndFastModeStillUsesYin(): Unit = runBlocking {
        val directory = File(context.cacheDir, "rmvpe-fallback-test").apply { mkdirs() }
        try {
            val isolated = object : ContextWrapper(context) {
                override fun getNoBackupFilesDir(): File = directory
                override fun getAssets() = test.context.assets
            }
            val input = fixture(directory, "wav")
            val pcm = File(directory, "source.pcm")
            val info = AudioImport.decode(context, Uri.fromFile(input), pcm) {}
            val fast = analyzeForProfile(isolated, pcm, info, PitchProfile.FAST, false) { _, _ -> }
            assertEquals(PitchEngine.FAST, fast.engine)
            assertEquals(215f, fast.pitchAt(.5, info.rate), 2f)
            val unavailable = runCatching { analyzeForProfile(isolated, pcm, info, PitchProfile.HIGH, false) { _, _ -> } }
            assertTrue(unavailable.exceptionOrNull() is RmvpeAnalysisException)
            assertEquals(RMVPE_MODEL_REQUIRED, unavailable.exceptionOrNull()?.message)
            val model = File(directory, "pitch-models/rmvpe-scicom-v1.onnx")
            model.parentFile!!.mkdirs()
            java.io.RandomAccessFile(model, "rw").use { it.setLength(RmvpeModel.BYTES) }
            val stages = mutableListOf<String>()
            val unreadable = runCatching {
                analyzeForProfile(isolated, pcm, info, PitchProfile.HIGH, false) { stage, _ -> stages += stage }
            }
            assertTrue(unreadable.exceptionOrNull() is RmvpeAnalysisException)
            assertTrue(stages.none { "YIN" in it })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun rmvpeWorkerExitRetriesWithRmvpeAndRepeatedFailureReturnsAnError(): Unit = runBlocking {
        val directory = File(context.cacheDir, "rmvpe-worker-test").apply { mkdirs() }
        try {
            val input = fixture(directory, "wav")
            val pcm = File(directory, "source.pcm")
            val info = AudioImport.decode(context, Uri.fromFile(input), pcm) {}
            RmvpeModel.prepare(context) {}
            val activityManager = context.getSystemService(ActivityManager::class.java)
            suspend fun analyzeWithWorkerExits(number: Int): Result<Analysis> {
                var terminated = 0
                var lastPid = Process.myPid()
                val result = runCatching {
                    withTimeout(90_000) {
                        analyzeForProfile(context, pcm, info, PitchProfile.HIGH, false) { stage, fraction ->
                            assertTrue("YIN" !in stage)
                            if (terminated >= number || stage != "RMVPEで音程を解析中" || fraction <= 0f || fraction >= 1f) {
                                return@analyzeForProfile
                            }
                            val worker = activityManager.runningAppProcesses.firstOrNull {
                                it.processName == "${context.packageName}:rmvpe" && it.pid != lastPid
                            } ?: return@analyzeForProfile
                            lastPid = worker.pid
                            Process.killProcess(worker.pid)
                            terminated++
                        }
                    }
                }
                assertEquals(number, terminated)
                return result
            }
            val retry = analyzeWithWorkerExits(1).getOrThrow()
            assertEquals(PitchEngine.RMVPE, retry.engine)
            assertEquals(215f, retry.pitchAt(.5, info.rate), 8f)
            assertTrue(analyzeWithWorkerExits(2).exceptionOrNull() is RmvpeAnalysisException)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun reducedMemoryRmvpeKeepsPitchAcrossFiveMinutesAndThirtyThreeSeconds(): Unit = runBlocking {
        val pcm = File.createTempFile("rmvpe-long-", ".pcm", context.cacheDir)
        try {
            val model = RmvpeModel.prepare(context) {}
            val duration = 333
            val rate = 16_000
            val info = AudioInfo(rate, 1, rate.toLong() * duration)
            val second = FloatArray(rate) {
                val phase = 2 * PI * 215 * it / rate
                (.32 * sin(phase) + .12 * sin(2 * phase)).toFloat()
            }
            PcmWriter(pcm).use { writer -> repeat(duration) { writer.write(second) } }

            val analysis = withTimeout(180_000) {
                RmvpeWorker.analyze(context, model, pcm, info, PitchEngine.RMVPE, true, reduceMemory = true) {}
            }
            assertEquals(PitchEngine.RMVPE, analysis.engine)
            assertEquals(duration * 100, analysis.f0.size)
            for (seconds in listOf(.5, 60.5, 180.5, 332.5)) {
                assertEquals(215f, analysis.pitchAt(seconds, rate), 8f)
            }
            assertTrue(analysis.f0.count { it in 207f..223f } >= analysis.f0.size * .98)
        } finally {
            pcm.delete()
        }
    }

    @Test fun rmvpePreservesVibratoAcrossAChunkBoundaryAndDoesNotConnectSilence(): Unit = runBlocking {
        val directory = File(context.cacheDir, "rmvpe-boundary-test").apply { mkdirs() }
        try {
            val rate = 22050
            val info = AudioInfo(rate, 2, rate * 5L)
            val pcm = File(directory, "opposite-phase.pcm")
            val samples = FloatArray(2 * info.frames.toInt())
            var phase = 0.0
            for (i in 0 until info.frames.toInt()) {
                val time = i.toDouble() / rate
                val hz = if (time < 3.0) frequency(midi(215f) + .32f * sin(2 * PI * 5.1 * time).toFloat()) else 320f
                phase += 2 * PI * hz / rate
                val value = if (time in 2.73..3.05) 0f else (.21 * sin(phase) + .08 * sin(2 * phase)).toFloat()
                samples[2 * i] = value
                samples[2 * i + 1] = -value
            }
            PcmWriter(pcm).use { it.write(samples) }
            val result = analyzeRmvpe(RmvpeModel.prepare(context) {}, pcm, info, PitchEngine.RMVPE_HQ, true) {}
            assertEquals(221, result.hop)
            assertTrue((187..213).count { result.f0[it] in 207f..223f } >= 24)
            val extrema = (182..218).map { result.f0[it] }.filter { it > 0 }
            assertTrue(extrema.max() - extrema.min() >= 4f)
            assertTrue((281..297).all { result.f0[it] == 0f })
            assertEquals(320f, result.pitchAt(4.7, rate), 5f)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun midiSynthesisAndSpectrogramUseRealSignal() = runBlocking {
        val directory = File(context.cacheDir, "spectrum-test").apply { mkdirs() }
        try {
            val source = File(directory, "midi.pcm")
            val (info, midi) = renderMidi(MidiLine(0, 0, listOf(MidiNote(0.20, 0.90, 60, 100)), false), source) {}
            assertEquals(0f, midi.pitchAt(0.10, info.rate))
            assertEquals(261.63f, midi.pitchAt(0.50, info.rate), 0.1f)
            val analysis = Processing.analyze(source, info) {}
            assertEquals(261.63f, analysis.pitchAt(0.50, info.rate), 2f)
            val acoustics = requireNotNull(analyzeSpectrum(source, info, analysis, 0.50))
            assertTrue(acoustics.hnrDb?.let { it > 12 } == true)
            assertTrue(acoustics.cppDb?.let { it > 0 } == true)
            val cache = SpectrogramCache()
            val tile = SpectrogramTile(0.0, 1.0, 120)
            val lane = cache.get(source, info, tile, VocalSync(), 0xff7ad7c3.toInt())
            val bitmap = lane.bitmap
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.readPixels(pixels)
            assertEquals(120, bitmap.width)
            assertTrue(pixels.toSet().size > 20)
            assertTrue(cache.get(source, info, tile, VocalSync(), 0xff7ad7c3.toInt()).bitmap === bitmap)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun portableArchiveKeepsTheOldProjectAndRestoresACopy() = runBlocking {
        val store = ProjectStore(context)
        val originalId = store.newId()
        val restoredId = store.newId()
        val original = store.directory(originalId).apply { mkdirs() }
        val restored = store.directory(restoredId).apply { mkdirs() }
        try {
            val info = AudioInfo(16000, 1, 160)
            PcmWriter(store.original(originalId)).use { it.write(FloatArray(160) { 0.15f }) }
            val notes = NoteHistory(listOf(Note(1, 0, 1, 57f)))
            val project = Project(originalId, "", "Archive fixture", info, notes)
            store.writeAnalysis(originalId, "original",
                Analysis(160, floatArrayOf(220f), floatArrayOf(1f), floatArrayOf(0.15f), 0f))
            store.save(project)
            store.saveComparison(originalId, ComparisonProject(phrases = listOf(MarkedPhrase(0.0, 0.01, PhraseVowel.A))))
            val archive = java.io.ByteArrayOutputStream()
            writeProjectArchive(original, archive) {}
            extractProjectArchive(archive.toByteArray().inputStream(), restored)
            val copy = store.adoptArchive(restoredId)
            assertEquals(originalId, store.load(originalId).id)
            assertEquals(restoredId, copy.id)
            assertEquals(project.history, copy.history)
            assertEquals(PhraseVowel.A, store.loadComparison(restoredId).phrases.single().vowel)
            assertEquals(220f, store.readAnalysis(copy).f0.single())
        } finally {
            store.deleteProject(restoredId)
            store.deleteProject(originalId)
        }
    }

    private fun fixture(directory: File, extension: String) = File(directory, "reference.$extension").apply {
        test.context.assets.open(name).use { input -> outputStream().use { input.copyTo(it) } }
    }
}
