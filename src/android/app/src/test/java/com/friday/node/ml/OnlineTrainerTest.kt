package com.friday.node.ml

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class OnlineTrainerTest {
    private val spec = TestSpec.spec
    private val d = spec.defaultWeights
    private val x = DoubleArray(14) { 0.5 }

    @Test
    fun stepMovesTowardLabel() {
        val before = StressModel.predictP(x, d, spec.defaultBias)
        val (w, b) = OnlineTrainer.step(d.copyOf(), spec.defaultBias, x, 1, spec)
        assertTrue(StressModel.predictP(x, w, b) > before)
    }

    @Test
    fun clipHolds() {
        var w = d.copyOf()
        var b = spec.defaultBias
        val big = DoubleArray(14) { 4.0 }
        repeat(10_000) { OnlineTrainer.step(w, b, big, 1, spec).let { (nw, nb) -> w = nw; b = nb } }
        for (i in w.indices) assertTrue("w[$i]=${w[i]}", abs(w[i] - d[i]) <= spec.clip + 1e-9)
    }

    @Test
    fun l2PullsTowardDefaults() {
        val start = DoubleArray(14) { d[it] + 1.0 }
        val (w, _) = OnlineTrainer.step(start, spec.defaultBias, DoubleArray(14), 1, spec)
        for (i in w.indices) assertTrue(abs(w[i] - d[i]) < 1.0)
    }
}
