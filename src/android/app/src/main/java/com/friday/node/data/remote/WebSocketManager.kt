package com.friday.node.data.remote

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import com.friday.node.data.local.EventEntity
import com.friday.node.data.local.RoomDatabase
import com.friday.node.utils.CrisisDetector
import com.friday.node.utils.CryptoUtils
import com.friday.node.utils.LocalFallbackEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import android.provider.Settings
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

class WebSocketManager private constructor() {
    private val TAG = "FRIDAY_WebSocketManager"
    private val wsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flushMutex = Mutex()
    // One sync at a time, so a reset can never be overtaken by an older in-flight sync.
    private val syncMutex = Mutex()
    @Volatile private var flushedThisConnection = false
    private val client = OkHttpClient.Builder()
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var reconnectJob: Job? = null
    @Volatile
    private var reconnectAttempts = 0
    @Volatile
    private var isConnected = false
    @Volatile
    private var serverUrl: String? = null
    private var context: Context? = null
    @Volatile
    private var activeConnectionId: String? = null
    @Volatile
    private var lastOfflineCardTimeMs: Long = 0L

    var onConnectionStateChanged: ((Boolean) -> Unit)? = null

    companion object {
        private const val PREF_ML_RESET_PENDING = "ml_reset_pending"
        private const val OFFLINE_CARD_COOLDOWN_MS = 10 * 60 * 1000L

        @Volatile
        private var instance: WebSocketManager? = null

        fun getInstance(): WebSocketManager {
            return instance ?: synchronized(this) {
                instance ?: WebSocketManager().also { instance = it }
            }
        }
    }

    fun init(context: Context) {
        this.context = context.applicationContext
    }

    fun isConnected(): Boolean = isConnected

    fun getServerHttpUrl(): String? {
        val url = serverUrl ?: return null
        val cleanUrl = url.replace("ws://", "http://").replace("wss://", "https://")
        return when {
            cleanUrl.contains("/ws/android") -> cleanUrl.replace("/ws/android", "")
            cleanUrl.contains("/ws/laptop") -> cleanUrl.replace("/ws/laptop", "")
            else -> cleanUrl
        }
    }

    fun getVoiceWebSocketUrl(): String? {
        val url = serverUrl ?: return null
        return when {
            url.contains("/ws/android") -> url.replace("/ws/android", "/ws/voice")
            url.contains("/ws/laptop") -> url.replace("/ws/laptop", "/ws/voice")
            else -> if (url.endsWith("/")) "${url}ws/voice" else "$url/ws/voice"
        }
    }

    private fun isDeviceInteractiveAndAllowed(): Boolean {
        if (com.friday.node.utils.BatteryOptimizer.getCurrentMode() ==
            com.friday.node.utils.BatteryOptimizer.RuntimeMode.GHOST
        ) {
            return false
        }
        val pm = context?.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        return pm?.isInteractive != false
    }

    private fun attemptReconnection() {
        val url = serverUrl ?: return
        if (!isDeviceInteractiveAndAllowed()) {
            Log.d(TAG, "Deferring WebSocket reconnect while screen is off or in Ghost mode.")
            return
        }
        reconnectJob?.cancel()
        val backoffMs = minOf(120_000L, 5_000L shl reconnectAttempts.coerceAtMost(5))
        reconnectAttempts = (reconnectAttempts + 1).coerceAtMost(6)
        reconnectJob = wsScope.launch {
            delay(backoffMs)
            if (!isConnected && serverUrl == url && activeConnectionId == null && isDeviceInteractiveAndAllowed()) {
                Log.i(TAG, "Attempting automatic reconnection (attempt=$reconnectAttempts)...")
                connect(url)
            }
        }
    }

    fun reconnectIfNeeded() {
        val url = serverUrl ?: return
        if (isConnected || activeConnectionId != null) return
        if (!isDeviceInteractiveAndAllowed()) return
        reconnectAttempts = 0
        connect(url)
    }

    private fun broadcastConnChange(connected: Boolean) {
        val ctx = context ?: return
        onConnectionStateChanged?.invoke(connected)
        ctx.sendBroadcast(Intent("com.friday.node.CONNECTION_STATE_CHANGED").apply {
            setPackage(ctx.packageName)
            putExtra("is_connected", connected)
        })
    }

