package com.friday.node.data.remote

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.os.BatteryManager
import android.provider.Settings
import android.util.Log
import com.friday.node.utils.BatteryOptimizer
import com.friday.node.utils.LocalFallbackEngine
import com.friday.node.ml.StressBands
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Aggregates individual sensor events into the unified ContextObject
 * schema expected by the FRIDAY backend orchestrator.
 *
 * Backend expects:
 * {
 *   "metadata": { "timestamp", "device_id", "session_id", "message_id" },
 *   "user_state": { "stress_score", "emotion_label" },
 *   "sensor_data": { "battery_level", "location", "app_switches",
 *                     "notification_count", "typing_cadence", "screen_on_time",
 *                     "active_media" },
 *   "active_task": { ... } (optional)
 * }
 */
class ContextObjectBuilder(private val context: Context) {

    private val TAG = "FRIDAY_ContextBuilder"

    // Accumulating counters (reset after each snapshot push)
    @Volatile var appSwitchCount: Int = 0
        private set
    @Volatile var notificationCount: Int = 0
        private set
    @Volatile var totalTypingDelayMs: Long = 0
        private set
    @Volatile var typingEventCount: Int = 0
        private set
    @Volatile var lastFocusedPackage: String = "unknown"
        private set
    @Volatile var lastLocation: String = "home"
        private set
    @Volatile var sessionStartTimeMs: Long = System.currentTimeMillis()
        private set
    @Volatile private var screenOnAccumulatedMs: Long = 0L
    @Volatile private var lastScreenOnStartMs: Long = System.currentTimeMillis()
    @Volatile private var isScreenCurrentlyOn: Boolean = true

    @Synchronized
    fun onScreenStateChanged(screenOn: Boolean) {
        val now = System.currentTimeMillis()
        if (screenOn && !isScreenCurrentlyOn) {
            isScreenCurrentlyOn = true
            lastScreenOnStartMs = now
        } else if (!screenOn && isScreenCurrentlyOn) {
            screenOnAccumulatedMs += (now - lastScreenOnStartMs).coerceAtLeast(0L)
            isScreenCurrentlyOn = false
        }
    }

    private fun getScreenOnTimeSeconds(now: Long): Int {
        val activeMs = if (isScreenCurrentlyOn) (now - lastScreenOnStartMs).coerceAtLeast(0L) else 0L
        return ((screenOnAccumulatedMs + activeMs) / 1000L).toInt()
    }

