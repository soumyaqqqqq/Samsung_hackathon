package com.friday.node.ml

import org.junit.Assert.assertEquals
import org.junit.Test

class CheckInMappingTest {
    @Test
    fun mapping() {
        assertEquals(0, CheckIn.labelFor(CheckIn.Choice.CALMER, 90))
        assertEquals(1, CheckIn.labelFor(CheckIn.Choice.MORE_STRESSED, 10))
        assertEquals(0, CheckIn.labelFor(CheckIn.Choice.ABOUT_RIGHT, 49))
        assertEquals(1, CheckIn.labelFor(CheckIn.Choice.ABOUT_RIGHT, 50))
    }
}
