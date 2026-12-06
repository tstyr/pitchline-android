package com.pitchline.android

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TempoPcmTest {
    @Test fun tempoCorrectionKeepsFrequencyAndSeekReturnsStereo() {
        val sampleRate = 16000
        val tone = 212.0
        val source = object : PcmSource {
            override fun read(first: Long, frames: Int) =
                FloatArray(frames) { sin(2 * PI * tone * (first + it) / sampleRate).toFloat() }
            override fun close() = Unit
        }
        val reader = TempoPcm(source, AudioInfo(sampleRate, 1, sampleRate * 4L), sampleRate,
            VocalSync(offset = 0.25, ratio = 1.26))
        var at = 0L
        val audio = FloatArray(sampleRate)
        for (first in 0 until audio.size step 1024) {
            val count = minOf(1024, audio.size - first)
            val chunk = reader.read(at, count)
            for (i in 0 until count) audio[first + i] = chunk[2 * i]
            at += count
        }
        val crossings = (801 until 15200).count { audio[it - 1] <= 0 && audio[it] > 0 }
        assertEquals(tone, crossings * sampleRate / 14399.0, 4.0)
        val seek = reader.read(800, 1000)
        assertEquals(2000, seek.size)
        assertTrue(seek.indices.step(2).all { seek[it] == seek[it + 1] })
    }
}
