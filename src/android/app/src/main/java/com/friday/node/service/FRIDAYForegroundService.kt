package com.friday.node.service

import com.friday.node.ml.StressBands
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import android.widget.RemoteViews
import android.graphics.Color
import android.util.TypedValue
import com.friday.node.R
import com.friday.node.utils.LocalFallbackEngine
import com.friday.node.data.remote.ContextObjectBuilder
import com.friday.node.data.remote.WebSocketManager
import com.friday.node.utils.BatteryOptimizer
import com.friday.node.utils.DiscoveryManager
import com.friday.node.utils.HealthKitManager
import com.friday.node.config.OnboardingConfigManager
import kotlinx.coroutines.*
import org.json.JSONObject

class FRIDAYForegroundService : Service() {

    private val TAG = "FRIDAY_ForegroundService"
    private val CHANNEL_ID = "FRIDAY_CORE_TELEMETRY"
    private val TRACKER_NOTIFICATION_ID = 4004
    private val DIGEST_NOTIFICATION_ID = 5005

    private lateinit var discoveryManager: DiscoveryManager
    private var contextBuilder: ContextObjectBuilder? = null
    private var contextPushJob: Job? = null
    private var burnoutEvalJob: Job? = null
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val notifStateLock = Any()

    // Rolling window of the last 9 stress score evaluations (guarded by notifStateLock)
    private val stressHistory = mutableListOf<Int>()

    // Cached last notification package only (no notification text on lock screen)
    private var lastInterceptedPkg: String? = null

    @Volatile private var lastNotificationUpdateTime = 0L
    @Volatile private var lastReportedStressCategory = ""
    @Volatile private var lastBurnoutInferMs = 0L
    @Volatile
    private var isServiceStarted = false
    @Volatile
    private var lastDiscoveryRestartMs = 0L
    private val powerManager by lazy {
        getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
    }

    private fun isScreenInteractive(): Boolean = powerManager?.isInteractive != false

