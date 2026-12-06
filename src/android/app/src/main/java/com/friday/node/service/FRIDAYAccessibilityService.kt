package com.friday.node.service

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.friday.node.data.remote.ContextObjectBuilder
import com.friday.node.data.remote.WebSocketManager
import com.friday.node.utils.BatteryOptimizer
import org.json.JSONObject

class FRIDAYAccessibilityService : AccessibilityService() {

    private val TAG = "FRIDAY_Accessibility"
    private val configManager by lazy { com.friday.node.config.OnboardingConfigManager(this) }

    // Sensitive app prefixes that must never have content or URLs inspected
    private val sensitiveApps = listOf(
        "com.sbi.", "com.chase.", "com.bankofamerica.", "net.one97.paytm",
        "com.google.android.apps.nbu.paisa.user", "com.phonepe.app", "in.org.npci.upiapp",
        "com.google.android.apps.authenticator2", "com.authy.", "com.1password.",
        "com.bitwarden.", "com.lastpass.", "org.keepass", "org.thoughtcrime.securesms"
    )

    // Tracking parameters for typing cadence metrics
    private var lastTypeTimestamp = 0L
    private var keyCount = 0
    private var totalDeltaTime = 0L

    private var lastTrackTime = 0L
    private var lastRecordedUrl: String? = null
    private var lastRecordedVideoId: String? = null
    private var lastRecordedMediaTitle: String? = null
    private var lastWindowPackage = ""
    private var lastWindowEventTimeMs = 0L
    private val powerManager by lazy {
        getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
    }

    private fun isPrivateOrSensitive(event: AccessibilityEvent, packageName: String, rootNode: AccessibilityNodeInfo?): Boolean {
        if (event.isPassword) return true
        if (sensitiveApps.any { packageName.startsWith(it, ignoreCase = true) }) return true
        if (rootNode != null && isBrowserPackage(packageName)) {
            val incognitoChrome = rootNode.findAccessibilityNodeInfosByViewId("com.android.chrome:id/incognito_icon")
            if (!incognitoChrome.isNullOrEmpty()) return true
            val incognitoText = rootNode.findAccessibilityNodeInfosByText("You've gone incognito")
            if (!incognitoText.isNullOrEmpty()) return true
            val secretSamsung = rootNode.findAccessibilityNodeInfosByText("Secret mode")
            if (!secretSamsung.isNullOrEmpty()) return true
        }
        return false
    }

    private fun isBrowserPackage(packageName: String): Boolean {
        return packageName == "com.android.chrome" ||
            packageName == "com.sec.android.app.sbrowser" ||
            packageName == "org.mozilla.firefox"
    }

