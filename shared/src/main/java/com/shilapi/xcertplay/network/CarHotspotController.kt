package com.shilapi.xcertplay.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.util.Log

/** Enables the head unit's saved Android 9 SoftAP configuration on MG platform builds. */
object CarHotspotController {
    data class SavedApCredentials(val ssid: String, val passphrase: String)

    /** Reads the head unit's saved SoftAP SSID and passphrase using platform-privileged APIs. */
    @Suppress("DEPRECATION")
    fun readSavedApCredentials(context: Context): SavedApCredentials? {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        return runCatching {
            val config = WifiManager::class.java.getMethod("getWifiApConfiguration")
                .invoke(wifi) as? WifiConfiguration ?: return null
            val ssid = config.SSID?.trim()?.trim('"').orEmpty()
            if (ssid.isEmpty()) return null
            val passphrase = config.preSharedKey.orEmpty()
            SavedApCredentials(ssid = ssid, passphrase = passphrase)
        }.onFailure { error ->
            Log.w(TAG, "Could not read saved SoftAP credentials", error)
        }.getOrNull()
    }

    fun enable(context: Context): Boolean {
        if (CarHotspotStatus.isEnabled(context) == true) {
            Log.i(TAG, "MG hotspot already enabled")
            return true
        }

        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        if (wifi == null) {
            Log.w(TAG, "MG hotspot enable failed: WifiManager unavailable")
            return false
        }

        val legacyAccepted = runCatching {
            val configuration = WifiManager::class.java
                .getMethod("getWifiApConfiguration")
                .invoke(wifi) as? WifiConfiguration
            val enabled = WifiManager::class.java
                .getMethod(
                    "setWifiApEnabled",
                    WifiConfiguration::class.java,
                    Boolean::class.javaPrimitiveType,
                )
                .invoke(wifi, configuration, true) as? Boolean ?: false
            if (enabled) {
                Log.i(TAG, "MG hotspot enable requested with saved configuration")
            } else {
                Log.w(TAG, "MG hotspot enable request was rejected")
            }
            enabled
        }.onFailure { error ->
            Log.w(TAG, "Legacy MG hotspot enable failed", error)
        }.getOrDefault(false)
        if (legacyAccepted || hotspotIsStarting(wifi)) return true

        // Some MG Android 9 builds expose the old WifiManager API but reject callers at
        // runtime. Their system tethering service remains available to platform apps.
        return startTetheringDirectly(context)
    }

