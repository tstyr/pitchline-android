package com.pitchline.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SongGrowthTest {
    @Test fun scoreRequiresAConfirmedMidiSourceAndKeepsUnvoicedFramesInItsDenominator() = runBlocking {
        val info = AudioInfo(10000, 1, 40000L)
        val reference = Analysis(100, FloatArray(400) { 220f }, FloatArray(400) { 1f }, floatArrayOf(0.4f), 0f)
        val take = reference.copy(f0 = FloatArray(400) { if (it < 200) 220f else 0f })
        val track = VocalTrack("take", "test", TrackRole.TAKE, info, 0)
        val clock = VocalSync(confidence = 0.98f)
        assertNull(growthValues(reference, info, take, track, clock).midiAccuracy)
        val result = growthValues(reference, info, take, track, clock, score = ScoreMelody(reference, info, VocalSync()))
        assertEquals(50.0, result.midiAccuracy!!, 2.0)
        assertEquals(50.0, result.midiCoverage!!, 2.0)
        assertEquals(0.0, result.pitchError!!, 0.1)
    }
}
