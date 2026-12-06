package com.friday.node.utils

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.friday.node.data.remote.WebSocketManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.temporal.ChronoUnit

class HealthKitManager(
    private val context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {

    private val tag = "FRIDAY_HealthKit"
    private var healthConnectClient: HealthConnectClient? = null

    init {
        try {
            if (HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE) {
                healthConnectClient = HealthConnectClient.getOrCreate(context)
            } else {
                Log.w(tag, "Health Connect layer is unavailable on this device configuration.")
            }
        } catch (e: Exception) {
            Log.e(tag, "Error initializing Health Connect: ${e.message}")
        }
    }

    fun sampleBiometricBaseline() {
        val client = healthConnectClient ?: return

        scope.launch {
            try {
                val granted = client.permissionController.getGrantedPermissions()
                val hrPerm = HealthPermission.getReadPermission(HeartRateRecord::class)
                val sleepPerm = HealthPermission.getReadPermission(SleepSessionRecord::class)
                if (!granted.contains(hrPerm) && !granted.contains(sleepPerm)) {
                    Log.i(tag, "Health Connect permissions not granted; skipping biometric sample.")
                    return@launch
                }

                val endTime = Instant.now()
                val startTime = endTime.minus(24, ChronoUnit.HOURS)

                var totalSleepMinutes = 0L
                if (granted.contains(sleepPerm)) {
                    val sleepRequest = ReadRecordsRequest(
                        recordType = SleepSessionRecord::class,
                        timeRangeFilter = TimeRangeFilter.between(startTime, endTime)
                    )
                    val sleepRecords = client.readRecords(sleepRequest).records
                    totalSleepMinutes = sleepRecords.sumOf { record ->
                        ChronoUnit.MINUTES.between(record.startTime, record.endTime)
                    }
                }

                var averageHeartRate: Double? = null
                if (granted.contains(hrPerm)) {
                    val hrRequest = ReadRecordsRequest(
                        recordType = HeartRateRecord::class,
                        timeRangeFilter = TimeRangeFilter.between(startTime, endTime)
                    )
                    val hrRecords = client.readRecords(hrRequest).records
                    val samples = hrRecords.flatMap { it.samples }.map { it.beatsPerMinute }
                    if (samples.isNotEmpty()) {
                        averageHeartRate = samples.average()
                    }
                }

                if (totalSleepMinutes == 0L && averageHeartRate == null) {
                    return@launch
                }

                val biometricPacket = JSONObject().apply {
                    put("type", "biometric_baseline")
                    put("timestamp", System.currentTimeMillis())
                    put("sleep_duration_minutes", totalSleepMinutes)
                    if (averageHeartRate != null) {
                        put("mean_resting_hr", averageHeartRate.toInt())
                    }
                    put("battery_optimization_mode", BatteryOptimizer.getCurrentMode().name)
                }

                WebSocketManager.getInstance().sendEvent(biometricPacket.toString())
            } catch (e: Exception) {
                Log.e(tag, "Failed to read physiological data safely: ${e.message}")
            }
        }
    }
}
