package com.pitchline.android

import kotlin.math.floor

enum class ComparisonListen(val label: String) {
    MIX("ミックス"), REFERENCE("A 基準"), TAKE("B 選択トラック"), ALTERNATE("A/B 交互"),
}

class ComparisonReader(
    store: ProjectStore, private val project: Project, comparison: ComparisonProject,
    private val listen: ComparisonListen, selected: String?,
) : PcmSource {
    private data class Source(
        val reader: PcmReader, val info: AudioInfo, val gain: Float, val sync: VocalSync,
        val tempo: TempoPcm? = null, val take: Boolean = false,
    )
    private val sources = ArrayList<Source>()
    private var previousRead = -1L
    private var takeTurn = false

    init {
        val solo = comparison.baseSolo || comparison.tracks.any { it.solo }
        try {
            if (listen == ComparisonListen.REFERENCE || listen == ComparisonListen.ALTERNATE ||
                (listen == ComparisonListen.MIX && !comparison.baseMuted && (!solo || comparison.baseSolo))) {
                sources += Source(PcmReader(store.vocal(project), project.info.channels), project.info,
                    comparison.baseGain, VocalSync())
            }
            for (track in comparison.tracks) {
                val enabled = when (listen) {
                    ComparisonListen.MIX -> !track.muted && (!solo || track.solo)
                    ComparisonListen.TAKE, ComparisonListen.ALTERNATE -> track.id == selected
                    ComparisonListen.REFERENCE -> false
                }
                if (enabled) {
                    val reader = PcmReader(store.trackAudio(project.id, track.id), track.info.channels)
                    val clock = track.sync(project.analysisKey)
                    val tempo = if (clock.ratio != 1.0) TempoPcm(reader, track.info, project.info.rate, clock) else null
                    sources += Source(reader, track.info, track.gain, clock, tempo, take = true)
                }
            }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    override fun read(first: Long, frames: Int): FloatArray {
        val channels = 2
        val output = FloatArray(frames * channels)
        if (listen == ComparisonListen.ALTERNATE && first <= previousRead) takeTurn = !takeTurn
        previousRead = first
        for ((reader, info, gain, sync, tempo, take) in sources) {
            if (gain <= 0f || (listen == ComparisonListen.ALTERNATE && take != takeTurn)) continue
            if (tempo != null) {
                val samples = tempo.read(first, frames)
                for (i in samples.indices) output[i] += samples[i] * gain
                continue
            }
            val start = sync.audioTime(first.toDouble() / project.info.rate) * info.rate
            val step = sync.ratio * info.rate / project.info.rate
            val low = floor(start).toLong().coerceAtLeast(0)
            val high = (floor(start + step * (frames - 1)).toLong() + 2).coerceAtMost(info.frames)
            if (high <= low) continue
            val input = reader.read(low, (high - low).toInt())
            for (frame in 0 until frames) {
                val index = start + step * frame - low
                if (index < 0 || index >= high - low) continue
                val before = index.toInt()
                val after = minOf(before + 1, (high - low - 1).toInt())
                val blend = (index - before).toFloat()
                for (channel in 0 until channels) {
                    val sourceChannel = minOf(channel, info.channels - 1)
                    val a = input[before * info.channels + sourceChannel]
                    val b = input[after * info.channels + sourceChannel]
                    output[frame * channels + channel] += (a + (b - a) * blend) * gain
                }
            }
        }
        return output
    }

    override fun close() { sources.forEach { it.reader.close() } }
}