    private fun startTetheringDirectly(context: Context): Boolean {
        val connectivity = context.applicationContext
            .getSystemService(ConnectivityManager::class.java) ?: return false
        return runCatching {
            val serviceField = ConnectivityManager::class.java.getDeclaredField("mService")
                .apply { isAccessible = true }
            val service = serviceField.get(connectivity)
                ?: error("Connectivity service unavailable")
            val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
                override fun onReceiveResult(resultCode: Int, resultData: android.os.Bundle?) {
                    if (resultCode == 0) Log.i(TAG, "MG hotspot started through tethering service")
                    else Log.w(TAG, "MG hotspot start failed through tethering service: $resultCode")
                }
            }
            val method = service.javaClass.methods.firstOrNull { candidate ->
                candidate.name == "startTethering" &&
                    candidate.parameterTypes.all { type ->
                        type == Int::class.javaPrimitiveType ||
                            type == Boolean::class.javaPrimitiveType ||
                            type == String::class.java ||
                            ResultReceiver::class.java.isAssignableFrom(type)
                    }
            } ?: error("No compatible tethering service method")
            val arguments = method.parameterTypes.map { type ->
                when {
                    type == Int::class.javaPrimitiveType -> TETHERING_WIFI
                    type == Boolean::class.javaPrimitiveType -> false
                    type == String::class.java -> context.packageName
                    ResultReceiver::class.java.isAssignableFrom(type) -> receiver
                    else -> error("Unsupported tethering argument ${type.name}")
                }
            }.toTypedArray()
            method.invoke(service, *arguments)
            Log.i(TAG, "MG hotspot start requested through tethering service")
            true
        }.onFailure { error ->
            Log.w(TAG, "MG hotspot fallback failed", error)
        }.getOrDefault(false)
    }

    private val recoveryLock = Any()
    private val recoveryExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mg4-hotspot-recovery").apply { isDaemon = true }
    }
    @Volatile private var recoveryInFlight = false

    fun enableAsync(context: Context, onComplete: ((Boolean) -> Unit)? = null) {
        val app = context.applicationContext
        if (CarHotspotStatus.isEnabled(app) == true) {
            onComplete?.invoke(true)
            return
        }
        if (recoveryInFlight) return
        recoveryInFlight = true
        recoveryExecutor.execute {
            val ok = try {
                ensureEnabledWithRecovery(app)
            } finally {
                recoveryInFlight = false
            }
            onComplete?.let { cb ->
                Handler(Looper.getMainLooper()).post { cb(ok) }
            }
        }
    }

    @Suppress("DEPRECATION")
    fun ensureEnabledWithRecovery(
        context: Context,
        maxAttempts: Int = 5,
        isCancelled: () -> Boolean = { false },
    ): Boolean = synchronized(recoveryLock) {
        val app = context.applicationContext
        if (CarHotspotStatus.isEnabled(app) == true) return true
        val wifi = app.getSystemService(WifiManager::class.java) ?: return false

        for (attempt in 1..maxAttempts) {
            if (isCancelled()) return false
            val state = getWifiApState(wifi)
            if (state == WIFI_AP_STATE_ENABLED) return true

            if (state == WIFI_AP_STATE_ENABLING) {
                if (waitForHotspotState(wifi, timeoutMs = 3_000L, isCancelled = isCancelled)) {
                    return true
                }
            }

            val currentState = getWifiApState(wifi)
            if (currentState == WIFI_AP_STATE_FAILED || attempt > 1) {
                Log.w(TAG, "MG hotspot in state=$currentState on attempt=$attempt; resetting before retry")
                stop(app)
                waitUntilNotDisablingOrFailed(wifi, timeoutMs = 1_500L, isCancelled = isCancelled)
                if (wifi.isWifiEnabled || wifi.wifiState == WifiManager.WIFI_STATE_ENABLING) {
                    Log.i(TAG, "Disabling Wi-Fi STA client before retrying MG hotspot")
                    runCatching { wifi.setWifiEnabled(false) }
                    waitUntilWifiClientDisabled(wifi, timeoutMs = 1_500L, isCancelled = isCancelled)
                }
            }

            if (isCancelled()) return false
            if (attempt >= 2) {
                if (!startTetheringDirectly(app)) enable(app)
            } else {
                enable(app)
            }
            if (waitForHotspotState(wifi, timeoutMs = 3_500L, isCancelled = isCancelled)) {
                return true
            }
        }
        return CarHotspotStatus.isEnabled(app) == true
    }

    @Suppress("DEPRECATION")
    fun stop(context: Context): Boolean {
        val app = context.applicationContext
        val wifi = app.getSystemService(WifiManager::class.java)
        val legacyStopped = if (wifi != null) {
            runCatching {
                WifiManager::class.java
                    .getMethod(
                        "setWifiApEnabled",
                        WifiConfiguration::class.java,
                        Boolean::class.javaPrimitiveType,
                    )
                    .invoke(wifi, null, false) as? Boolean ?: false
            }.getOrDefault(false)
        } else {
            false
        }
        val tetherStopped = runCatching {
            val connectivity = app.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
            val serviceField = ConnectivityManager::class.java.getDeclaredField("mService")
                .apply { isAccessible = true }
            val service = serviceField.get(connectivity) ?: return@runCatching false
            val method = service.javaClass.methods.firstOrNull { candidate ->
                candidate.name == "stopTethering" &&
                    candidate.parameterTypes.isNotEmpty() &&
                    candidate.parameterTypes.all { type ->
                        type == Int::class.javaPrimitiveType || type == String::class.java
                    }
            } ?: return@runCatching false
            val arguments = method.parameterTypes.map { type ->
                when (type) {
                    Int::class.javaPrimitiveType -> TETHERING_WIFI
                    String::class.java -> app.packageName
                    else -> error("Unsupported stopTethering argument ${type.name}")
                }
            }.toTypedArray()
            method.invoke(service, *arguments)
            true
        }.getOrDefault(false)
        return legacyStopped || tetherStopped
    }

    fun isStartingOrEnabled(context: Context): Boolean {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return false
        return hotspotIsStarting(wifi)
    }

    private val getWifiApStateMethod by lazy {
        runCatching { WifiManager::class.java.getMethod("getWifiApState") }.getOrNull()
    }

    private fun getWifiApState(wifi: WifiManager): Int? = runCatching {
        getWifiApStateMethod?.invoke(wifi) as? Int
    }.getOrNull()

    private fun hotspotIsStarting(wifi: WifiManager): Boolean {
        val state = getWifiApState(wifi) ?: return false
        return state == WIFI_AP_STATE_ENABLING || state == WIFI_AP_STATE_ENABLED
    }

    private fun waitForHotspotState(
        wifi: WifiManager,
        timeoutMs: Long,
        isCancelled: () -> Boolean,
    ): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (isCancelled()) return false
            val state = getWifiApState(wifi)
            if (state == WIFI_AP_STATE_ENABLED) return true
            if (state == WIFI_AP_STATE_FAILED) return false
            try {
                Thread.sleep(250L)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return getWifiApState(wifi) == WIFI_AP_STATE_ENABLED
    }

    private fun waitUntilNotDisablingOrFailed(
        wifi: WifiManager,
        timeoutMs: Long,
        isCancelled: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (isCancelled()) return
            val state = getWifiApState(wifi)
            if (state == WIFI_AP_STATE_DISABLED || state == WIFI_AP_STATE_ENABLED) return
            try {
                Thread.sleep(200L)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun waitUntilWifiClientDisabled(
        wifi: WifiManager,
        timeoutMs: Long,
        isCancelled: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (isCancelled()) return
            if (!wifi.isWifiEnabled && wifi.wifiState == WifiManager.WIFI_STATE_DISABLED) return
            try {
                Thread.sleep(200L)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private const val TAG = "xcertplay-hotspot"
    private const val WIFI_AP_STATE_DISABLING = 10
    private const val WIFI_AP_STATE_DISABLED = 11
    private const val WIFI_AP_STATE_ENABLING = 12
    private const val WIFI_AP_STATE_ENABLED = 13
    private const val WIFI_AP_STATE_FAILED = 14
    private const val TETHERING_WIFI = 0
}
