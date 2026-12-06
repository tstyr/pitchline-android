package com.pitchline.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class VocalComparisonTest {
    private val referenceInfo = AudioInfo(10_000, 1, 90_000)
    private val takeInfo = AudioInfo(12_000, 2, 135_600)
    private val pitches = listOf(0f, 61f, 63f, 0f, 70f, 66f, 0f, 64f, 72f, 67f, 60f, 0f)

    private fun analysis(info: AudioInfo, melody: (Double) -> Float): Analysis {
        val hop = info.rate / 100
        val f0 = FloatArray((info.frames / hop).toInt()) { i ->
            melody(i * 0.01).let { if (it > 0f) frequency(it) else 0f }
        }
        return Analysis(hop, f0, FloatArray(f0.size) { if (f0[it] > 0) 0.95f else 0f }, floatArrayOf(0.6f), 0f)
    }

    private fun melody(time: Double): Float = if (time < 0) 0f else pitches.getOrElse((time / 0.6).toInt()) { 0f }

    @Test fun alignsTransposedVocalWithDifferentSampleRateDelayAndTempo() = runBlocking {
        val reference = analysis(referenceInfo, ::melody)
        val take = analysis(takeInfo) { t -> melody((t - 0.67) / 1.10).let { if (it > 0) it + 3 else 0f } }
        val sync = alignVocals(reference, referenceInfo, take, takeInfo) {}
        assertEquals(300, sync.keyCents)
        assertEquals(0.67, sync.offset, 0.14)
        assertEquals(1.10, sync.ratio, 0.045)
        assertTrue(sync.confidence!! > 0.73)
        assertTrue(sync.warp.size > 6)
        assertEquals(0.67 + 4.4, sync.pitchTime(4.0), 0.19)
    }

    @Test fun manualAnchorsChangePitchMappingOnlyAndStayMonotonic() {
        val sync = VocalSync(offset = 0.5, ratio = 1.1)
        val anchored = sync.withAnchor(SyncPoint(2.0, 3.1))!!.withAnchor(SyncPoint(4.0, 4.3))!!
        assertEquals(3.7, anchored.pitchTime(3.0), 0.001)
        assertEquals(3.8, anchored.audioTime(3.0), 0.001)
        assertNull(anchored.withAnchor(SyncPoint(3.0, 1.0)))
        assertNull(anchored.withAnchor(SyncPoint(Double.NaN, 2.0)))
    }

    @Test fun localAlignmentDoesNotEraseTimingErrorOrOffPitchSinging() = runBlocking {
        val reference = analysis(referenceInfo) { if (it in 1.0..2.0) 62f else 0f }
        val take = analysis(takeInfo) { if (it in 1.16..2.16) 62.8f else 0f }
        val sync = VocalSync(confidence = 0.88f, anchors = listOf(SyncPoint(1.0, 1.16), SyncPoint(2.0, 2.16)))
        val results = findPracticeRegions(reference, referenceInfo, take, takeInfo, sync)
        val sharp = results.firstOrNull { it.type == PracticeFinding.SHARP }
        val late = results.firstOrNull { it.type == PracticeFinding.LATE }
        assertNotNull(sharp)
        assertNotNull(late)
        assertEquals(80, sharp!!.value.roundToInt())
        assertEquals(160.0, late!!.value, 15.0)
    }

    @Test fun silenceDoesNotProduceAnAlignmentOrPracticeGrade() = runBlocking {
        val reference = analysis(referenceInfo, ::melody)
        val silent = analysis(takeInfo) { 0f }
        val sync = alignVocals(reference, referenceInfo, silent, takeInfo) {}
        assertEquals(0f, sync.confidence)
        assertTrue(sync.warp.isEmpty())
        assertFalse(findPracticeRegions(reference, referenceInfo, silent, takeInfo, sync).isNotEmpty())
    }
}
