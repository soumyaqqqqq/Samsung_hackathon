package com.friday.node.ml

/**
 * Exact backpropagation SGD step through the frozen base MLP + trainable rank-r LoRA adapters
 * (A1, B1, A2, B2) and output head delta (dW3, db3). Mirrors src/backend/ml/train.py.
 */
object OnlineTrainer {
    fun step(w: DoubleArray, b: Double, x: DoubleArray, y: Int, spec: ModelSpec): Pair<DoubleArray, Double> {
        val m = spec.mlp
        if (m == null || w.size != spec.adapterSize) {
            val g = StressModel.predictP(x, w, b) - y
            val d = spec.defaultWeights
            val nw = DoubleArray(w.size) { i ->
                (w[i] - spec.lr * (g * x[i] + spec.l2 * (w[i] - d[i]))).coerceIn(d[i] - spec.clip, d[i] + spec.clip)
            }
            return nw to (b - spec.lr * g).coerceIn(-spec.clip, spec.clip)
        }

        val dIn = m.inputDim
        val h1Dim = m.hidden1
        val h2Dim = m.hidden2
        val r = m.loraRank
        val scale = m.loraScale

        val offA1 = 0
        val offB1 = offA1 + r * dIn
        val offA2 = offB1 + h1Dim * r
        val offB2 = offA2 + r * h1Dim
        val offDw3 = offB2 + h2Dim * r

        // Forward pass with cached hidden activations h1, h2 and probability p
        val fwd = StressModel.forwardMlp(x, w, b, spec)
        val h1 = fwd.h1
        val h2 = fwd.h2
        val g3 = fwd.p - y

        val grad = DoubleArray(w.size)

        // Output head delta gradients + backprop to h2 pre-activation delta2
        val delta2 = DoubleArray(h2Dim)
        for (i in 0 until h2Dim) {
            grad[offDw3 + i] = g3 * h2[i]
            val w3Eff = m.baseW3[i] + w[offDw3 + i]
            delta2[i] = g3 * w3Eff * (1.0 - h2[i] * h2[i])
        }

        // Layer 2 LoRA projections & gradients (W2_eff = baseW2 + scale * B2 @ A2)
        val u2 = DoubleArray(r) { k ->
            var s = 0.0
            val row = offA2 + k * h1Dim
            for (j in 0 until h1Dim) s += w[row + j] * h1[j]
            s
        }
        val btDelta2 = DoubleArray(r) { k ->
            var s = 0.0
            for (i in 0 until h2Dim) s += w[offB2 + i * r + k] * delta2[i]
            s
        }
        for (i in 0 until h2Dim) {
            for (k in 0 until r) {
                grad[offB2 + i * r + k] = scale * delta2[i] * u2[k]
            }
        }
        for (k in 0 until r) {
            for (j in 0 until h1Dim) {
                grad[offA2 + k * h1Dim + j] = scale * btDelta2[k] * h1[j]
            }
        }

        // Backprop to h1 pre-activation delta1 through effective W2_eff = baseW2 + scale * B2 @ A2
        val delta1 = DoubleArray(h1Dim) { j ->
            var dLh1 = 0.0
            for (i in 0 until h2Dim) {
                var w2Eff = m.baseW2[i * h1Dim + j]
                var loraIJ = 0.0
                for (k in 0 until r) loraIJ += w[offB2 + i * r + k] * w[offA2 + k * h1Dim + j]
                w2Eff += scale * loraIJ
                dLh1 += w2Eff * delta2[i]
            }
            dLh1 * (1.0 - h1[j] * h1[j])
        }

        // Layer 1 LoRA projections & gradients (W1_eff = baseW1 + scale * B1 @ A1)
        val u1 = DoubleArray(r) { k ->
            var s = 0.0
            val row = offA1 + k * dIn
            for (j in 0 until dIn) s += w[row + j] * x[j]
            s
        }
        val btDelta1 = DoubleArray(r) { k ->
            var s = 0.0
            for (i in 0 until h1Dim) s += w[offB1 + i * r + k] * delta1[i]
            s
        }
        for (i in 0 until h1Dim) {
            for (k in 0 until r) {
                grad[offB1 + i * r + k] = scale * delta1[i] * u1[k]
            }
        }
        for (k in 0 until r) {
            for (j in 0 until dIn) {
                grad[offA1 + k * dIn + j] = scale * btDelta1[k] * x[j]
            }
        }

        val d = spec.defaultWeights
        val nw = DoubleArray(w.size) { i ->
            (w[i] - spec.lr * (grad[i] + spec.l2 * (w[i] - d[i]))).coerceIn(d[i] - spec.clip, d[i] + spec.clip)
        }
        val nb = (b - spec.lr * g3).coerceIn(-spec.clip, spec.clip)
        return nw to nb
    }
}
