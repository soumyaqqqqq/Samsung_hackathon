package com.friday.node.utils

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat

/**
 * Local crisis language guard (mirrors backend crisis.py) with Tele-MANAS 14416 / 112 support.
 */
object CrisisDetector {
    private const val CRISIS_CHANNEL_ID = "FRIDAY_CRISIS_SUPPORT"
    private const val CRISIS_NOTIFICATION_ID = 9110

    const val HELPLINE_MESSAGE =
        "It sounds like you are going through a very difficult time. " +
            "Please reach out right now: Tele-MANAS 14416 (free, 24/7) or 112 in immediate danger."

    private val benignExclusions = Regex(
        "\\b(no point in (this|the) meeting|this bug is killing me|killing (time|it)|dead tired|dying (to|of laughter|for))\\b",
        RegexOption.IGNORE_CASE
    )

    private val crisisPatterns = Regex(
        "\\b(suicid\\w*|self[- ]?harm\\w*|hurt(?:ing)? (?:my)?self|kill(?:ing)? myself|cut(?:ting)? myself|hang(?:ing)? myself|overdos\\w*|(?:want|wanna) to die|wish i (?:was|were) dead|take my (?:own )?life|end(?:ing)? (?:it all|my (?:own )?life)|not worth living|can'?t go on|don'?t want to (?:be here|live)|better off without me|no point (?:in living|going on|anymore))\\b",
        RegexOption.IGNORE_CASE
    )

    fun detectCrisis(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val cleaned = benignExclusions.replace(text, " ")
        return crisisPatterns.containsMatchIn(cleaned)
    }

    fun isSafeHttpUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val encoded = url.trim().replace(" ", "%20").replace("[", "%5B").replace("]", "%5D")
            val uri = java.net.URI(encoded)
            val scheme = uri.scheme?.lowercase()
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    fun ensureTelemetryChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val existing = manager.getNotificationChannel("FRIDAY_CORE_TELEMETRY")
            if (existing == null) {
                val channel = NotificationChannel(
                    "FRIDAY_CORE_TELEMETRY",
                    "FRIDAY Intelligence",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                manager.createNotificationChannel(channel)
            }
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.POST_NOTIFICATIONS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    fun showCrisisNotification(context: Context) {
        if (!hasNotificationPermission(context)) {
            android.util.Log.w("FRIDAY_Crisis", "POST_NOTIFICATIONS not granted; crisis helpline notification suppressed by OS.")
            return
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CRISIS_CHANNEL_ID,
                "FRIDAY Crisis Support",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                setBypassDnd(true)
            }
            manager.createNotificationChannel(channel)
        }

        val callIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:14416")).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val callPending = PendingIntent.getActivity(
            context,
            9111,
            callIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val emergencyIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:112")).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val emergencyPending = PendingIntent.getActivity(
            context,
            9112,
            emergencyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CRISIS_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Support is available")
            .setContentText("Tele-MANAS 14416 (free, 24/7) • Emergency 112")
            .setStyle(NotificationCompat.BigTextStyle().bigText(HELPLINE_MESSAGE))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_menu_call, "Call 14416", callPending)
            .addAction(android.R.drawable.ic_menu_call, "Call 112", emergencyPending)
            .build()

        manager.notify(CRISIS_NOTIFICATION_ID, notification)
    }
}
