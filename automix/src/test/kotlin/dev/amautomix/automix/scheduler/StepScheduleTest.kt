package dev.amautomix.automix.scheduler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StepScheduleTest {
    private val tolerance = 1e-12

    @Test
    fun halfSecondSplitsIntoPointTwoGrid() {
        assertEquals(listOf(0.0, 0.2, 0.5), StepSchedule.boundaries(listOf(0.0, 0.5)))
    }

    @Test
    fun oneSecondUsesExactBinary64GridWithoutEpsilon() {
        // Exact binary64 accumulation: 0.2 + 0.2 + 0.2 = 0.6000000000000001, leaving
        // remainder 0.3999999999999999 < twoSteps (0.4), so 0.8 is skipped (5 points, not 6).
        assertEquals(
            listOf(0.0, 0.2, 0.4, 0.6000000000000001, 1.0),
            StepSchedule.boundaries(listOf(0.0, 1.0))
        )
    }

    @Test
    fun exactTahoeBoundaryVectorsMatchReference() {
        assertEquals(listOf(0.0, 0.2, 0.5), StepSchedule.boundaries(listOf(0.0, 0.5), 0.2))
        assertEquals(listOf(0.0, 0.35), StepSchedule.boundaries(listOf(0.0, 0.35), 0.2))
        assertEquals(listOf(0.0, 0.2, 0.4), StepSchedule.boundaries(listOf(0.0, 0.4), 0.2))
        assertEquals(
            listOf(0.0, 0.2, 0.4, 0.6000000000000001, 1.0),
            StepSchedule.boundaries(listOf(0.0, 1.0), 0.2)
        )
        assertEquals(
            listOf(0.0, 0.2, 0.4, 0.6000000000000001, 0.9),
            StepSchedule.boundaries(listOf(0.0, 0.9), 0.2)
        )
        assertEquals(emptyList<Double>(), StepSchedule.boundaries(listOf(0.0, 0.1), 0.2))
    }

    @Test
    fun existingStepAnchorIsNotDuplicated() {
        assertEquals(listOf(0.0, 0.2, 0.5), StepSchedule.boundaries(listOf(0.0, 0.2, 0.5)))
    }

    @Test
    fun finalAnchorIsAlwaysPreserved() {
        val result = StepSchedule.boundaries(listOf(0.0, 1.1, 2.0))
        assertEquals(0.0, result.first(), tolerance)
        assertEquals(2.0, result.last(), tolerance)
        assertTrue(result.zipWithNext().all { (left, right) -> right > left })
    }

    @Test
    fun rejectsInvalidInput() {
        assertTrue(StepSchedule.boundaries(emptyList()).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.0, 0.15)).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.5, 0.5)).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.0, 0.5, 0.5)).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(1.0, 0.5)).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.0, 1.0), 0.0).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.0, 1.0), -0.2).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.0, 1.0), Double.NaN).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.0, 1.0), Double.POSITIVE_INFINITY).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.0, Double.NaN)).isEmpty())
        assertTrue(StepSchedule.boundaries(listOf(0.0, Double.POSITIVE_INFINITY)).isEmpty())
    }
}
