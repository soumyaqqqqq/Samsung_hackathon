package com.friday.node.ml

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class OnlineTrainerTest {
    private val spec = TestSpec.spec
    private val d = spec.defaultWeights
    private val x = DoubleArray(14) { 0.5 }

    @Test
    fun stepMovesTowardLabelAndUpdatesLoraAdapters() {
        val before = StressModel.predictP(x, d, spec.defaultBias, spec)
        val (w1, b1) = OnlineTrainer.step(d.copyOf(), spec.defaultBias, x, 1, spec)
        val after = StressModel.predictP(x, w1, b1, spec)
        assertTrue("Expected prediction to move up: before=$before after=$after", after > before)

        // Step 1 moves B matrices (non-zero dL/dB because A != 0); step 2 also moves A matrices once B != 0.
        val m = spec.mlp!!
        val offA1 = 0
        val offB1 = offA1 + m.loraRank * m.inputDim
        val a1Before = w1.copyOfRange(offA1, offB1)
        val b1Diff = (offB1 until offB1 + m.hidden1 * m.loraRank).any { abs(w1[it] - d[it]) > 1e-9 }
        assertTrue("Expected LoRA B1 to update on first step", b1Diff)

        val (w2, _) = OnlineTrainer.step(w1, b1, x, 1, spec)
        val a1Diff = (0 until a1Before.size).any { abs(w2[offA1 + it] - a1Before[it]) > 1e-9 }
        assertTrue("Expected LoRA A1 to update on second step", a1Diff)
    }

    @Test
    fun clipHolds() {
        var w = d.copyOf()
        var b = spec.defaultBias
        val big = DoubleArray(14) { 4.0 }
        repeat(2_000) { OnlineTrainer.step(w, b, big, 1, spec).let { (nw, nb) -> w = nw; b = nb } }
        for (i in w.indices) assertTrue("w[$i]=${w[i]}", abs(w[i] - d[i]) <= spec.clip + 1e-9)
        assertTrue("b=$b", abs(b) <= spec.clip + 1e-9)
    }

    @Test
    fun l2PullsTowardDefaults() {
        val start = DoubleArray(d.size) { d[it] + 0.5 }
        val (w, _) = OnlineTrainer.step(start, spec.defaultBias, DoubleArray(14), 1, spec)
        var pulled = 0
        for (i in d.indices) {
            if (abs(w[i] - d[i]) < 0.5) pulled++
        }
        assertTrue("Expected L2 decay toward default adapters", pulled > d.size / 2)
    }
}
