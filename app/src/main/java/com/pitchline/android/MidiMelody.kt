package com.pitchline.android

import java.io.DataInputStream
import java.io.InputStream
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.sin

@Serializable
data class MidiNote(val start: Double, val end: Double, val key: Int, val velocity: Int)

data class MidiLine(val track: Int, val channel: Int, val notes: List<MidiNote>, val polyphonic: Boolean) {
    val label get() = "トラック ${track + 1} / Ch ${channel + 1} · ${notes.size} 音"
}

private data class MidiTicks(val start: Long, val end: Long, val key: Int, val velocity: Int)
private data class MidiTempo(val tick: Long, val micros: Int)

fun readMidi(input: InputStream): List<MidiLine> {
    val stream = DataInputStream(input.buffered())
    require(stream.readInt() == 0x4d546864) { "標準MIDIファイルを選んでください" }
    val header = stream.readInt()
    require(header in 6..1024) { "MIDIのヘッダーが不正です" }
    val format = stream.readUnsignedShort()
    val count = stream.readUnsignedShort()
    val division = stream.readUnsignedShort()
    require(format in 0..1 && count in 1..128 && (format != 0 || count == 1) && division > 0) {
        "SMF 形式0または1のMIDIを選んでください"
    }
    stream.readFully(ByteArray(header - 6))
    val tempos = ArrayList<MidiTempo>()
    tempos += MidiTempo(0, 500_000)
    var remaining = 4 * 1024 * 1024
    var eventCount = 0
    val lines = ArrayList<Triple<Int, Int, List<MidiTicks>>>()
    repeat(count) { track ->
        require(stream.readInt() == 0x4d54726b) { "MIDIトラックが不正です" }
        val bytes = stream.readInt()
        require(bytes in 0..remaining) { "MIDIファイルが大きすぎます（4 MiBまで）" }
        remaining -= bytes
        val data = ByteArray(bytes)
        stream.readFully(data)
        val events = MidiEvents(data)
        val notes = Array(16) { ArrayList<MidiTicks>() }
        val active = HashMap<Int, ArrayDeque<Triple<Long, Int, Int>>>()
        var tick = 0L
        var running = 0
        while (events.hasMore) {
            tick += events.variable()
            require(++eventCount <= 400_000) { "MIDIイベントが多すぎます" }
            val first = events.peek()
            val status = if (first >= 0x80) events.byte() else running
            when {
                status == 0xff -> {
                    running = 0
                    val type = events.byte()
                    val length = events.variable()
                    when {
                        type == 0x2f -> { events.skip(length); break }
                        type == 0x51 && length == 3 -> {
                            val tempo = (events.byte() shl 16) or (events.byte() shl 8) or events.byte()
                            if (tempo > 0) tempos += MidiTempo(tick, tempo)
                        }
                        else -> events.skip(length)
                    }
                }
                status == 0xf0 || status == 0xf7 -> {
                    running = 0
                    events.skip(events.variable())
                }
                status in 0x80..0xef -> {
                    running = status
                    val channel = status and 15
                    val command = status and 0xf0
                    val key = events.data()
                    val value = if (command == 0xc0 || command == 0xd0) 0 else events.data()
                    if (channel == 9) continue
                    val index = channel * 128 + key
                    if (command == 0x90 && value > 0) {
                        active.getOrPut(index) { ArrayDeque() }.addLast(Triple(tick, key, value))
                    } else if (command == 0x80 || command == 0x90) {
                        val queue = active[index] ?: continue
                        val (start, pitch, velocity) = queue.removeFirst()
                        if (queue.isEmpty()) active.remove(index)
                        if (tick > start) notes[channel] += MidiTicks(start, tick, pitch, velocity)
                    }
                }
                else -> error("MIDIイベントを読み込めません")
            }
        }
        for ((index, queue) in active) for ((start, key, velocity) in queue) {
            if (tick > start) notes[index / 128] += MidiTicks(start, tick, key, velocity)
        }
        notes.forEachIndexed { channel, pitches -> if (pitches.isNotEmpty()) lines += Triple(track, channel, pitches) }
    }
    require(lines.isNotEmpty()) { "MIDIにメロディーノートがありません" }
    val converter = MidiClock(division, tempos)
    return lines.map { (track, channel, notes) ->
        val ordered = notes.sortedWith(compareBy<MidiTicks> { it.start }.thenByDescending { it.key })
        var last = 0L
        var polyphonic = false
        val melody = ordered.mapNotNull { note ->
            if (note.start < last) polyphonic = true
            val start = maxOf(last, note.start)
            if (note.end <= start) return@mapNotNull null
            last = note.end
            MidiNote(converter.seconds(start), converter.seconds(note.end), note.key, note.velocity)
        }
        MidiLine(track, channel, melody, polyphonic)
    }
}

