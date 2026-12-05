package com.friday.node.ml

/** Maps the dashboard "Does this feel right?" answer to a training label. */
object CheckIn {
    enum class Choice { CALMER, ABOUT_RIGHT, MORE_STRESSED }

    fun labelFor(choice: Choice, displayedScore: Int): Int = when (choice) {
        Choice.CALMER -> 0
        Choice.MORE_STRESSED -> 1
        Choice.ABOUT_RIGHT -> if (displayedScore >= StressBands.ELEVATED) 1 else 0
    }
}