    @Synchronized
    fun connect(url: String, force: Boolean = false) {
        if (!force && (isConnected || activeConnectionId != null) && serverUrl == url) {
            return
        }

        reconnectJob?.cancel()
        disconnectInternal(broadcastDisconnected = false)
        this.serverUrl = url
        val connectionId = UUID.randomUUID().toString()
        this.activeConnectionId = connectionId

        Log.i(TAG, "Connecting to target hub: $url")
        val (authTs, authNonce, authSig) = CryptoUtils.signAuthHeadersWithNonce(context)
        val request = Request.Builder()
            .url(url)
            .header("X-Friday-Timestamp", authTs)
            .header("X-Friday-Nonce", authNonce)
            .header("X-Friday-Signature", authSig)
            .build()
        val newWebSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (connectionId != this@WebSocketManager.activeConnectionId) {
                    webSocket.close(1000, "Stale connection")
                    return
                }
                Log.i(TAG, "WebSocket connection established.")
                reconnectAttempts = 0
                isConnected = true
                this@WebSocketManager.webSocket = webSocket
                broadcastConnChange(true)
                // Flush/sync wait for LAPTOP_STATUS: it carries the hub clock, so cached frames are not
                // signed with a skewed sig_ts, rejected, and then deleted as if delivered.
                flushedThisConnection = false
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (connectionId != this@WebSocketManager.activeConnectionId) {
                    return
                }
                handleBackendMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (connectionId != this@WebSocketManager.activeConnectionId) {
                    return
                }
                Log.e(TAG, "WebSocket connection failure: ${t.message}")
                isConnected = false
                this@WebSocketManager.activeConnectionId = null
                broadcastConnChange(false)
                attemptReconnection()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (connectionId != this@WebSocketManager.activeConnectionId) {
                    return
                }
                isConnected = false
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (connectionId != this@WebSocketManager.activeConnectionId) {
                    return
                }
                Log.i(TAG, "WebSocket closed.")
                isConnected = false
                this@WebSocketManager.activeConnectionId = null
                broadcastConnChange(false)
                attemptReconnection()
            }
        })
        this.webSocket = newWebSocket
    }

    private fun handleBackendMessage(text: String) {
        val ctx = context ?: return
        try {
            val json = JSONObject(text)
            val type = json.optString("type", "")

            if (type == "LAPTOP_STATUS") {
                if (!CryptoUtils.verifyHubMessage(json, ctx)) {
                    Log.w(TAG, "Ignoring unsigned or invalid LAPTOP_STATUS timestamp")
                    return
                }
                val hubTs = json.optLong("timestamp", 0L)
                if (hubTs > 0) CryptoUtils.updateHubClock(hubTs, System.currentTimeMillis())
                if (!flushedThisConnection) {
                    flushedThisConnection = true
                    flushLocalCache()
                    syncMlSamples()
                    getServerHttpUrl()?.let { baseHttp ->
                        wsScope.launch {
                            com.friday.node.ml.BurnoutLoraEngine.syncFromHubIfNeeded(ctx, baseHttp)
                        }
                    }
                }
            }

            when (type) {
                "ML_SAMPLES_ACK" -> {
                    val ids = json.optJSONArray("ids") ?: return
                    val list = List(ids.length()) { ids.getString(it) }
                    if (list.isNotEmpty()) {
                        wsScope.launch {
                            RoomDatabase.getInstance(ctx).mlRepository.markUploaded(list)
                        }
                    }
                }

                "ML_RESET_ACK" -> prefs(ctx).edit().putBoolean(PREF_ML_RESET_PENDING, false).apply()

                "MODEL_UPDATE" -> {
                    if (!CryptoUtils.verifyHubMessage(json, ctx)) {
                        Log.w(TAG, "Ignoring unsigned or tampered MODEL_UPDATE")
                        return
                    }
                    val w = json.getJSONArray("weights")
                    val ids = json.optJSONArray("holdout_ids")
                    val update = com.friday.node.ml.HubModelUpdate(
                        version = json.getString("version"),
                        specVersion = json.getInt("spec_version"),
                        weights = DoubleArray(w.length()) { w.getDouble(it) },
                        bias = json.getDouble("bias"),
                        holdoutIds = List(ids?.length() ?: 0) { ids!!.getString(it) },
                        trainedUntilTs = json.getLong("trained_until_ts")
                    )
                    wsScope.launch {
                        try {
                            val result = com.friday.node.ml.ModelStore.get(ctx).considerHubUpdate(update, System.currentTimeMillis())
                            Log.i(TAG, "Hub model ${update.version}: $result")
                        } catch (e: Exception) {
                            Log.e(TAG, "Hub model update failed: ${e.message}")
                        }
                    }
                }

                "FRIDAY_CARD" -> {
                    val actionId = json.optString("action_id", "")
                    val message = json.optString("message", "")
                    val score = json.optDouble("score", 0.0)
                    val condition = json.optString("condition", "default")
                    val agent = json.optString("agent", "decision")

                    Log.i(TAG, "FRIDAY_CARD received: action=$actionId, score=$score, agent=$agent")

                    val intent = Intent("com.friday.node.ACTION_RECEIVED").apply {
                        setPackage(ctx.packageName)
                        putExtra("action_payload", text)
                        putExtra("action_id", actionId)
                        putExtra("suggested_action", message)
                        putExtra("score", score)
                        putExtra("condition", condition)
                        putExtra("agent", agent)
                    }
                    ctx.sendBroadcast(intent)
                }

                "MEDIA_HANDOFF", "PAGE_HANDOFF" -> {
                    val actionId = json.optString("action_id", "act_handoff_${System.currentTimeMillis()}")
                    val message = json.optString("message", "Resume leftover task")
                    val url = if (type == "MEDIA_HANDOFF") {
                        val videoId = json.optString("video_id", "").trim()
                        val timestamp = json.optInt("playback_timestamp_seconds", 0)
                        if (videoId.isNotEmpty()) {
                            "https://www.youtube.com/watch?v=${videoId}&t=${timestamp}s"
                        } else {
                            "https://www.youtube.com"
                        }
                    } else {
                        json.optString("url", "")
                    }

                    val intent = Intent("com.friday.node.ACTION_RECEIVED").apply {
                        setPackage(ctx.packageName)
                        putExtra("action_payload", text)
                        putExtra("action_id", actionId)
                        putExtra("suggested_action", message)
                    }
                    ctx.sendBroadcast(intent)

                    if (!CrisisDetector.hasNotificationPermission(ctx)) {
                        Log.w(TAG, "POST_NOTIFICATIONS denied; skipping handoff notification")
                        return
                    }
                    CrisisDetector.ensureTelemetryChannel(ctx)
                    val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

                    val resumeIntent = Intent("com.friday.node.RESUME_HANDOFF_NOTIFICATION").apply {
                        setPackage(ctx.packageName)
                        putExtra("action_id", actionId)
                        putExtra("type", type)
                        putExtra("url", url)
                    }
                    val resumePending = PendingIntent.getBroadcast(
                        ctx,
                        actionId.hashCode() + 1,
                        resumeIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )

                    val dismissIntent = Intent("com.friday.node.DISMISS_HANDOFF_NOTIFICATION").apply {
                        setPackage(ctx.packageName)
                        putExtra("action_id", actionId)
                        putExtra("type", type)
                    }
                    val dismissPending = PendingIntent.getBroadcast(
                        ctx,
                        actionId.hashCode() + 2,
                        dismissIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )

                    val notification = NotificationCompat.Builder(ctx, "FRIDAY_CORE_TELEMETRY")
                        .setContentTitle(if (type == "MEDIA_HANDOFF") "Resume Watching Video" else "Resume Reading Page")
                        .setContentText(message)
                        .setSmallIcon(android.R.drawable.ic_media_play)
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                        .setDefaults(NotificationCompat.DEFAULT_ALL)
                        .setAutoCancel(true)
                        .addAction(android.R.drawable.ic_menu_slideshow, "Resume", resumePending)
                        .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dismiss", dismissPending)
                        .build()

                    manager.notify(actionId.hashCode(), notification)
                }

                "INACTIVITY_DIGEST_RESPONSE" -> {
                    val summary = json.optString("summary", "")
                    if (CrisisDetector.detectCrisis(summary)) {
                        CrisisDetector.showCrisisNotification(ctx)
                    }
                    val intent = Intent("com.friday.node.INACTIVITY_DIGEST_RECEIVED").apply {
                        setPackage(ctx.packageName)
                        putExtra("summary", summary)
                    }
                    ctx.sendBroadcast(intent)
                }

                "ACK" -> {
                    val count = json.optInt("count", 0)
                    Log.i(TAG, "Backend ACK received: $count messages processed")
                }

                "" -> {
                    val error = json.optString("error", "")
                    if (error.isNotEmpty()) {
                        Log.w(TAG, "Backend error: $error")
                    } else {
                        val intent = Intent("com.friday.node.ACTION_RECEIVED").apply {
                            setPackage(ctx.packageName)
                            putExtra("action_payload", text)
                        }
                        ctx.sendBroadcast(intent)
                    }
                }

                else -> {
                    val intent = Intent("com.friday.node.ACTION_RECEIVED").apply {
                        setPackage(ctx.packageName)
                        putExtra("action_payload", text)
                    }
                    ctx.sendBroadcast(intent)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse backend message: ${e.message}")
        }
    }

    fun sendFeedback(actionId: String, reaction: String) {
        val feedbackPayload = JSONObject().apply {
            put("type", "feedback")
            put("action_id", actionId)
            put("user_reaction", reaction)
            put("timestamp", System.currentTimeMillis())
        }

        if (isConnected && webSocket?.send(CryptoUtils.signPayload(feedbackPayload, context).toString()) == true) {
            Log.i(TAG, "RLHF feedback sent: action=$actionId, reaction=$reaction")
            return
        }

        // Queue offline feedback so it flushes on reconnect instead of dropping
        val ctx = context ?: return
        wsScope.launch {
            try {
                val db = RoomDatabase.getInstance(ctx)
                val msgId = "fb_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
                db.insertEvent(EventEntity(msgId, "feedback", feedbackPayload.toString(), System.currentTimeMillis()))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to cache offline feedback: ${e.message}")
            }
        }
    }

    fun sendEvent(jsonPayload: String) {
        val ctx = context
        val socket = webSocket
        if (isConnected && socket != null) {
            val signedPayload = try {
                val obj = JSONObject(jsonPayload)
                CryptoUtils.signPayload(obj, ctx).toString()
            } catch (_: Exception) {
                jsonPayload
            }
            if (socket.send(signedPayload)) {
                return
            }
        }

        if (ctx != null) {
            wsScope.launch {
                try {
                    val json = JSONObject(jsonPayload)
                    val type = json.optString("type", "")
                        .ifEmpty { if (json.has("sensor_data")) "context_object" else "unknown" }

                    // Ephemeral real-time stream signals have no replay value after disconnects;
                    // persisting them floods SQLite/KeyStore AES-GCM and leaks stale telemetry on reconnect.
                    if (type == "app_switch" ||
                        type == "typing_metrics" ||
                        type == "AMBIENT_CONTEXT_UPDATE" ||
                        type == "LIVE_NOTIF_SIGNAL"
                    ) {
                        return@launch
                    }

                    val meta = json.optJSONObject("metadata")
                    val rawMessageId = meta?.optString("message_id", "")
                        ?.ifEmpty { json.optString("message_id", "") }
                    val messageId = if (!rawMessageId.isNullOrBlank()) {
                        rawMessageId
                    } else {
                        "msg_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
                    }
                    val timestamp = json.optLong("timestamp", System.currentTimeMillis())

                    val db = RoomDatabase.getInstance(ctx)
                    db.insertEvent(EventEntity(messageId, type, jsonPayload, timestamp))

                    if (json.has("sensor_data")) {
                        handleOfflineFallbackInference(ctx, json)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error caching event locally: ${e.message}")
                }
            }
        }
    }

    private suspend fun handleOfflineFallbackInference(ctx: Context, contextPayload: JSONObject) {
        val now = System.currentTimeMillis()
        if (now - lastOfflineCardTimeMs < OFFLINE_CARD_COOLDOWN_MS) {
            return
        }
        try {
            val result = LocalFallbackEngine.processOfflineContext(contextPayload, ctx)
            lastOfflineCardTimeMs = now

            val cardPayload = JSONObject().apply {
                put("type", "FRIDAY_CARD")
                put("action_id", "act_offline_$now")
                put("message", result.message)
                put("agent", result.agent)
                put("score", result.stressScore ?: 50)
                put("condition", "offline_fallback")
                put("tier", result.tier)
                put("timestamp", now)
            }

            val intent = Intent("com.friday.node.ACTION_RECEIVED").apply {
                setPackage(ctx.packageName)
                putExtra("action_payload", cardPayload.toString())
                putExtra("action_id", cardPayload.getString("action_id"))
                putExtra("suggested_action", result.message)
                putExtra("agent", result.agent)
            }
            ctx.sendBroadcast(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Offline fallback inference failed: ${e.message}")
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("friday_settings", Context.MODE_PRIVATE)

    private fun deviceId(ctx: Context) =
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "android_node"

    /** "Reset model": the hub must forget this device's samples too; retried on each sync until ACKed. */
    fun requestMlReset() {
        val ctx = context ?: return
        prefs(ctx).edit().putBoolean(PREF_ML_RESET_PENDING, true).apply()
        syncMlSamples()
    }

    /** Uploads labelled samples the hub has not ACKed yet; unACKed ones are re-sent on the next sync. */
    fun syncMlSamples() {
        val ctx = context ?: return
        if (!isConnected) return
        wsScope.launch {
            syncMutex.withLock {
                try {
                    if (prefs(ctx).getBoolean(PREF_ML_RESET_PENDING, false)) {
                        val reset = JSONObject().put("type", "ML_RESET").put("device_id", deviceId(ctx))
                        webSocket?.send(CryptoUtils.signPayload(reset, ctx).toString())
                    }
                    val repo = RoomDatabase.getInstance(ctx).mlRepository
                    val spec = com.friday.node.ml.ModelSpec.default()
                    val (modelVersion, w, b) = com.friday.node.ml.ModelStore.get(ctx).activeSnapshot()
                    val samples = JSONArray()
                    repo.unuploaded(200).forEach { s ->
                        samples.put(JSONObject().apply {
                            put("id", s.id); put("ts", s.ts)
                            put("features", JSONArray(s.features.toList())); put("present", JSONArray(s.present.toList()))
                            put("p", s.p); put("label", s.label); put("label_source", s.labelSource)
                        })
                    }
                    val msg = JSONObject().apply {
                        put("type", "ML_SAMPLES_SYNC")
                        put("device_id", deviceId(ctx))
                        put("spec_version", spec.specVersion)
                        put("current_model", JSONObject().apply {
                            put("version", modelVersion)
                            put("weights", JSONArray(w.toList())); put("bias", b)
                        })
                        put("samples", samples)
                    }
                    webSocket?.send(CryptoUtils.signPayload(msg, ctx).toString())
                } catch (e: Exception) {
                    Log.e(TAG, "ML sample sync failed: ${e.message}")
                }
            }
        }
    }

    private fun flushLocalCache() {
        val ctx = context ?: return
        wsScope.launch {
            flushMutex.withLock {
                try {
                    val db = RoomDatabase.getInstance(ctx)
                    val cachedEvents = db.getAllEvents()
                    if (cachedEvents.isEmpty()) return@withLock

                    Log.i(TAG, "Flushing ${cachedEvents.size} buffered events to Hub...")
                    val removeIds = mutableListOf<String>()
                    for (event in cachedEvents) {
                        if (event.payload.isBlank()) {
                            removeIds.add(event.messageId)
                            continue
                        }
                        val payloadObj = try {
                            val raw = JSONObject(event.payload).apply {
                                if (event.type != "feedback") {
                                    put("is_offline_replay", true)
                                }
                            }
                            CryptoUtils.signPayload(raw, ctx)
                        } catch (e: Exception) {
                            Log.w(TAG, "Dropping corrupt cached event ${event.messageId}: ${e.message}")
                            removeIds.add(event.messageId)
                            continue
                        }

                        val sent = webSocket?.send(payloadObj.toString()) == true
                        if (sent) {
                            removeIds.add(event.messageId)
                        } else {
                            break
                        }
                    }
                    if (removeIds.isNotEmpty()) {
                        db.deleteEvents(removeIds)
                        Log.i(TAG, "Flushed/cleaned ${removeIds.size} events from local database.")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to flush local cache: ${e.message}")
                }
            }
        }
    }

    private fun disconnectInternal(broadcastDisconnected: Boolean) {
        val ws = webSocket
        webSocket = null
        activeConnectionId = null
        serverUrl = null
        isConnected = false
        ws?.close(1000, "Service stopping")
        if (broadcastDisconnected) {
            broadcastConnChange(false)
        }
    }

    fun disconnect() {
        disconnectInternal(broadcastDisconnected = true)
    }
}
