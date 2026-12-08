package com.friday.node.utils

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class DiscoveryManager(
    private val context: Context,
    private val onHubAddressFound: (wsUrl: String) -> Unit
) {
    private val TAG = "FRIDAY_Discovery"
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val SERVICE_TYPE = "_friday-hub._tcp"
    @Volatile
    private var isDiscovering = false
    @Volatile
    private var isResolving = false
    private var resolvedServiceName: String? = null

    companion object {
        @Volatile
        private var resolvedHubIp: String? = null

        fun getResolvedHubIp(): String? = resolvedHubIp
    }

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.e("FRIDAY_NSD", "Discovery start failed: Error code $errorCode")
            synchronized(this@DiscoveryManager) { isDiscovering = false }
            try { nsdManager.stopServiceDiscovery(this) } catch (_: Exception) {}
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.e("FRIDAY_NSD", "Discovery stop failed: Error code $errorCode")
            synchronized(this@DiscoveryManager) { isDiscovering = false }
        }

        override fun onDiscoveryStarted(regType: String) {
            Log.d("FRIDAY_NSD", "Service discovery started")
            synchronized(this@DiscoveryManager) { isDiscovering = true }
        }

        override fun onDiscoveryStopped(serviceType: String) {
            Log.d("FRIDAY_NSD", "Discovery stopped: $serviceType")
            synchronized(this@DiscoveryManager) { isDiscovering = false }
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            if (!serviceInfo.serviceType.contains("_friday-hub")) return
            synchronized(this@DiscoveryManager) {
                if (isResolving) return
                isResolving = true
                resolveTimeoutJob?.cancel()
                resolveTimeoutJob = scope.launch {
                    delay(10_000L)
                    synchronized(this@DiscoveryManager) {
                        if (isResolving) {
                            Log.w("FRIDAY_NSD", "Resolve timed out; resetting resolver lock.")
                            isResolving = false
                        }
                    }
                }
            }
            try {
                nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        resolveTimeoutJob?.cancel()
                        synchronized(this@DiscoveryManager) { isResolving = false }
                        Log.e("FRIDAY_NSD", "Resolve failed: Error code $errorCode")
                    }

                    override fun onServiceResolved(resolvedServiceInfo: NsdServiceInfo) {
                        resolveTimeoutJob?.cancel()
                        synchronized(this@DiscoveryManager) { isResolving = false }
                        val ip = resolvedServiceInfo.host?.hostAddress ?: return
                        val port = resolvedServiceInfo.port
                        resolvedHubIp = ip
                        resolvedServiceName = resolvedServiceInfo.serviceName
                        Log.d("FRIDAY_NSD", "Resolve succeeded: $ip:$port")
                        onHubAddressFound("ws://$ip:$port/ws/android")
                    }
                })
            } catch (e: Exception) {
                resolveTimeoutJob?.cancel()
                synchronized(this@DiscoveryManager) { isResolving = false }
                Log.e("FRIDAY_NSD", "resolveService failed: ${e.message}")
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            Log.w("FRIDAY_NSD", "Service lost: ${serviceInfo.serviceName}")
            if (serviceInfo.serviceName == resolvedServiceName) {
                resolvedHubIp = null
                resolvedServiceName = null
            }
        }
    }

    private var discoveryTimeoutJob: Job? = null
    private var resolveTimeoutJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun getConfiguredRemoteRelayUrl(): String? {
        val prefs = context.getSharedPreferences("friday_settings", Context.MODE_PRIVATE)
        val raw = prefs.getString("remote_relay_url", null)?.trim() ?: return null
        if (raw.isBlank()) return null
        val wsUrl = when {
            raw.startsWith("wss://", ignoreCase = true) -> raw
            raw.startsWith("https://", ignoreCase = true) -> "wss://" + raw.substring(8)
            else -> return null
        }
        return if (wsUrl.contains("/ws/android")) wsUrl else wsUrl.trimEnd('/') + "/ws/android"
    }

    fun destroy() {
        stopSearching()
        resolveTimeoutJob?.cancel()
        scope.cancel()
    }

    fun startSearching() {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        if (powerManager?.isInteractive == false ||
            BatteryOptimizer.getCurrentMode() == BatteryOptimizer.RuntimeMode.GHOST
        ) {
            Log.d(TAG, "Skipping hub discovery while screen is off or in Ghost mode.")
            return
        }
        if (!hasNetwork()) {
            Log.i(TAG, "No active network; skipping hub discovery.")
            return
        }
        if (isUsingCellularOnly()) {
            val remote = getConfiguredRemoteRelayUrl()
            if (remote != null) {
                Log.i(TAG, "Cellular-only network detected. Using configured secure remote relay.")
                onHubAddressFound(remote)
            } else {
                Log.i(TAG, "Cellular-only network detected and no remote URL configured; staying offline.")
            }
            return
        }

        Log.i(TAG, "Local Wi-Fi detected. Initializing mDNS local autodetection.")
        synchronized(this) {
            if (!isDiscovering) {
                isDiscovering = true
                try {
                    nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
                    discoveryTimeoutJob?.cancel()
                    discoveryTimeoutJob = scope.launch {
                        delay(15_000L)
                        if (isDiscovering) {
                            Log.i(TAG, "NSD discovery timeout (15s) reached. Stopping scan.")
                            stopSearching()
                        }
                    }
                } catch (e: Exception) {
                    Log.e("FRIDAY_NSD", "Failed to start service discovery: ${e.message}")
                    isDiscovering = false
                }
            }
        }
    }

    fun stopSearching() {
        discoveryTimeoutJob?.cancel()
        discoveryTimeoutJob = null
        synchronized(this) {
            if (isDiscovering) {
                try {
                    nsdManager.stopServiceDiscovery(discoveryListener)
                } catch (e: Exception) {
                    Log.e("FRIDAY_NSD", "Failed to stop service discovery: ${e.message}")
                } finally {
                    isDiscovering = false
                }
            }
        }
    }

    private fun hasNetwork(): Boolean {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeNetwork = connectivityManager.activeNetwork ?: return false
        return connectivityManager.getNetworkCapabilities(activeNetwork) != null
    }

    private fun isUsingCellularOnly(): Boolean {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeNetwork = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
}