    private val sensorFeedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val builder = contextBuilder ?: return
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    builder.onScreenStateChanged(true)
                    WebSocketManager.getInstance().reconnectIfNeeded()
                }
                Intent.ACTION_SCREEN_OFF -> {
                    builder.onScreenStateChanged(false)
                    discoveryManager.stopSearching()
                }
                "com.friday.node.APP_SWITCH_DETECTED" -> {
                    val pkg = intent.getStringExtra("package_name") ?: "unknown"
                    builder.recordAppSwitch(pkg)
                    updateNotificationLayout()
                }
                "com.friday.node.TYPING_CADENCE_DETECTED" -> {
                    val delay = intent.getLongExtra("average_delay_ms", 0L)
                    builder.recordTypingCadence(delay)
                    updateNotificationLayout()
                }
                "com.friday.node.NOTIFICATION_INTERCEPTED" -> {
                    builder.recordNotification()
                    val pkg = intent.getStringExtra("package_name")
                    val title = intent.getStringExtra("title") ?: ""
                    val content = intent.getStringExtra("content") ?: ""
                    val suppressed = intent.getBooleanExtra("is_suppressed", false)
                    if (pkg != null) {
                        lastInterceptedPkg = pkg
                    }
                    updateNotificationLayout()
                    if (!suppressed && BatteryOptimizer.getCurrentMode() != BatteryOptimizer.RuntimeMode.GHOST) {
                        scheduleBurnoutEvaluation(pkg ?: "Phone", "$title. $content".trim())
                    }
                }
                "com.friday.node.LIVE_NOTIF_SIGNAL" -> {
                    val pkg = intent.getStringExtra("EXTRA_PACKAGE_ID") ?: ""
                    val category = intent.getStringExtra("EXTRA_CATEGORY") ?: "general"
                    val ts = intent.getDoubleExtra("EXTRA_TIMESTAMP", 0.0)
                    lastInterceptedPkg = pkg
                    transmitLiveTelemetryFrame(pkg, category, ts)
                }
                "com.friday.node.PROCESS_INACTIVITY_BATCH" -> {
                    val batchSize = intent.getIntExtra("EXTRA_BATCH_SIZE", 0)
                    val summaryText = intent.getStringExtra("EXTRA_BATCH_SUMMARY_TEXT") ?: ""
                    val text = if (summaryText.isNotBlank()) {
                        "While you were away, you missed $batchSize updates: $summaryText."
                    } else {
                        "You missed $batchSize notifications while away."
                    }
                    triggerSystemDigestAlert(text)
                }
                "com.friday.node.BATTERY_MODE_CHANGED" -> {
                    startContextPushLoop()
                    updateNotificationLayout(force = true)
                    if (isScreenInteractive()) {
                        WebSocketManager.getInstance().reconnectIfNeeded()
                    }
                }
                "com.friday.node.CONNECTION_STATE_CHANGED" -> {
                    val isConnected = intent.getBooleanExtra("is_connected", false)
                    val now = System.currentTimeMillis()
                    if (!isConnected &&
                        isScreenInteractive() &&
                        BatteryOptimizer.getCurrentMode() != BatteryOptimizer.RuntimeMode.GHOST &&
                        (now - lastDiscoveryRestartMs >= 120_000L)
                    ) {
                        lastDiscoveryRestartMs = now
                        discoveryManager.startSearching()
                    }
                }
                "com.friday.node.TRIGGER_CONTEXT_PUSH" -> {
                    triggerImmediatePush()
                }
            }
        }
    }

    private fun scheduleBurnoutEvaluation(packageName: String, localText: String) {
        if (localText.isBlank() || !isScreenInteractive()) return
        val now = System.currentTimeMillis()
        val cooldownMs = when (BatteryOptimizer.getCurrentMode()) {
            BatteryOptimizer.RuntimeMode.GHOST -> return
            BatteryOptimizer.RuntimeMode.AWARE -> 30_000L
            BatteryOptimizer.RuntimeMode.ACTIVE -> 15_000L
        }
        val builder = contextBuilder ?: return
        val appSwitches = builder.appSwitchCount
        val notifCount = builder.notificationCount
        val typingDelay = if (builder.typingEventCount > 0) builder.totalTypingDelayMs / builder.typingEventCount else 0L
        val prompt = com.friday.node.ml.BurnoutLoraEngine.formatTelemetryPrompt(
            appName = packageName.substringAfterLast('.').ifBlank { "Phone" },
            hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY),
            sessionMinutes = ((now - serviceStartMs) / 60_000L).toInt().coerceAtLeast(1),
            notificationsCount = notifCount,
            typingCadenceMs = typingDelay,
            text = localText
        )

        burnoutEvalJob?.cancel()
        burnoutEvalJob = serviceScope.launch {
            val elapsed = System.currentTimeMillis() - lastBurnoutInferMs
            if (elapsed < cooldownMs) {
                delay(cooldownMs - elapsed)
            }
            if (BatteryOptimizer.getCurrentMode() == BatteryOptimizer.RuntimeMode.GHOST || !isScreenInteractive()) return@launch
            lastBurnoutInferMs = System.currentTimeMillis()
            val pred = com.friday.node.ml.BurnoutLoraEngine.predictBurnout(this@FRIDAYForegroundService, prompt)
                ?: return@launch
            builder.setBurnoutScore(pred.scorePct, lastBurnoutInferMs)
            sendBroadcast(Intent("com.friday.node.BURNOUT_UPDATED").apply {
                setPackage(this@FRIDAYForegroundService.packageName)
                putExtra("burnout_score", pred.scorePct)
                putExtra("burnout_source", pred.source)
            })
        }
    }

    @Volatile private var serviceStartMs = System.currentTimeMillis()

    private fun updateNotificationLayout(force: Boolean = false) {
        if (!force && !isScreenInteractive()) return
        val now = System.currentTimeMillis()
        val currentMode = BatteryOptimizer.getCurrentMode()
        val minIntervalMs = when (currentMode) {
            BatteryOptimizer.RuntimeMode.GHOST -> 60_000L
            BatteryOptimizer.RuntimeMode.AWARE -> 45_000L
            BatteryOptimizer.RuntimeMode.ACTIVE -> 25_000L
        }
        if (!force && (now - lastNotificationUpdateTime < minIntervalMs)) {
            return
        }

        val builder = contextBuilder
        val appSwitches = builder?.appSwitchCount ?: 0
        val typingDelay = if ((builder?.typingEventCount ?: 0) > 0) {
            (builder?.totalTypingDelayMs ?: 0L) / (builder?.typingEventCount ?: 1)
        } else 0L
        val notifications = builder?.notificationCount ?: 0

        serviceScope.launch {
            val result = LocalFallbackEngine.evaluateOfflineContext(
                appSwitchesCount = appSwitches,
                averageTypingCadenceMs = typingDelay,
                notificationsPerMin = notifications,
                context = this@FRIDAYForegroundService,
                recordBaseline = false
            )
            val currentCategory = result.cognitiveLoadStatus
            val shouldNotify = synchronized(notifStateLock) {
                val categoryShifted = (currentCategory != lastReportedStressCategory)
                val tsNow = System.currentTimeMillis()
                if (!force && !categoryShifted && (tsNow - lastNotificationUpdateTime < minIntervalMs)) {
                    false
                } else {
                    lastNotificationUpdateTime = tsNow
                    lastReportedStressCategory = currentCategory
                    true
                }
            }
            if (!shouldNotify) return@launch

            val notif = buildCustomStressNotification(result, appSwitches, typingDelay, notifications)
            withContext(Dispatchers.Main) {
                val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                manager.notify(TRACKER_NOTIFICATION_ID, notif)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        WebSocketManager.getInstance().init(this)
        createNotificationChannel()

        // Initialize the ContextObject builder
        contextBuilder = ContextObjectBuilder(this)

        discoveryManager = DiscoveryManager(this) { wsUrl ->
            Log.i(TAG, "Target Compute Hub found! Connecting to $wsUrl")

            // Stop scanning once found to save battery
            discoveryManager.stopSearching()

            // Initialize the WebSocket connection via Singleton
            WebSocketManager.getInstance().connect(wsUrl)
        }

        // Register receiver to listen for sensor events from Accessibility and Notification services
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction("com.friday.node.APP_SWITCH_DETECTED")
            addAction("com.friday.node.TYPING_CADENCE_DETECTED")
            addAction("com.friday.node.NOTIFICATION_INTERCEPTED")
            addAction("com.friday.node.LIVE_NOTIF_SIGNAL")
            addAction("com.friday.node.PROCESS_INACTIVITY_BATCH")
            addAction("com.friday.node.BATTERY_MODE_CHANGED")
            addAction("com.friday.node.CONNECTION_STATE_CHANGED")
            addAction("com.friday.node.TRIGGER_CONTEXT_PUSH")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(sensorFeedReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(sensorFeedReceiver, filter)
        }

        // Register dynamic battery listener and evaluate hardware state
        BatteryOptimizer.registerBatteryListener(this)
        BatteryOptimizer.evaluateSystemState(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val fromOnboarding = intent?.getBooleanExtra("from_onboarding", false) ?: false
        if (fromOnboarding) {
            Log.i(TAG, "Sensing Node started from onboarding completion. Loading active configuration.")
        }

        if (!isServiceStarted) {
            isServiceStarted = true
            val initialResult = LocalFallbackEngine.evaluateOfflineContext(0, 0L, 0, context = this, recordBaseline = false)
            val baseNotification = buildCustomStressNotification(initialResult, 0, 0L, 0)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(TRACKER_NOTIFICATION_ID, baseNotification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(TRACKER_NOTIFICATION_ID, baseNotification)
            }
            updateNotificationLayout(force = true)

            Log.i(TAG, "Starting automatic network discovery for FRIDAY Compute Hub...")
            lastDiscoveryRestartMs = System.currentTimeMillis()
            discoveryManager.startSearching()

            val healthManager = HealthKitManager(this, serviceScope)
            val configManager = OnboardingConfigManager(this)
            if (configManager.isModuleEnabled("Location & Environment")) {
                healthManager.sampleBiometricBaseline()
            }

            startContextPushLoop()
        }

        return START_STICKY
    }

    private fun transmitLiveTelemetryFrame(pkg: String, category: String, ts: Double) {
        val payload = JSONObject().apply {
            put("type", "LIVE_TRACKER_SIGNAL")
            put("package_id", pkg)
            put("category", category)
            put("timestamp", ts)
        }
        WebSocketManager.getInstance().sendEvent(payload.toString())
    }

    private fun triggerSystemDigestAlert(summaryText: String) {
        if (!com.friday.node.utils.CrisisDetector.hasNotificationPermission(this)) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val alert = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("FRIDAY Away Digest")
            .setContentText(summaryText)
            .setSmallIcon(android.R.drawable.ic_lock_idle_low_battery)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summaryText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .build()
        manager.notify(DIGEST_NOTIFICATION_ID, alert)
    }

    private fun buildCustomStressNotification(
        result: com.friday.node.utils.OfflineEvaluationResult,
        appSwitches: Int,
        typingDelay: Long,
        notifications: Int
    ): Notification {
        val stressScore = result.stressScore
        val statusString = when (result.cognitiveLoadStatus) {
            "CRITICAL_OVERLOAD" -> "Overload"
            "ELEVATED_STRESS" -> "Elevated"
            else -> "Stable"
        }

        val displayHistory = ArrayList<Int>()
        synchronized(notifStateLock) {
            stressHistory.add(stressScore)
            if (stressHistory.size > 9) {
                stressHistory.removeAt(0)
            }
            val padCount = 9 - stressHistory.size
            for (i in 0 until padCount) {
                displayHistory.add(20 + i * 5)
            }
            displayHistory.addAll(stressHistory)
        }

        val recommendationText = result.empatheticRecommendation

        // Determine dynamic resources and colors depending on current stress level
        val pillBgRes: Int
        val pillTextColorHex: String
        val scoreColorHex: String

        when {
            stressScore >= StressBands.CRITICAL -> { // Critical Overload
                pillBgRes = R.drawable.pill_status_critical
                pillTextColorHex = "#721C24"
                scoreColorHex = "#EF4444"
            }
            stressScore >= StressBands.ELEVATED -> { // Elevated Stress
                pillBgRes = R.drawable.pill_status_elevated
                pillTextColorHex = "#856404"
                scoreColorHex = "#F59E0B"
            }
            else -> { // Stable / Calm
                pillBgRes = R.drawable.pill_status_stable
                pillTextColorHex = "#1E5A34"
                scoreColorHex = "#10B981"
            }
        }

        val dynamicTitle = when {
            stressScore >= StressBands.CRITICAL -> "FRIDAY: Overload Alert"
            stressScore >= StressBands.ELEVATED -> "FRIDAY: Elevated Stress"
            appSwitches > 12 -> "FRIDAY: High Switching"
            typingDelay > 2000L -> "FRIDAY: Typing Delay"
            notifications > 8 -> "FRIDAY: High Notification Load"
            else -> "FRIDAY: Optimal Flow"
        }

        val remoteViewsCollapsed = RemoteViews(packageName, R.layout.custom_stress_notification_collapsed).apply {
            setTextViewText(R.id.notif_title, dynamicTitle)
            setTextViewText(R.id.notif_score, "$stressScore/100")
            setTextViewText(R.id.notif_status_pill, statusString)
            setInt(R.id.notif_status_pill, "setBackgroundResource", pillBgRes)
            setTextColor(R.id.notif_status_pill, Color.parseColor(pillTextColorHex))
            setTextColor(R.id.notif_score, Color.parseColor(scoreColorHex))
            setInt(R.id.notif_icon_bg, "setColorFilter", Color.parseColor(scoreColorHex))
        }

        val remoteViewsExpanded = RemoteViews(packageName, R.layout.custom_stress_notification).apply {
            setTextViewText(R.id.notif_title, dynamicTitle)
            setTextViewText(R.id.notif_score, stressScore.toString())
            setTextViewText(R.id.notif_status_pill, statusString)
            setInt(R.id.notif_status_pill, "setBackgroundResource", pillBgRes)
            setTextColor(R.id.notif_status_pill, Color.parseColor(pillTextColorHex))
            setTextColor(R.id.notif_score, Color.parseColor(scoreColorHex))
            setInt(R.id.notif_icon_bg, "setColorFilter", Color.parseColor(scoreColorHex))
            setTextViewText(R.id.notif_description, recommendationText)

            // Trend bars built from snapshot taken under notifStateLock above
            val barIds = arrayOf(
                R.id.notif_bar_1, R.id.notif_bar_2, R.id.notif_bar_3,
                R.id.notif_bar_4, R.id.notif_bar_5, R.id.notif_bar_6,
                R.id.notif_bar_7, R.id.notif_bar_8, R.id.notif_bar_9
            )

            for (i in 0..8) {
                val histScore = displayHistory[i]
                val barId = barIds[i]

                // Proportional height (min 8dp, max 42dp)
                val heightDp = 8 + (histScore.toFloat() / 100f * 34f).toInt()

                // Capsule color matching stress level
                val barCapsuleRes = when {
                    histScore >= StressBands.CRITICAL -> R.drawable.capsule_red
                    histScore >= StressBands.ELEVATED -> R.drawable.capsule_orange
                    else -> R.drawable.capsule_green
                }

                setInt(barId, "setBackgroundResource", barCapsuleRes)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setViewLayoutHeight(barId, heightDp.toFloat(), TypedValue.COMPLEX_UNIT_DIP)
                }
            }
        }

        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, com.friday.node.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setCustomContentView(remoteViewsCollapsed)
            .setCustomBigContentView(remoteViewsExpanded)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setContentIntent(pendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
    }

    private fun startContextPushLoop() {
        contextPushJob?.cancel()
        contextPushJob = serviceScope.launch {
            Log.i(TAG, "Context push loop started (session: ${contextBuilder?.sessionId})")
            while (isActive) {
                val baseIntervalMs = when (BatteryOptimizer.getCurrentMode()) {
                    BatteryOptimizer.RuntimeMode.GHOST -> 120_000L // Ghost mode: push every 120s
                    BatteryOptimizer.RuntimeMode.AWARE -> 60_000L  // Aware mode: push every 60s
                    BatteryOptimizer.RuntimeMode.ACTIVE -> 30_000L // Active mode: push every 30s
                }
                val intervalMs = if (isScreenInteractive()) baseIntervalMs else maxOf(baseIntervalMs, 180_000L)

                delay(intervalMs)

                val builder = contextBuilder ?: continue
                val wsManager = WebSocketManager.getInstance()

                if (!wsManager.isConnected()) {
                    Log.d(TAG, "Hub not connected, context snapshot will be cached locally.")
                }

                try {
                    // Same lock as buildAndReset, so an overlapping immediate push cannot swap lastResult.
                    val (contextObject, result) = synchronized(builder) { builder.buildAndReset() to builder.lastResult }
                    recordMlSample(result)
                    sendBroadcast(Intent("com.friday.node.WINDOW_CLOSED").setPackage(packageName))
                    wsManager.sendEvent(contextObject.toString())
                    wsManager.syncMlSamples()
                    Log.d(TAG, "Context snapshot pushed to hub.")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to push context snapshot: ${e.message}")
                }
            }
        }
    }

    /** One training sample per closed window (spec: a window = one push interval). */
    private fun recordMlSample(result: com.friday.node.utils.OfflineEvaluationResult?) {
        val a = result?.assessment ?: return
        try {
            val repo = com.friday.node.data.local.RoomDatabase.getInstance(this).mlRepository
            val now = System.currentTimeMillis()
            repo.insertSample(com.friday.node.ml.MlSample(java.util.UUID.randomUUID().toString(), now,
                a.features.values, a.features.present, a.p, null, null, false))
            repo.prune(now)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to record ML sample: ${e.message}")
        }
    }

    private fun triggerImmediatePush() {
        val builder = contextBuilder ?: return
        val wsManager = WebSocketManager.getInstance()
        if (!wsManager.isConnected()) return
        serviceScope.launch {
            try {
                val (contextObject, result) = synchronized(builder) { builder.buildAndReset(recordBaseline = false) to builder.lastResult }
                recordMlSample(result) // the reset above closes this window
                sendBroadcast(Intent("com.friday.node.WINDOW_CLOSED").setPackage(packageName))
                wsManager.sendEvent(contextObject.toString())
                Log.d(TAG, "Immediate context snapshot pushed to hub.")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to push immediate context: ${e.message}")
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                CHANNEL_ID,
                "FRIDAY Intelligence",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(serviceChannel)
        }
    }

    override fun onDestroy() {
        isServiceStarted = false
        contextPushJob?.cancel()
        serviceScope.cancel()
        BatteryOptimizer.unregisterBatteryListener(this)
        if (::discoveryManager.isInitialized) {
            discoveryManager.destroy()
        }
        try {
            unregisterReceiver(sensorFeedReceiver)
        } catch (e: Exception) {
            Log.w(TAG, "Sensor receiver already unregistered: ${e.message}")
        }
        WebSocketManager.getInstance().disconnect()
        LocalFallbackEngine.releaseEngine()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