    private fun clearActiveBrowserOrMediaState() {
        val wasActive = (ContextObjectBuilder.activePage != null || ContextObjectBuilder.activeMedia != null)
        ContextObjectBuilder.activePage = null
        ContextObjectBuilder.activeMedia = null
        if (wasActive) {
            lastRecordedUrl = null
            lastRecordedVideoId = null
            lastRecordedMediaTitle = null
            sendBroadcast(android.content.Intent("com.friday.node.TRIGGER_CONTEXT_PUSH").apply {
                setPackage(this@FRIDAYAccessibilityService.packageName)
            })
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!configManager.isModuleEnabled("Accessibility & Touch")) {
            return
        }

        if (powerManager?.isInteractive == false) {
            return
        }

        val currentMode = BatteryOptimizer.getCurrentMode()
        if (currentMode == BatteryOptimizer.RuntimeMode.GHOST) {
            clearActiveBrowserOrMediaState()
            return
        }

        val currentPackage = event.packageName?.toString() ?: ""

        when (event.eventType) {
            // 1. Capture App Switching and Window Focus shifts
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (currentPackage.isNotEmpty()) {
                    if (sensitiveApps.any { currentPackage.startsWith(it, ignoreCase = true) }) {
                        clearActiveBrowserOrMediaState()
                        return
                    }
                    val now = System.currentTimeMillis()
                    val dedupWindowMs = if (currentMode == BatteryOptimizer.RuntimeMode.AWARE) 3_000L else 1_500L
                    if (currentPackage == lastWindowPackage && (now - lastWindowEventTimeMs) < dedupWindowMs) {
                        return
                    }
                    lastWindowPackage = currentPackage
                    lastWindowEventTimeMs = now

                    val contextPacket = JSONObject().apply {
                        put("type", "app_switch")
                        put("package_name", currentPackage)
                        put("timestamp", now)
                    }

                    WebSocketManager.getInstance().sendEvent(contextPacket.toString())

                    val ambientPacket = JSONObject().apply {
                        put("type", "AMBIENT_CONTEXT_UPDATE")
                        put("payload", JSONObject().apply {
                            put("active_app", currentPackage)
                            put("timestamp", now)
                            put("device_state", "ACTIVE")
                        })
                    }
                    WebSocketManager.getInstance().sendEvent(ambientPacket.toString())

                    val localIntent = android.content.Intent("com.friday.node.APP_SWITCH_DETECTED").apply {
                        setPackage(packageName)
                        putExtra("package_name", currentPackage)
                        putExtra("timestamp", now)
                    }
                    sendBroadcast(localIntent)

                    trackBrowserOrYoutubeActivity(currentPackage, event)
                }
            }

            // 2. Capture Content Changes to calculate Typing Cadence (never raw keystrokes)
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (event.isPassword) return
                val currentTimestamp = System.currentTimeMillis()

                if (lastTypeTimestamp != 0L) {
                    val gap = currentTimestamp - lastTypeTimestamp
                    if (gap in 10..2000) {
                        keyCount++
                        totalDeltaTime += gap
                    }
                }
                lastTypeTimestamp = currentTimestamp

                val typingBatchThreshold = if (currentMode == BatteryOptimizer.RuntimeMode.AWARE) 20 else 10
                if (keyCount >= typingBatchThreshold) {
                    val averageCadenceMs = if (keyCount > 0) totalDeltaTime / keyCount else 0

                    val cadencePacket = JSONObject().apply {
                        put("type", "typing_metrics")
                        put("average_delay_ms", averageCadenceMs)
                        put("timestamp", currentTimestamp)
                    }

                    WebSocketManager.getInstance().sendEvent(cadencePacket.toString())

                    val localIntent = android.content.Intent("com.friday.node.TYPING_CADENCE_DETECTED").apply {
                        setPackage(packageName)
                        putExtra("average_delay_ms", averageCadenceMs)
                        putExtra("timestamp", currentTimestamp)
                    }
                    sendBroadcast(localIntent)

                    keyCount = 0
                    totalDeltaTime = 0L
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (currentMode != BatteryOptimizer.RuntimeMode.ACTIVE) {
                    return
                }
                if (System.currentTimeMillis() - lastTrackTime < 5000L) {
                    return
                }
                if (currentPackage.isNotEmpty() && isTargetBrowserOrMediaApp(currentPackage)) {
                    trackBrowserOrYoutubeActivity(currentPackage, event)
                }
            }
        }
    }

    private fun isTargetBrowserOrMediaApp(packageName: String): Boolean {
        return packageName == "com.android.chrome" ||
                packageName == "com.sec.android.app.sbrowser" ||
                packageName == "org.mozilla.firefox" ||
                packageName == "com.google.android.youtube"
    }

    private fun trackBrowserOrYoutubeActivity(packageName: String, event: AccessibilityEvent? = null) {
        val now = System.currentTimeMillis()
        try {
            if (!isTargetBrowserOrMediaApp(packageName)) {
                clearActiveBrowserOrMediaState()
                return
            }
            if (now - lastTrackTime < 5000L) return
            lastTrackTime = now

            val rootNode = rootInActiveWindow ?: return
            if (event != null && isPrivateOrSensitive(event, packageName, rootNode)) {
                ContextObjectBuilder.activePage = null
                ContextObjectBuilder.activeMedia = null
                return
            }
            
            if (packageName == "com.android.chrome" || packageName == "com.sec.android.app.sbrowser" || packageName == "org.mozilla.firefox") {
                val extracted = findBrowserUrl(rootNode)
                if (extracted != null) {
                    val sanitized = sanitizeWebContext(extracted)
                    
                    val activePageObj = JSONObject().apply {
                        put("domain", sanitized.domain)
                        put("category", sanitized.category)
                        put("url", sanitized.sanitizedUrl)
                        put("title", sanitized.displayTitle)
                        put("timestamp", now)
                    }
                    val changed = (sanitized.sanitizedUrl != lastRecordedUrl)
                    ContextObjectBuilder.activePage = activePageObj
                    if (changed) {
                        lastRecordedUrl = sanitized.sanitizedUrl
                        sendBroadcast(android.content.Intent("com.friday.node.TRIGGER_CONTEXT_PUSH").apply {
                            setPackage(this@FRIDAYAccessibilityService.packageName)
                        })
                    }
                    
                    // Parse YouTube details if url is a YouTube link
                    if (extracted.contains("youtube.com/watch") || extracted.contains("youtu.be/")) {
                        val uri = try {
                            val fullUrl = if (extracted.startsWith("http")) extracted else "https://$extracted"
                            android.net.Uri.parse(fullUrl)
                        } catch (_: Exception) { null }
                        val videoId = uri?.getQueryParameter("v") ?: extracted.substringAfter("youtu.be/").substringBefore("?").substringBefore("&")
                        val timeParam = uri?.getQueryParameter("t")
                        var seconds = 0
                        if (timeParam != null) {
                            seconds = try {
                                timeParam.replace("s", "").toInt()
                            } catch (e: java.lang.Exception) {
                                0
                            }
                        }
                        if (!videoId.isNullOrBlank()) {
                            val activeMediaObj = JSONObject().apply {
                                put("provider", "youtube")
                                put("video_id", videoId)
                                put("playback_timestamp_seconds", seconds)
                                put("title", sanitized.displayTitle)
                                put("timestamp", now)
                            }
                            val mediaChanged = (videoId != lastRecordedVideoId)
                            ContextObjectBuilder.activeMedia = activeMediaObj
                            if (mediaChanged) {
                                lastRecordedVideoId = videoId
                                sendBroadcast(android.content.Intent("com.friday.node.TRIGGER_CONTEXT_PUSH").apply {
                                    setPackage(this@FRIDAYAccessibilityService.packageName)
                                })
                            }
                        }
                    } else {
                        val mediaWasActive = (ContextObjectBuilder.activeMedia != null)
                        ContextObjectBuilder.activeMedia = null
                        if (mediaWasActive) {
                            lastRecordedVideoId = null
                            sendBroadcast(android.content.Intent("com.friday.node.TRIGGER_CONTEXT_PUSH").apply {
                                setPackage(this@FRIDAYAccessibilityService.packageName)
                            })
                        }
                    }
                }
            } else if (packageName == "com.google.android.youtube") {
                // Native app lacks a reliable video ID; track as an active page without broken empty-ID watch URLs.
                val title = findYoutubeVideoTitle(rootNode)
                if (!title.isNullOrBlank()) {
                    val sanitizedTitle = title.take(80)
                    val activePageObj = JSONObject().apply {
                        put("domain", "youtube.com")
                        put("category", "MEDIA_STREAMING")
                        put("url", "https://www.youtube.com/results?search_query=" + android.net.Uri.encode(sanitizedTitle))
                        put("title", "YouTube: $sanitizedTitle")
                        put("timestamp", now)
                    }
                    val changed = (sanitizedTitle != lastRecordedMediaTitle)
                    ContextObjectBuilder.activePage = activePageObj
                    ContextObjectBuilder.activeMedia = null
                    if (changed) {
                        lastRecordedMediaTitle = sanitizedTitle
                        lastRecordedUrl = activePageObj.getString("url")
                        sendBroadcast(android.content.Intent("com.friday.node.TRIGGER_CONTEXT_PUSH").apply {
                            setPackage(this@FRIDAYAccessibilityService.packageName)
                        })
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error tracking browser/youtube activity: ${e.message}")
        }
    }

    private fun findBrowserUrl(rootNode: AccessibilityNodeInfo?): String? {
        if (rootNode == null) return null
        
        // 1. Try Chrome URL bar ID
        val chromeUrlBar = rootNode.findAccessibilityNodeInfosByViewId("com.android.chrome:id/url_bar")
        if (!chromeUrlBar.isNullOrEmpty()) {
            val text = chromeUrlBar[0].text?.toString()
            if (!text.isNullOrBlank()) {
                return text
            }
        }
        
        // 2. Try Samsung Internet URL bar ID
        val samsungUrlBar = rootNode.findAccessibilityNodeInfosByViewId("com.sec.android.app.sbrowser:id/location_bar_edit_text")
        if (!samsungUrlBar.isNullOrEmpty()) {
            val text = samsungUrlBar[0].text?.toString()
            if (!text.isNullOrBlank()) {
                return text
            }
        }

        // 3. Try Firefox URL bar ID
        val firefoxUrlBar = rootNode.findAccessibilityNodeInfosByViewId("org.mozilla.firefox:id/url_bar_title")
        if (!firefoxUrlBar.isNullOrEmpty()) {
            val text = firefoxUrlBar[0].text?.toString()
            if (!text.isNullOrBlank()) {
                return text
            }
        }

        return null
    }

    private fun findYoutubeVideoTitle(rootNode: AccessibilityNodeInfo?): String? {
        if (rootNode == null) return null
        val titleNodes = rootNode.findAccessibilityNodeInfosByViewId("com.google.android.youtube:id/title")
        if (!titleNodes.isNullOrEmpty()) {
            val text = titleNodes[0].text?.toString()
            if (!text.isNullOrBlank()) {
                return text
            }
        }
        return null
    }

    data class SanitizedWebContext(
        val domain: String,
        val category: String,
        val sanitizedUrl: String,
        val displayTitle: String
    )

    /**
     * Privacy Sanitizer: Strips private paths, session tokens, and raw query parameters.
     * Retains only top-level domains and high-level productivity categories.
     */
    private fun sanitizeWebContext(rawText: String): SanitizedWebContext {
        val trimmed = rawText.trim()
        val isExplicitUrl = trimmed.startsWith("http://") || trimmed.startsWith("https://") ||
                (trimmed.contains(".") && !trimmed.contains(" "))

        val host: String = if (isExplicitUrl) {
            val urlWithScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
            try {
                val uri = android.net.Uri.parse(urlWithScheme)
                uri.host?.lowercase() ?: "web"
            } catch (e: Exception) {
                "web"
            }
        } else {
            // Address bar raw search query -> Suppress raw text to protect user privacy
            "google.com"
        }

        val category = classifyDomainCategory(host)
        val displayTitle = when {
            !isExplicitUrl || host.contains("google.") || host.contains("bing.") || host.contains("duckduckgo.") -> {
                "Web Research ($category)"
            }
            category == "DEVELOPMENT" -> "Development & Engineering ($host)"
            category == "PRODUCTIVITY" -> "Productivity & Workspace ($host)"
            category == "COMMUNICATION" -> "Communication ($host)"
            category == "MEDIA_STREAMING" -> "Media & Entertainment ($host)"
            else -> "Browsing $host"
        }

        return SanitizedWebContext(
            domain = host,
            category = category,
            sanitizedUrl = "https://$host",
            displayTitle = displayTitle
        )
    }

    private fun classifyDomainCategory(host: String): String {
        return when {
            host.contains("github.com") || host.contains("gitlab.com") || host.contains("stackoverflow.com") ||
            host.contains("developer.android.com") || host.contains("localhost") || host.contains("leetcode.com") ||
            host.contains("npmjs.com") || host.contains("pypi.org") -> "DEVELOPMENT"

            host.contains("docs.google.com") || host.contains("notion.so") || host.contains("trello.com") ||
            host.contains("asana.com") || host.contains("jira") || host.contains("atlassian.net") ||
            host.contains("figma.com") || host.contains("overleaf.com") -> "PRODUCTIVITY"

            host.contains("slack.com") || host.contains("teams.microsoft.com") || host.contains("discord.com") ||
            host.contains("mail.google.com") || host.contains("outlook.") -> "COMMUNICATION"

            host.contains("youtube.com") || host.contains("netflix.com") || host.contains("spotify.com") ||
            host.contains("twitch.tv") || host.contains("soundcloud.com") -> "MEDIA_STREAMING"

            host.contains("wikipedia.org") || host.contains("medium.com") || host.contains("arxiv.org") ||
            host.contains("coursera.org") || host.contains("edx.org") || host.contains("scholar.google.") -> "RESEARCH_EDUCATION"

            host.contains("google.") || host.contains("bing.") || host.contains("duckduckgo.") -> "SEARCH"

            else -> "GENERAL_BROWSING"
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "Accessibility sensing stream interrupted by system resource constraints.")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "Accessibility monitor successfully connected and active.")
    }
}

