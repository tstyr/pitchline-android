package com.pitchline.android

import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

@Serializable
data class AudioInfo(val rate: Int, val channels: Int, val frames: Long) {
    val seconds get() = frames.toDouble() / rate
}

@Serializable
data class Mix(val vocal: Float = 1f, val backing: Float = 1f)

@Serializable
data class Stems(val key: String, val history: NoteHistory)

@Serializable
data class Project(
    val id: String,
    val uri: String,
    val name: String,
    val info: AudioInfo,
    val original: NoteHistory,
    val stems: Map<String, Stems> = emptyMap(),
    val source: String = "original",
    val mix: Mix = Mix(),
    val scale: MusicalScale = MusicalScale(),
    val modified: Long = System.currentTimeMillis(),
    val version: Int = 1,
    val originalAnalyzed: Boolean = true,
    val isolatedVocal: Boolean = false,
) {
    val activeStems get() = stems[source]
    val history get() = activeStems?.history ?: original
    val analysisKey get() = activeStems?.key ?: "original"

    fun withHistory(history: NoteHistory): Project {
        val current = activeStems ?: return copy(original = history)
        return copy(stems = stems + (source to current.copy(history = history)))
    }
}

class ProjectStore(context: Context) {
    private val root = File(context.filesDir, "projects").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true }

    fun newId(): String = UUID.randomUUID().toString()
    fun directory(id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(root, id)
    }

    fun original(id: String) = File(directory(id), "original.pcm")
    fun vocal(project: Project) = project.activeStems?.let { vocal(project.id, it.key) } ?: original(project.id)
    fun vocal(id: String, key: String) = File(directory(id), "vocal-$key.pcm")
    fun backing(project: Project) = project.activeStems?.let { backing(project.id, it.key) }
    fun backing(id: String, key: String) = File(directory(id), "backing-$key.pcm")
    private fun metadata(id: String) = AtomicFile(File(directory(id), "project.pitchline"))
    private fun analysisFile(id: String, key: String) = AtomicFile(File(directory(id), "pitch-$key.bin"))

    private fun comparisonFile(id: String) = AtomicFile(File(directory(id), "comparison.json"))
    private fun inspectionKey(key: String, engine: PitchEngine, version: Int = if (engine.usesRmvpe) 4 else 2) =
        "$key-inspection-v$version-${engine.name.lowercase()}"

    private fun deleteInspections(id: String, key: String) {
        for (engine in PitchEngine.entries) {
            analysisFile(id, inspectionKey(key, engine)).delete()
            if (engine.usesRmvpe) analysisFile(id, inspectionKey(key, engine, 3)).delete()
        }
        analysisFile(id, inspectionKey(key, PitchEngine.RMVPE, 2)).delete()
    }
    fun trackAudio(id: String, track: String): File {
        require(UUID.fromString(track).toString() == track)
        return File(directory(id), "track-$track.pcm")
    }

    fun loadComparison(id: String): ComparisonProject {
        val metadata = comparisonFile(id)
        if (!metadata.baseFile.exists() && !File("${metadata.baseFile}.bak").exists()) return ComparisonProject()
        return json.decodeFromString<ComparisonProject>(metadata.readFully().decodeToString()).also {
            require(it.version == 1) { "未対応の比較プロジェクト形式です" }
        }
    }

    fun saveComparison(id: String, comparison: ComparisonProject) =
        atomic(comparisonFile(id)) { it.write(json.encodeToString(comparison).toByteArray()) }

    fun trackAnalysis(id: String, track: String) = readAnalysis(id, "track-$track")
    fun writeTrackAnalysis(id: String, track: String, analysis: Analysis) = writeAnalysis(id, "track-$track", analysis)
    fun deleteTrack(id: String, track: String) {
        trackAudio(id, track).delete()
        analysisFile(id, "track-$track").delete()
        deleteInspections(id, "track-$track")
    }

    private fun preciseKey(project: Project, track: String?) = if (track == null) project.analysisKey else "track-$track"

    fun hasInspection(project: Project, engine: PitchEngine, track: String? = null) =
        analysisFile(project.id, inspectionKey(preciseKey(project, track), engine)).baseFile.isFile

    fun cachedInspection(project: Project, engine: PitchEngine, track: String? = null): Analysis? =
        readCachedAnalysis(project.id, inspectionKey(preciseKey(project, track), engine))

    private fun readCachedAnalysis(id: String, key: String): Analysis? =
        try { readAnalysis(id, key) } catch (_: java.io.IOException) { null }

    fun writeInspection(project: Project, engine: PitchEngine, analysis: Analysis, track: String? = null) =
        writeAnalysis(project.id, inspectionKey(preciseKey(project, track), engine), analysis)

    fun effectiveTrackAnalysis(project: Project, track: VocalTrack) =
        track.analysisEngine?.let { engine ->
            cachedInspection(project, engine, track.id) ?: if (engine.usesRmvpe) {
                val key = "track-${track.id}"
                readCachedAnalysis(project.id, inspectionKey(key, engine, 3)) ?: if (engine == PitchEngine.RMVPE)
                    readCachedAnalysis(project.id, inspectionKey(key, engine, 2)) else null
            } else null
        } ?: trackAnalysis(project.id, track.id)

    @Synchronized
    fun save(project: Project) = atomic(metadata(project.id)) { it.write(json.encodeToString(project).toByteArray()) }

    @Synchronized
    fun load(id: String): Project {
        val project = json.decodeFromString<Project>(metadata(id).readFully().decodeToString())
        require(project.version == 1 && project.id == id) { "未対応のプロジェクト形式です" }
        return project
    }

    fun adoptArchive(id: String): Project {
        val project = json.decodeFromString<Project>(metadata(id).readFully().decodeToString())
        require(project.version == 1) { "未対応のプロジェクト形式です" }
        val safeKey = Regex("[a-zA-Z0-9.-]{1,110}")
        require(project.source == "original" || project.source in project.stems)
        require(project.stems.keys.all(safeKey::matches) && project.stems.values.all { safeKey.matches(it.key) })
        validateArchivedAudio(original(id), project.info)
        for ((_, stem) in project.stems) {
            validateArchivedAudio(vocal(id, stem.key), project.info)
            validateArchivedAudio(backing(id, stem.key), project.info)
        }
        val comparison = loadComparison(id)
        require(comparison.tracks.size <= 12 && comparison.tracks.map(VocalTrack::id).distinct().size == comparison.tracks.size)
        for (track in comparison.tracks) validateArchivedAudio(trackAudio(id, track.id), track.info)
        return project.copy(id = id, modified = System.currentTimeMillis()).also(::save)
    }

    private fun validateArchivedAudio(file: File, info: AudioInfo) {
        require(info.rate in 8000..192000 && info.channels in 1..2 && info.frames > 0 &&
            file.isFile && file.length() % (4 * info.channels) == 0L && file.length() / (4 * info.channels) == info.frames) {
            "バックアップ内の音源とメタデータが一致しません"
        }
    }

    fun recent(): List<Project> = root.listFiles().orEmpty().mapNotNull { runCatching { load(it.name) }.getOrNull() }
        .sortedByDescending { it.modified }

    fun writeAnalysis(id: String, key: String, analysis: Analysis) = atomic(analysisFile(id, key)) { stream ->
        writePitchAnalysis(stream, analysis)
    }

    fun readAnalysis(project: Project): Analysis = readAnalysis(project.id, project.analysisKey)

    private fun readAnalysis(id: String, key: String): Analysis = readPitchAnalysis(analysisFile(id, key).openRead())

    fun deleteStem(id: String, key: String) {
        vocal(id, key).delete()
        backing(id, key).delete()
        analysisFile(id, key).delete()
        deleteInspections(id, key)
    }

    fun deleteProject(id: String) = directory(id).deleteRecursively()

    private fun atomic(file: AtomicFile, writer: (java.io.FileOutputStream) -> Unit) {
        val stream = file.startWrite()
        try {
            writer(stream)
            file.finishWrite(stream)
        } catch (error: Throwable) {
            file.failWrite(stream)
            throw error
        }
    }
}

