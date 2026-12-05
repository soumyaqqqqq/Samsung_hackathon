package com.friday.node.ml

/** Maps the dashboard "Does this feel right?" answer to a training label. */
object CheckIn {
    enum class Choice { CALMER, ABOUT_RIGHT, MORE_STRESSED }

    /** [p] is the labelled sample's own model probability, so "About right" confirms that window's call. */
    fun labelFor(choice: Choice, p: Double): Int = when (choice) {
        Choice.CALMER -> 0
        Choice.MORE_STRESSED -> 1
        Choice.ABOUT_RIGHT -> if (p >= 0.5) 1 else 0
    }
}