private class MidiEvents(private val data: ByteArray) {
    private var at = 0
    val hasMore get() = at < data.size
    fun peek(): Int {
        require(hasMore) { "MIDIイベントが途中で終わっています" }
        return data[at].toInt() and 255
    }
    fun byte() = peek().also { at++ }
    fun data() = byte().also { require(it < 128) { "MIDIデータバイトが不正です" } }
    fun skip(count: Int) {
        require(count in 0..data.size - at) { "MIDIイベントの長さが不正です" }
        at += count
    }
    fun variable(): Int {
        var value = 0
        repeat(4) {
            val next = byte()
            value = (value shl 7) or (next and 127)
            if (next < 128) return value
        }
        error("MIDIの可変長値が不正です")
    }
}

private class MidiClock(private val division: Int, tempos: List<MidiTempo>) {
    private val changes = tempos.sortedBy { it.tick }
    private val ticksPerSecond = if (division and 0x8000 == 0) null else {
        val frames = (256 - (division shr 8)).let { if (it == 29) 30_000.0 / 1001 else it.toDouble() }
        require(frames in 24.0..30.0 && division and 255 != 0) { "MIDIの時間分割が不正です" }
        frames * (division and 255)
    }
    private val times = DoubleArray(changes.size).apply {
        for (i in 1 until size) this[i] = this[i - 1] + secondsBetween(changes[i - 1], changes[i].tick)
    }
    private fun secondsBetween(tempo: MidiTempo, tick: Long) =
        (tick - tempo.tick).toDouble() / division * tempo.micros / 1_000_000
    fun seconds(tick: Long): Double {
        ticksPerSecond?.let { return tick / it }
        var first = 0
        var last = changes.size
        while (first + 1 < last) {
            val middle = (first + last) / 2
            if (changes[middle].tick <= tick) first = middle else last = middle
        }
        return times[first] + secondsBetween(changes[first], tick)
    }
}

suspend fun renderMidi(line: MidiLine, file: File, progress: Progress): Pair<AudioInfo, Analysis> {
    val rate = 16_000
    val seconds = line.notes.last().end + 0.08
    require(seconds.isFinite() && seconds / 0.012 <= 2_000_000) { "MIDIの再生時間が長すぎます" }
    val info = AudioInfo(rate, 1, ceil(seconds * rate).toLong().coerceAtLeast(1))
    val context = currentCoroutineContext()
    PcmWriter(file).use { pcm ->
        val buffer = FloatArray(4096)
        var first = 0L
        var index = 0
        while (first < info.frames) {
            context.ensureActive()
            val count = minOf(buffer.size.toLong(), info.frames - first).toInt()
            for (i in 0 until count) {
                val time = (first + i).toDouble() / rate
                while (index < line.notes.lastIndex && time >= line.notes[index].end) index++
                val note = line.notes[index]
                val age = time - note.start
                val left = note.end - time
                buffer[i] = if (age < 0 || left <= 0) 0f else {
                    val fade = minOf(1.0, age / 0.009, left / 0.012)
                    val phase = 2 * PI * frequency(note.key.toFloat()) * age
                    ((sin(phase) + 0.21 * sin(2 * phase)) * fade * (0.10 + 0.19 * note.velocity / 127)).toFloat()
                }
            }
            pcm.write(buffer, count = count)
            first += count
            progress(0.65f * first / info.frames)
        }
    }
    val measured = Processing.analyze(file, info, detectPitch = false) { progress(0.65f + 0.35f * it) }
    var index = 0
    val score = FloatArray(measured.f0.size) { frame ->
        val time = frame.toLong() * measured.hop.toDouble() / rate
        while (index < line.notes.lastIndex && time >= line.notes[index].end) index++
        val note = line.notes[index]
        if (time >= note.start && time < note.end) frequency(note.key.toFloat()) else 0f
    }
    return info to measured.copy(f0 = score, confidence = FloatArray(score.size) { if (score[it] > 0) 1f else 0f },
        rawF0 = score, rawConfidence = FloatArray(score.size) { if (score[it] > 0) 1f else 0f })
}