internal fun writePitchAnalysis(stream: OutputStream, analysis: Analysis) {
    val out = DataOutputStream(stream.buffered())
    out.writeInt(0x50495431)
    out.writeInt(analysis.hop)
    out.writeFloat(analysis.bpm)
    out.writeInt(analysis.f0.size)
    for (i in analysis.f0.indices) {
        out.writeFloat(analysis.f0[i])
        out.writeFloat(analysis.confidence[i])
    }
    out.writeInt(analysis.waveform.size)
    analysis.waveform.forEach(out::writeFloat)
    val raw = analysis.rawF0
    val rawConfidence = analysis.rawConfidence
    val rms = analysis.rms
    // Keep the legacy prefix readable by older APKs.
    if (raw != null && rawConfidence != null && rms != null) {
        out.writeInt(0x50495432)
        out.writeUTF(analysis.engine.name)
        for (i in raw.indices) {
            out.writeFloat(raw[i])
            out.writeFloat(rawConfidence[i])
            out.writeFloat(rms[i])
        }
    }
    out.flush()
}

internal fun readPitchAnalysis(stream: InputStream): Analysis =
    DataInputStream(stream.buffered()).use { input ->
        require(input.readInt() == 0x50495431) { "解析キャッシュを読み込めません" }
        val hop = input.readInt()
        val bpm = input.readFloat()
        val count = input.readInt()
        require(hop > 0 && count in 1..2_000_000)
        val f0 = FloatArray(count)
        val confidence = FloatArray(count)
        for (i in 0 until count) {
            f0[i] = input.readFloat()
            confidence[i] = input.readFloat()
        }
        val waveformSize = input.readInt()
        require(waveformSize in 1..12_000)
        val waveform = FloatArray(waveformSize) { input.readFloat() }
        val marker = try { input.readInt() } catch (_: java.io.EOFException) { 0 }
        if (marker != 0x50495432) return@use Analysis(hop, f0, confidence, waveform, bpm)
        val engine = PitchEngine.valueOf(input.readUTF())
        val raw = FloatArray(count)
        val rawConfidence = FloatArray(count)
        val rms = FloatArray(count)
        for (i in 0 until count) {
            raw[i] = input.readFloat()
            rawConfidence[i] = input.readFloat()
            rms[i] = input.readFloat()
        }
        Analysis(hop, f0, confidence, waveform, bpm, engine, raw, rawConfidence, rms)
    }
