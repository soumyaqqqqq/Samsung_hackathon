package com.friday.node.ml

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tanh

/** On-device stress model. Mirrors src/backend/ml/features.py exactly (ParityTest enforces it). */
object StressModel {
    const val METRIC_SWITCHES = "metric_app_switches"
    const val METRIC_NOTIFS = "metric_notifications"
    const val METRIC_CADENCE = "metric_typing_cadence"

    fun roundHalfUp(v: Double): Int = floor(v + 0.5).toInt()

    fun isWork(input: FeatureInput, spec: ModelSpec): Boolean {
        if (input.domainCategory in spec.workCategories) return true
        val app = input.focusedApp?.lowercase() ?: return false
        return spec.workAppSubstrings.any { app.contains(it) }
    }

    fun flowFires(input: FeatureInput, spec: ModelSpec): Boolean =
        isWork(input, spec) && input.notifications <= spec.flowMaxNotifications

    private fun z(value: Double, metric: String, input: FeatureInput, spec: ModelSpec): Pair<Double, Boolean> {
        val b = input.baselines[metric] ?: return 0.0 to false
        if (b.count < spec.baselineMinSamples || b.std <= 1e-4) return 0.0 to false
        return ((value - b.mean) / b.std).coerceIn(-spec.zClip, spec.zClip) to true
    }

    fun extract(input: FeatureInput, spec: ModelSpec): FeatureVector {
        val cadence = input.typingCadenceMs
        val sec = input.screenOnSec.toDouble()
        val angle = 2 * Math.PI * input.hour / 24
        val zs = z(input.appSwitches.toDouble(), METRIC_SWITCHES, input, spec)
        val zn = z(input.notifications.toDouble(), METRIC_NOTIFS, input, spec)
        val zc = if (cadence > 0) z(cadence.toDouble(), METRIC_CADENCE, input, spec) else 0.0 to false
        fun flag(b: Boolean) = (if (b) 1.0 else 0.0) to true
        val byName = mapOf(
            "z_app_switches" to zs,
            "z_notifications" to zn,
            "z_typing_cadence" to zc,
            "raw_switches" to (minOf(input.appSwitches.coerceAtLeast(0) / 15.0, 1.0) to true),
            "raw_notifs" to (minOf(input.notifications.coerceAtLeast(0) / 10.0, 1.0) to true),
            "typing_fast" to flag(cadence in 10..180),
            "typing_slow" to flag(cadence > 600),
            "screen_on_norm" to ((sec / 1800).coerceIn(0.0, 1.0) to true),
            "screen_long" to (((sec - 5400) / 3600).coerceIn(0.0, 1.0) to true),
            "hour_sin" to (sin(angle) to true),
            "hour_cos" to (cos(angle) to true),
            "cat_work" to flag(isWork(input, spec)),
            "cat_social" to flag(input.domainCategory in spec.socialCategories),
            "cat_media" to flag(input.domainCategory in spec.mediaCategories)
        )
        val pairs = spec.features.map { byName.getValue(it) }
        return FeatureVector(DoubleArray(pairs.size) { pairs[it].first }, BooleanArray(pairs.size) { pairs[it].second })
    }

    data class MlpForwardResult(
        val h1: DoubleArray,
        val h2: DoubleArray,
        val p: Double
    )

    fun forwardMlp(x: DoubleArray, adapter: DoubleArray, bias: Double, spec: ModelSpec): MlpForwardResult {
        val m = spec.mlp ?: throw IllegalStateException("MlpSpec missing")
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

        // Rank-r LoRA projection u1 = A1 @ x
        val u1 = DoubleArray(r) { k ->
            var s = 0.0
            val row = offA1 + k * dIn
            for (j in 0 until dIn) s += adapter[row + j] * x[j]
            s
        }
        val h1 = DoubleArray(h1Dim) { i ->
            var sum = m.baseB1[i]
            val wRow = i * dIn
            for (j in 0 until dIn) sum += m.baseW1[wRow + j] * x[j]
            val bRow = offB1 + i * r
            var lora = 0.0
            for (k in 0 until r) lora += adapter[bRow + k] * u1[k]
            tanh(sum + scale * lora)
        }

        // Rank-r LoRA projection u2 = A2 @ h1
        val u2 = DoubleArray(r) { k ->
            var s = 0.0
            val row = offA2 + k * h1Dim
            for (j in 0 until h1Dim) s += adapter[row + j] * h1[j]
            s
        }
        val h2 = DoubleArray(h2Dim) { i ->
            var sum = m.baseB2[i]
            val wRow = i * h1Dim
            for (j in 0 until h1Dim) sum += m.baseW2[wRow + j] * h1[j]
            val bRow = offB2 + i * r
            var lora = 0.0
            for (k in 0 until r) lora += adapter[bRow + k] * u2[k]
            tanh(sum + scale * lora)
        }

        var z = m.baseB3 + bias
        for (i in 0 until h2Dim) z += (m.baseW3[i] + adapter[offDw3 + i]) * h2[i]
        val p = 1.0 / (1.0 + exp(-z.coerceIn(-60.0, 60.0)))
        return MlpForwardResult(h1, h2, p)
    }

    fun predictP(x: DoubleArray, w: DoubleArray, b: Double, spec: ModelSpec? = null): Double {
        if (spec?.mlp != null && w.size == spec.adapterSize) {
            return forwardMlp(x, w, b, spec).p
        }
        var zv = b
        for (i in x.indices) zv += w[i] * x[i]
        return 1.0 / (1.0 + exp(-zv.coerceIn(-60.0, 60.0)))
    }

    fun bandFor(score: Int, spec: ModelSpec): String = when {
        score >= spec.bandCritical -> "CRITICAL"
        score >= spec.bandFocusShield -> "FOCUS_SHIELD"
        score >= spec.bandElevated -> "ELEVATED"
        else -> "STABLE"
    }

    fun confidence(p: Double, present: BooleanArray, minSamples: Long, spec: ModelSpec): Pair<Int, Boolean> {
        val d = minOf(1.0, minSamples / spec.fullDataSamples)
        val coverage = present.count { it }.toDouble() / present.size
        val m = abs(2 * p - 1)
        return roundHalfUp(100 * d * coverage * (0.5 + 0.5 * m)) to (minSamples < spec.learningBelowSamples)
    }

    fun minSamples(input: FeatureInput): Long =
        listOf(METRIC_SWITCHES, METRIC_NOTIFS, METRIC_CADENCE).minOf { input.baselines[it]?.count ?: 0L }

    fun assess(
        input: FeatureInput,
        spec: ModelSpec,
        weights: DoubleArray = spec.defaultWeights,
        bias: Double = spec.defaultBias
    ): Assessment {
        val fv = extract(input, spec)
        val flow = flowFires(input, spec)
        val p = predictP(fv.values, weights, bias, spec)
        var score = roundHalfUp(100 * p).coerceIn(0, 100)
        if (flow) score = minOf(score * spec.flowMultiplier, spec.flowCap).toInt()
        val status = when {
            flow && input.appSwitches > spec.flowStatusMinSwitches -> "FLOW_STATE"
            score >= spec.bandCritical -> "CRITICAL_OVERLOAD"
            score >= spec.bandElevated -> "ELEVATED_STRESS"
            else -> "STABLE"
        }
        val n = minSamples(input)
        val (conf, learning) = confidence(p, fv.present, n, spec)
        return Assessment(p, score, bandFor(score, spec), status, flow, conf, learning, n, fv)
    }
}
