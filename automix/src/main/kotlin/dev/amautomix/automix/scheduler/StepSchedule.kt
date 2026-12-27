package dev.amautomix.automix.scheduler

/**
 * 0.2 s stepped transition-time grid, copied from And-Mix TahoeStepSchedule
 * (macOS 25G83 native boundary loop 0x27ecf437c).
 *
 * Rule: emit a grid point only while two whole steps still fit before the
 * current preferred anchor, then close that anchor when at least one step
 * remains. The final anchor is always preserved.
 *
 * Therefore anchors [0.0, 0.5] with step 0.2 expand to
 *   0.0, 0.2, 0.5
 * while [0.0, 1.0] accumulates exact binary64 steps and expands to
 *   0.0, 0.2, 0.4, 0.6000000000000001, 1.0
 * (after three steps the remainder 1.0 - 0.6000000000000001 is 0.3999999999999999 < twoSteps,
 * so the 0.8 grid point is skipped and the final anchor closes directly).
 */
object StepSchedule {
    const val DEFAULT_STEP_SECONDS: Double = 0.2

    fun boundaries(
        anchors: List<Double>,
        step: Double = DEFAULT_STEP_SECONDS
    ): List<Double> {
        if (anchors.isEmpty() || !(step > 0.0) || !step.isFinite()) return emptyList()
        for (index in anchors.indices) {
            val value = anchors[index]
            if (!value.isFinite()) return emptyList()
            if (index > 0 && value <= anchors[index - 1]) return emptyList()
        }
        val first = anchors[0]
        val end = anchors[anchors.size - 1]
        if (end - first < step) return emptyList()

        val result = ArrayList<Double>()
        var previous = first
        result.add(previous)
        val twoSteps = step + step
        for (index in anchors.indices) {
            val anchor = anchors[index]
            var remaining = anchor - previous
            while (twoSteps <= remaining) {
                previous += step
                result.add(previous)
                remaining = anchor - previous
            }
            if (index + 1 == anchors.size) {
                if (previous != anchor) {
                    previous = anchor
                    result.add(previous)
                }
            } else if (remaining >= step) {
                previous = anchor
                result.add(previous)
            }
        }
        return result.toList()
    }
}
