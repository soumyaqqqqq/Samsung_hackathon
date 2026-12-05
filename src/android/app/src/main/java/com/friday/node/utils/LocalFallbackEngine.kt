package com.friday.node.utils

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.friday.node.ml.Assessment
import com.friday.node.ml.Baseline
import com.friday.node.ml.FeatureInput
import com.friday.node.ml.ModelSpec
import com.friday.node.ml.ModelStore
import com.friday.node.ml.StressModel
import org.json.JSONObject
import java.io.File
import java.util.Calendar

/**
 * Local Fallback Intelligence Engine.
 *
 * Scores with the shared on-device model (com.friday.node.ml, spec in src/shared) over
 * Welford personal-baseline z-scores, with the FLOW_STATE guardrail.
 *
 * Note: The legacy Phi-3 ONNX 77-word stub tokenizer and single-step inference
 * path were disabled because they could not produce valid generations.
 */
object LocalFallbackEngine {

    private const val TAG = "FRIDAY_FallbackEngine"
    private const val MODEL_FILENAME = "phi3_mini_int4.onnx"
    private const val DATA_FILENAME = "phi3_mini_int4.onnx.data"

    fun isModelDownloaded(context: Context): Boolean {
        val modelDir = File(context.filesDir, "models")
        val modelFile = File(modelDir, MODEL_FILENAME)
        val dataFile = File(modelDir, DATA_FILENAME)
        return (modelFile.exists() && modelFile.length() > 50_000L) &&
            (dataFile.exists() && dataFile.length() > 1_000_000L)
    }

    fun deleteModel(context: Context): Boolean {
        val modelDir = File(context.filesDir, "models")
        val modelFile = File(modelDir, MODEL_FILENAME)
        val dataFile = File(modelDir, DATA_FILENAME)
        var deleted = false
        if (modelFile.exists()) deleted = modelFile.delete() || deleted
        if (dataFile.exists()) deleted = dataFile.delete() || deleted
        Log.i(TAG, "Cleaned up legacy local model files.")
        return deleted
    }

    suspend fun processOfflineContext(
        contextPayload: JSONObject,
        context: Context? = null
    ): OfflineInferenceResult = withContext(Dispatchers.Default) {
        val sensorData = contextPayload.optJSONObject("sensor_data") ?: JSONObject()
        val focusedApp = sensorData.optString("focused_app", "Unknown")
        val appSwitches = sensorData.optInt("app_switches", 0)
        val typingCadence = sensorData.optLong("typing_cadence", 0L)
        val notificationCount = sensorData.optInt("notification_count", 0)
        val screenOnTimeSec = sensorData.optInt("screen_on_time", 0)

        val activePage = sensorData.optJSONObject("active_page")
        val activeMedia = sensorData.optJSONObject("active_media")
        val pageTitle = activePage?.optString("title", "") ?: ""
        val mediaTitle = activeMedia?.optString("title", "") ?: ""
        val domainCategory = activePage?.optString("category")

        val ruleResult = evaluateOfflineContext(
            appSwitchesCount = appSwitches,
            averageTypingCadenceMs = typingCadence,
            notificationsPerMin = notificationCount,
            screenOnTimeSec = screenOnTimeSec,
            focusedApp = focusedApp,
            domainCategory = domainCategory,
            context = context,
            recordBaseline = false
        )

        val enrichedMessage = buildString {
            append(ruleResult.empatheticRecommendation)
            if (pageTitle.isNotEmpty()) append(" You were reading: \"$pageTitle\".")
            if (mediaTitle.isNotEmpty()) append(" You were watching: \"$mediaTitle\".")
        }

        OfflineInferenceResult(
            message = enrichedMessage,
            agent = "LocalRuleBased",
            tier = "heuristic",
            stressScore = ruleResult.stressScore
        )
    }

    fun evaluateOfflineContext(
        appSwitchesCount: Int,
        averageTypingCadenceMs: Long,
        notificationsPerMin: Int,
        screenOnTimeSec: Int = 0,
        focusedApp: String? = null,
        domainCategory: String? = null,
        context: Context? = null,
        recordBaseline: Boolean = true
    ): OfflineEvaluationResult {
        val db = context?.let { com.friday.node.data.local.RoomDatabase.getInstance(it) }

        if (db != null && recordBaseline) {
            if (appSwitchesCount > 0) db.recordMetricSample("metric_app_switches", appSwitchesCount.toDouble())
            if (averageTypingCadenceMs in 10..3000) db.recordMetricSample("metric_typing_cadence", averageTypingCadenceMs.toDouble())
            if (notificationsPerMin > 0) db.recordMetricSample("metric_notifications", notificationsPerMin.toDouble())
        }

        val baselines = buildMap {
            for (metric in listOf(StressModel.METRIC_SWITCHES, StressModel.METRIC_NOTIFS, StressModel.METRIC_CADENCE)) {
                db?.getPersonalBaseline(metric)?.let { put(metric, Baseline(it.rollingMean, it.rollingStd, it.sampleCount)) }
            }
        }
        val input = FeatureInput(
            appSwitches = appSwitchesCount,
            notifications = notificationsPerMin,
            typingCadenceMs = averageTypingCadenceMs,
            screenOnSec = screenOnTimeSec,
            hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY),
            focusedApp = focusedApp,
            domainCategory = domainCategory,
            baselines = baselines
        )
        val spec = ModelSpec.default()
        val (weights, bias) = context?.let { ModelStore.get(it).activeWeights() } ?: (spec.defaultWeights to spec.defaultBias)
        val assessment = StressModel.assess(input, spec, weights, bias)
        val cognitiveLoadStatus = assessment.status

        val recommendation = when (cognitiveLoadStatus) {
            "FLOW_STATE" -> "Flow state detected. Task switching aligns with active development and research."
            "CRITICAL_OVERLOAD" -> "Activity levels exceed your personal baseline. We recommend a 20-minute notification shield."
            "ELEVATED_STRESS" -> "Cognitive load is rising above your baseline. Pacing your current task may help maintain focus."
            else -> "Context stable. Your workflow pacing is aligned with your personal baseline."
        }

        return OfflineEvaluationResult(
            stressScore = assessment.score,
            cognitiveLoadStatus = cognitiveLoadStatus,
            empatheticRecommendation = recommendation,
            band = assessment.band,
            confidence = assessment.confidence,
            learning = assessment.learning,
            assessment = assessment
        )
    }

    fun releaseEngine() {
        com.friday.node.ml.BurnoutLoraEngine.release()
    }
}

data class OfflineEvaluationResult(
    val stressScore: Int,
    val cognitiveLoadStatus: String,
    val empatheticRecommendation: String,
    val band: String = "STABLE",
    val confidence: Int = 0,
    val learning: Boolean = true,
    val assessment: Assessment? = null
)

data class OfflineInferenceResult(
    val message: String,
    val agent: String,
    val tier: String,
    val stressScore: Int?
)
