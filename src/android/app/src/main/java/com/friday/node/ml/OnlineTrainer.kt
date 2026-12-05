package com.friday.node.ml

/** One SGD step on cross-entropy, L2-anchored to the default weights. Mirrors the hub objective (ml/train.py). */
object OnlineTrainer {
    fun step(w: DoubleArray, b: Double, x: DoubleArray, y: Int, spec: ModelSpec): Pair<DoubleArray, Double> {
        val g = StressModel.predictP(x, w, b) - y
        val d = spec.defaultWeights
        val nw = DoubleArray(w.size) { i ->
            (w[i] - spec.lr * (g * x[i] + spec.l2 * (w[i] - d[i]))).coerceIn(d[i] - spec.clip, d[i] + spec.clip)
        }
        return nw to (b - spec.lr * g)
    }
}