    // Session identifier persists across context snapshots
    val sessionId: String = "android_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
    val deviceId: String by lazy {
        try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "android_node"
        } catch (e: Exception) {
            "android_node"
        }
    }

    // ────────────────────────────────────────────────────────────────
    // Event ingestion methods (called by services via broadcast)
    // ────────────────────────────────────────────────────────────────

    @Volatile private var lastBurnoutScore: Int? = null
    @Volatile private var lastBurnoutTimestampMs: Long = 0L

    fun setBurnoutScore(scorePct: Int, timestampMs: Long = System.currentTimeMillis()) {
        lastBurnoutScore = scorePct.coerceIn(0, 100)
        lastBurnoutTimestampMs = timestampMs
    }

    fun clearBurnoutScore() {
        lastBurnoutScore = null
        lastBurnoutTimestampMs = 0L
    }

    @Synchronized
    fun recordAppSwitch(packageName: String) {
        appSwitchCount++
        lastFocusedPackage = packageName
    }

    @Synchronized
    fun recordNotification() {
        notificationCount++
    }

    @Synchronized
    fun recordTypingCadence(averageDelayMs: Long) {
        totalTypingDelayMs += averageDelayMs
        typingEventCount++
    }

    fun setLocation(location: String) {
        lastLocation = location
    }

    // ────────────────────────────────────────────────────────────────
    // System-level UsageStatsManager queries
    // ────────────────────────────────────────────────────────────────

    private fun getAppSwitchesFromUsageStats(intervalMs: Long): Int {
        val usageStatsManager = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return 0
        val endTime = System.currentTimeMillis()
        val startTime = endTime - intervalMs

        return try {
            val events = usageStatsManager.queryEvents(startTime, endTime)
            var switches = 0
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                    event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                    switches++
                }
            }
            switches
        } catch (e: SecurityException) {
            Log.d(TAG, "UsageStats permission not granted; falling back to accessibility counter.")
            0
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query usage events: ${e.message}")
            0
        }
    }

    private fun getForegroundAppFromUsageStats(): String {
        val usageStatsManager = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return "unknown"
        val endTime = System.currentTimeMillis()
        val startTime = endTime - 60_000 // Look back 1 minute

        return try {
            val events = usageStatsManager.queryEvents(startTime, endTime)
            var lastPkg = "unknown"
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                    event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                    lastPkg = event.packageName ?: "unknown"
                }
            }
            lastPkg
        } catch (e: SecurityException) {
            "unknown"
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query foreground app event: ${e.message}")
            "unknown"
        }
    }

    private fun getAppSwitches(): Int {
        val windowMs = when (BatteryOptimizer.getCurrentMode()) {
            BatteryOptimizer.RuntimeMode.GHOST -> 120_000L
            BatteryOptimizer.RuntimeMode.AWARE -> 60_000L
            BatteryOptimizer.RuntimeMode.ACTIVE -> 30_000L
        }
        val usageSwitches = getAppSwitchesFromUsageStats(windowMs)
        return if (usageSwitches > 0) usageSwitches else appSwitchCount
    }

    private fun getFocusedApp(): String {
        val foregroundApp = getForegroundAppFromUsageStats()
        return if (foregroundApp != "unknown") foregroundApp else lastFocusedPackage
    }

    // ────────────────────────────────────────────────────────────────
    // Build the full ContextObject JSON
    // ────────────────────────────────────────────────────────────────

    /** Result behind the most recent context object; the service turns it into a training sample. */
    @Volatile var lastResult: com.friday.node.utils.OfflineEvaluationResult? = null
        private set

    @Synchronized
    fun buildContextObject(recordBaseline: Boolean = false): JSONObject {
        val now = System.currentTimeMillis()
        val isoTimestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(now))

        val currentSwitches = getAppSwitches()
        val currentFocusedApp = getFocusedApp()
        val averageCadenceMs = if (typingEventCount > 0) totalTypingDelayMs / typingEventCount else 0L
        val screenOnTimeSeconds = getScreenOnTimeSeconds(now)

        val domainCategory = activePage?.optString("category")
        val offlineResult = LocalFallbackEngine.evaluateOfflineContext(
            appSwitchesCount = currentSwitches,
            averageTypingCadenceMs = averageCadenceMs,
            notificationsPerMin = notificationCount,
            screenOnTimeSec = screenOnTimeSeconds,
            focusedApp = currentFocusedApp,
            domainCategory = domainCategory,
            context = context,
            recordBaseline = recordBaseline
        )

        lastResult = offlineResult
        val batteryLevel = getBatteryLevel()

        val emotionLabel = when {
            offlineResult.cognitiveLoadStatus == "FLOW_STATE" -> "flow"
            offlineResult.stressScore >= StressBands.CRITICAL -> "stressed"
            offlineResult.stressScore >= StressBands.ELEVATED -> "focused"
            offlineResult.stressScore >= 30 -> "calm"
            else -> "relaxed"
        }

        val contextObject = JSONObject().apply {
            put("metadata", JSONObject().apply {
                put("timestamp", isoTimestamp)
                put("device_id", deviceId)
                put("session_id", sessionId)
                put("message_id", "msg_${now}_${UUID.randomUUID().toString().take(6)}")
            })

            put("user_state", JSONObject().apply {
                put("stress_score", offlineResult.stressScore)
                put("cognitive_load_status", offlineResult.cognitiveLoadStatus)
                put("confidence", offlineResult.confidence)
                put("stress_band", offlineResult.band)
                put("score_source", "device")
                put("emotion_label", emotionLabel)
                val burnout = lastBurnoutScore
                if (burnout != null && (now - lastBurnoutTimestampMs) <= 30 * 60_000L) {
                    put("burnout_score", burnout)
                }
            })

            put("sensor_data", JSONObject().apply {
                put("battery_level", batteryLevel)
                put("location", lastLocation)
                put("app_switches", currentSwitches)
                put("notification_count", notificationCount)
                put("typing_cadence", averageCadenceMs)
                put("screen_on_time", screenOnTimeSeconds)
                put("focused_app", currentFocusedApp)
                activeMedia?.let { put("active_media", it) }
                activePage?.let { put("active_page", it) }
            })
        }

        Log.d(TAG, "Built ContextObject: stress=${offlineResult.stressScore}, " +
                "app_switches=$currentSwitches, notifs=$notificationCount, battery=$batteryLevel")

        return contextObject
    }

    /**
     * Build and reset counters for a fresh snapshot interval, recording this window to the baseline.
     */
    @Synchronized
    fun buildAndReset(recordBaseline: Boolean = true): JSONObject {
        val ctx = buildContextObject(recordBaseline = recordBaseline)
        appSwitchCount = 0
        notificationCount = 0
        totalTypingDelayMs = 0
        typingEventCount = 0
        return ctx
    }

    // ────────────────────────────────────────────────────────────────
    // Helpers
    // ────────────────────────────────────────────────────────────────

    private fun getBatteryLevel(): Int {
        return try {
            val batteryStatus: Intent? = context.registerReceiver(
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) ((level.toFloat() / scale) * 100).toInt() else 100
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read battery level: ${e.message}")
            100
        }
    }

    companion object {
        @Volatile var activeMedia: JSONObject? = null
        @Volatile var activePage: JSONObject? = null
    }
}
