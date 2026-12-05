package com.friday.node.ml

import org.junit.Assert.assertEquals
import org.junit.Test

class BandsConsistencyTest {
    @Test
    fun bandsMatchSpec() {
        val spec = TestSpec.spec
        assertEquals(spec.bandElevated, StressBands.ELEVATED)
        assertEquals(spec.bandFocusShield, StressBands.FOCUS_SHIELD)
        assertEquals(spec.bandCritical, StressBands.CRITICAL)
    }

    @Test
    fun specLoadsFromClasspathWithoutContext() {
        assertEquals(TestSpec.spec.defaultBias, ModelSpec.default().defaultBias, 0.0)
    }
}
