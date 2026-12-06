package com.friday.node.ml

import org.json.JSONArray
import org.json.JSONObject

/** Frozen pre-trained base MLP parameters plus rank-r LoRA hyperparameters. */
data class MlpSpec(
    val inputDim: Int,
    val hidden1: Int,
    val hidden2: Int,
    val loraRank: Int,
    val loraAlpha: Double,
    val baseW1: DoubleArray,
    val baseB1: DoubleArray,
    val baseW2: DoubleArray,
    val baseB2: DoubleArray,
    val baseW3: DoubleArray,
    val baseB3: Double
) {
    val loraScale: Double get() = loraAlpha / loraRank
    val adapterSize: Int get() = (loraRank * inputDim + hidden1 * loraRank) + (loraRank * hidden1 + hidden2 * loraRank) + hidden2
}

/** Parsed src/shared/friday_model_spec.json — the single source of truth shared with the Python hub. */
data class ModelSpec(
    val specVersion: Int,
    val features: List<String>,
    val zClip: Double,
    val baselineMinSamples: Long,
    val bandElevated: Int,
    val bandFocusShield: Int,
    val bandCritical: Int,
    val flowMultiplier: Double,
    val flowCap: Double,
    val flowMaxNotifications: Int,
    val flowStatusMinSwitches: Int,
    val workCategories: List<String>,
    val workAppSubstrings: List<String>,
    val socialCategories: List<String>,
    val mediaCategories: List<String>,
    val fullDataSamples: Double,
    val learningBelowSamples: Long,
    val lr: Double,
    val l2: Double,
    val clip: Double,
    val minAcceptSamples: Int,
    val labelIntervalMin: Int,
    val defaultWeights: DoubleArray,
    val defaultBias: Double,
    val mlp: MlpSpec? = null
) {
    val adapterSize: Int get() = mlp?.adapterSize ?: features.size

    companion object {
        const val ASSET = "friday_model_spec.json"

        @Volatile private var cached: ModelSpec? = null

        /** Bundled spec, loaded from the classpath (works in the app and in JVM unit tests). */
        fun default(): ModelSpec = cached ?: synchronized(this) {
            cached ?: fromJson(
                ModelSpec::class.java.classLoader!!.getResourceAsStream(ASSET).bufferedReader().use { it.readText() }
            ).also { cached = it }
        }

        fun fromJson(json: String): ModelSpec {
            val o = JSONObject(json)
            val bands = o.getJSONObject("bands")
            val flow = o.getJSONObject("flow")
            val cats = o.getJSONObject("categories")
            val conf = o.getJSONObject("confidence")
            val tr = o.getJSONObject("training")
            val defaults = o.getJSONObject("defaults")
            fun strings(a: JSONArray) = List(a.length()) { a.getString(it) }
            fun doubles(a: JSONArray) = DoubleArray(a.length()) { a.getDouble(it) }
            val w = defaults.getJSONArray("weights")
            val mlpObj = o.optJSONObject("mlp")
            val mlp = mlpObj?.let { m ->
                val hd = m.getJSONArray("hidden_dims")
                val inputDim = m.getInt("input_dim")
                val h1 = hd.getInt(0)
                val h2 = hd.getInt(1)
                val rank = m.getInt("lora_rank")
                require(inputDim > 0 && h1 > 0 && h2 > 0 && rank > 0) { "Invalid MLP/LoRA dimensions" }
                MlpSpec(
                    inputDim = inputDim,
                    hidden1 = h1,
                    hidden2 = h2,
                    loraRank = rank,
                    loraAlpha = m.getDouble("lora_alpha"),
                    baseW1 = doubles(m.getJSONArray("base_w1")).also { require(it.size == h1 * inputDim) },
                    baseB1 = doubles(m.getJSONArray("base_b1")).also { require(it.size == h1) },
                    baseW2 = doubles(m.getJSONArray("base_w2")).also { require(it.size == h2 * h1) },
                    baseB2 = doubles(m.getJSONArray("base_b2")).also { require(it.size == h2) },
                    baseW3 = doubles(m.getJSONArray("base_w3")).also { require(it.size == h2) },
                    baseB3 = m.getDouble("base_b3")
                )
            }
            return ModelSpec(
                specVersion = o.getInt("spec_version"),
                features = strings(o.getJSONArray("features")),
                zClip = o.getDouble("z_clip"),
                baselineMinSamples = o.getLong("baseline_min_samples"),
                bandElevated = bands.getInt("elevated"),
                bandFocusShield = bands.getInt("focus_shield"),
                bandCritical = bands.getInt("critical"),
                flowMultiplier = flow.getDouble("multiplier"),
                flowCap = flow.getDouble("cap"),
                flowMaxNotifications = flow.getInt("max_notifications"),
                flowStatusMinSwitches = flow.getInt("status_min_switches"),
                workCategories = strings(flow.getJSONArray("work_categories")),
                workAppSubstrings = strings(flow.getJSONArray("work_app_substrings")),
                socialCategories = strings(cats.getJSONArray("social")),
                mediaCategories = strings(cats.getJSONArray("media")),
                fullDataSamples = conf.getDouble("full_data_samples"),
                learningBelowSamples = conf.getLong("learning_below_samples"),
                lr = tr.getDouble("lr"),
                l2 = tr.getDouble("l2"),
                clip = tr.getDouble("clip"),
                minAcceptSamples = tr.getInt("min_accept_samples"),
                labelIntervalMin = tr.getInt("label_interval_min"),
                defaultWeights = doubles(w),
                defaultBias = defaults.getDouble("bias"),
                mlp = mlp
            )
        }
    }
}

data class Baseline(val mean: Double, val std: Double, val count: Long)

data class FeatureInput(
    val appSwitches: Int,
    val notifications: Int,
    val typingCadenceMs: Long,
    val screenOnSec: Int,
    val hour: Int,
    val focusedApp: String?,
    val domainCategory: String?,
    val baselines: Map<String, Baseline>
)

class FeatureVector(val values: DoubleArray, val present: BooleanArray)

data class Assessment(
    val p: Double,
    val score: Int,
    val band: String,
    val status: String,
    val flow: Boolean,
    val confidence: Int,
    val learning: Boolean,
    val minSamples: Long,
    val features: FeatureVector
)
