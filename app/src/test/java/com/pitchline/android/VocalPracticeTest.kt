package com.pitchline.android

import org.junit.Assert.assertTrue
import org.junit.Test

class VocalPracticeTest {
    @Test fun everyLessonKeepsItsNotesInsideTheComfortableRange() {
        val ranges = listOf(36..36, 48..51, 55..67, 74..84)
        for (exercise in VocalExercise.entries) for (range in ranges) {
            val targets = vocalTargets(exercise, range.first, range.last)
            assertTrue(targets.isNotEmpty())
            assertTrue(targets.all { it.midi in range && it.seconds > 0 })
        }
    }
}
