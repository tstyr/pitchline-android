package com.pitchline.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MidiMelodyTest {
    private fun smf(vararg events: IntArray): ByteArrayInputStream {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(0x4d546864)
            output.writeInt(6)
            output.writeShort(if (events.size == 1) 0 else 1)
            output.writeShort(events.size)
            output.writeShort(480)
            events.forEach { track ->
                output.writeInt(0x4d54726b)
                output.writeInt(track.size)
                track.forEach { output.writeByte(it) }
            }
        }
        return ByteArrayInputStream(bytes.toByteArray())
    }

    @Test fun tempoMapAndRunningStatusPreserveAbsoluteNoteTimes() {
        val clock = intArrayOf(0, 0xff, 0x51, 3, 0x07, 0xa1, 0x20,
            0x83, 0x60, 0xff, 0x51, 3, 0x0f, 0x42, 0x40, 0, 0xff, 0x2f, 0)
        val melody = intArrayOf(0, 0x90, 60, 96, 0x83, 0x60, 60, 0, 0, 64, 107,
            0x83, 0x60, 0x80, 64, 0, 0, 0xff, 0x2f, 0)
        val line = readMidi(smf(clock, melody)).single()
        assertEquals(1, line.track)
        assertEquals(listOf(MidiNote(0.0, 0.5, 60, 96), MidiNote(0.5, 1.5, 64, 107)), line.notes)
    }

    @Test fun differentChannelsCanBeSelectedAndPercussionIsExcluded() {
        val melody = intArrayOf(0, 0x90, 60, 80, 0, 0x91, 64, 85, 0, 0x99, 35, 85,
            0x83, 0x60, 0x80, 60, 0, 0, 0x81, 64, 0, 0, 0x89, 35, 0, 0, 0xff, 0x2f, 0)
        assertEquals(listOf(0, 1), readMidi(smf(melody)).map(MidiLine::channel))
    }

    @Test fun malformedEventsFailWithoutReadingPastTrack() {
        val invalid = intArrayOf(0, 0xff, 0x03, 0x7f, 66)
        val error = assertThrows(IllegalArgumentException::class.java) { readMidi(smf(invalid)) }
        assertTrue(error.message.orEmpty().contains("長さ"))
    }
}
