package com.friday.node.ml

import org.junit.Assert.assertEquals
import org.junit.Test

class CheckInMappingTest {
    @Test
    fun fromProbability() {
        assertEquals(0, CheckIn.labelFor(CheckIn.Choice.ABOUT_RIGHT, 0.494))
        assertEquals(1, CheckIn.labelFor(CheckIn.Choice.ABOUT_RIGHT, 0.5))
    }

    @Test
    fun mapping() {
        assertEquals(0, CheckIn.labelFor(CheckIn.Choice.CALMER, 0.9))
        assertEquals(1, CheckIn.labelFor(CheckIn.Choice.MORE_STRESSED, 0.1))
        assertEquals(0, CheckIn.labelFor(CheckIn.Choice.ABOUT_RIGHT, 0.49))
        assertEquals(1, CheckIn.labelFor(CheckIn.Choice.ABOUT_RIGHT, 0.5))
    }
}
