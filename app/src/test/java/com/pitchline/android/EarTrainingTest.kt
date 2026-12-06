package com.pitchline.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

class EarTrainingTest {
    @Test fun eachExerciseCreatesAnAudibleQuestionAndAValidAnswer() {
        for (exercise in EarExercise.entries) for (difficulty in earDifficulties) {
            val question = earQuestion(exercise, difficulty, random = Random(difficulty))
            assertTrue(question.answer in question.options.indices)
            val audio = synthesizeEarTones(question.phrases, question.timbre)
            assertTrue(audio.any { abs(it) > 0.1f })
            assertEquals(0f, audio.first(), 0f)
            assertEquals(0f, audio.last(), 0f)
            if (exercise in setOf(EarExercise.HIGH_LOW, EarExercise.TUNING)) {
                val difference = (question.phrases[1].single().note - question.phrases[0].single().note) * 100
                assertEquals(difficulty, abs(difference).roundToInt())
                assertEquals(question.answer == 1, difference > 0)
            }
        }
    }

    @Test fun adaptsAndRetainsAttemptCounts() {
        var history = EarHistory()
        repeat(6) { history = history.record(true, 0, true) }
        assertEquals(3, history.level)
        repeat(6) { history = history.record(false, 1, true) }
        assertEquals(2, history.level)
        assertEquals(12, history.attempts)
        assertEquals(6, history.correct)
        assertEquals(1, history.weak)
    }
}
