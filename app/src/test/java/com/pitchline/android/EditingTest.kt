package com.pitchline.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class EditingTest {
    private val analysis = Analysis(576, FloatArray(200) { i ->
        if (i in 87..108) 0f else frequency(57 + 0.7f * sin(i * 2 * PI * 5.0 * 0.012).toFloat())
    }, FloatArray(200) { 0.98f }, FloatArray(100), 120f)

    @Test fun shortVoicingDropoutKeepsOneNoteWithoutFillingTheOriginalF0() {
        val hz = FloatArray(75) { 220f }
        hz[32] = 0f
        hz[33] = 0f
        val analysis = Analysis(480, hz, FloatArray(hz.size) { 0.95f }, floatArrayOf(0.6f), 0f)
        val note = segment(analysis, 48000).single()
        assertEquals(0, note.start)
        assertEquals(75, note.end)
        assertEquals(0f, analysis.f0[32], 0f)
    }

    @Test fun segmentsDetectTheBreathAndKeepTheContinuousCurve() {
        val notes = segment(analysis, 48000)
        assertEquals(listOf(0 until 87, 109 until 200), notes.map { it.start until it.end })
        val target = targetCurve(analysis, notes, 48000)
        assertFalse(target.changed)
        assertTrue(target.midi[100].isNaN())
        assertEquals(midi(analysis.f0[30]), target.midi[30], 0.001f)
    }

    @Test fun rmvpeNotesStopAtEachUnvoicedFrameAndKeepAShortStableHighNote() {
        val f0 = FloatArray(75) { frame ->
            when (frame) {
                28, 57, 63 -> 0f
                in 58..62 -> 552f
                else -> frequency(57 + 0.68f * sin(frame * .01 * 2 * PI * 6).toFloat())
            }
        }
        val measured = Analysis(480, f0, FloatArray(75) { 0.90f }, floatArrayOf(.5f), 0f, PitchEngine.RMVPE)
        val notes = segment(measured, 48000)
        assertEquals(listOf(0 until 28, 29 until 57, 58 until 63, 64 until 75), notes.map { it.start until it.end })
        assertEquals(midi(552f), notes[2].center, .001f)
        assertTrue(targetCurve(measured, notes, 48000).midi[28].isNaN())
    }

    @Test fun tenMillisecondNotesKeepVibratoAndRequireASustainedChange() {
        val f0 = FloatArray(100) { i ->
            frequency(57f + if (i in 22..23) 12f else if (i >= 55) 7f else
                .68f * sin(i * .01 * 2 * PI * 6).toFloat())
        }
        val notes = segment(Analysis(480, f0, FloatArray(100) { .9f }, floatArrayOf(.5f), 0f), 48000)
        assertEquals(listOf(0 until 55, 55 until 100), notes.map { it.start until it.end })
    }

    @Test fun decimationPreservesExtremaOnEitherSideOfAnUnvoicedFrame() {
        val values = floatArrayOf(2f, 8f, 1f, 5f, Float.NaN, 2f, 9f, 6f, 8f, 7f)
        val indices = mutableListOf<Int>()
        val starts = mutableListOf<Int>()
        decimateCurve(0, values.lastIndex, 8, { values[it] }) { index, _, newRun ->
            indices += index
            if (newRun) starts += index
        }
        assertEquals(listOf(0, 1, 2, 3, 5, 6, 7, 8, 9), indices)
        assertEquals(listOf(0, 5), starts)
    }

    @Test fun centsDrawingAndStraightenReachTheTargetFedToDsp() {
        val note = segment(analysis, 48000).first()
        val changes = note.copy(controls = Controls(semitones = 1, cents = 50f, straighten = 1f),
            drawing = listOf(CurvePoint(45, 60f), CurvePoint(53, 61f)))
        val target = targetCurve(analysis, listOf(changes), 48000)
        assertTrue(target.changed)
        assertEquals(note.center + 1.5f, target.midi[25], 0.001f)
        assertEquals(60.5f, target.midi[49], 0.001f)
        assertEquals(target.midi[49], midi(analysis.f0[49]) + target.cents[49] / 100, 0.001f)
        assertEquals(0f, target.cents[100], 0f)
    }

    @Test fun originalVibratoPeriodAndDepthAreMeasured() {
        val note = segment(analysis, 48000).first()
        val measured = requireNotNull(estimateVibrato(note, analysis, 48000))
        assertEquals(5f, measured.rateHz, 0.20f)
        assertEquals(70f, measured.depthCents, 6f)
    }

    @Test fun adjacentNoteOffsetsCrossfadeAtTheRequestedTransition() {
        val f0 = analysis.copy(f0 = FloatArray(200) { frequency(if (it < 100) 57f else 60f) })
        val left = Note(1, 0, 100, 57f, Controls(semitones = 2, transitionMs = 90f))
        val right = Note(2, 100, 200, 60f, Controls(semitones = -2, transitionMs = 90f))
        val target = targetCurve(f0, listOf(left, right), 48000)
        assertEquals(200f, target.cents[80], 0.001f)
        assertEquals(-200f, target.cents[120], 0.001f)
        assertTrue(target.cents[100] in -60f..0f)
        assertTrue(target.cents[99] in 0f..60f)
    }

    @Test fun scaleAndUndoRedoRemainDeterministic() {
        val notes = segment(analysis, 48000)
        val history = NoteHistory(notes)
        val changed = listOf(notes.first().copy(controls = Controls(cents = 50f)), notes.last())
        val updated = history.edit(notes, changed)
        assertEquals(notes, updated.back().notes)
        assertEquals(changed, updated.back().forward().notes)
        assertTrue(updated.back().edit(notes, changed.reversed()).redo.isEmpty())
        assertEquals(60, MusicalScale(0, ScaleMode.MAJOR).closest(60.3f))
        assertEquals(63, MusicalScale(0, ScaleMode.MINOR).closest(62.8f))
    }
}
