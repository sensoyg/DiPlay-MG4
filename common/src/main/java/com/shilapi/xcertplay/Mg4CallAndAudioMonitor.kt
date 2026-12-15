package com.shilapi.xcertplay

import android.app.ActivityManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.vehicle.VehicleIntegration
import java.util.concurrent.Executors

/** Pure decision logic for returning to CarPlay on factory BT calls and recovering A2DP audio. */
internal class Mg4CallMonitorLogic(
    private val selfPackage: String,
    private val foregroundGraceMs: Long = 5_000L,
    private val dialerInterceptDelayMs: Long = 600L,
    private val dialerInterceptCooldownMs: Long = 3_000L,
    private val postCallWindowMs: Long = 5_000L,
    private val dashboardHomeDelayMs: Long = 1_200L,
) {
    data class Decision(
        val bringCarPlayToFront: Boolean = false,
        val recoverAudioAfterCall: Boolean = false,
        val wasMusicPlayingBeforeCall: Boolean = false,
        val sendCarPlayHome: Boolean = false,
    )

    private var lastCarPlayForegroundMs = -1L
    private var lastMusicActiveMs = -1L
    private var inCall = false
    private var returnOnCall = false
    private var wasMusicPlayingBeforeCall = false
    private var dialerVisibleSinceMs = -1L
    private var lastBringToFrontMs = -1L
    private var postCallReturnUntilMs = -1L
    private var callConnectedSinceMs = -1L
    private var dashboardHomeSentForCall = false

    fun step(
        nowMs: Long,
        callActive: Boolean,
        musicActive: Boolean,
        carPlayForeground: Boolean,
        topPackage: String?,
        autoReturnEnabled: Boolean,
        autoAudioRecoveryEnabled: Boolean,
        callConnected: Boolean = false,
        dashboardOnCallEnabled: Boolean = false,
    ): Decision {
        if (carPlayForeground || topPackage == selfPackage) {
            lastCarPlayForegroundMs = nowMs
            if (postCallReturnUntilMs >= 0L) postCallReturnUntilMs = -1L
        }
        if (!inCall && !callActive && musicActive) {
            lastMusicActiveMs = nowMs
        }

        val recentlyInCarPlay = carPlayForeground ||
            (lastCarPlayForegroundMs >= 0L && nowMs - lastCarPlayForegroundMs <= foregroundGraceMs)

        var bringToFront = false
        var recoverAudio = false
        var preCallMusic = false
        var sendHome = false

        if (!inCall && callActive) {
            inCall = true
            wasMusicPlayingBeforeCall = musicActive ||
                (lastMusicActiveMs >= 0L && nowMs - lastMusicActiveMs <= foregroundGraceMs)
            returnOnCall = autoReturnEnabled && (recentlyInCarPlay || isCarPhonePackage(topPackage))
            dialerVisibleSinceMs = -1L
            postCallReturnUntilMs = -1L
            callConnectedSinceMs = -1L
            dashboardHomeSentForCall = false
        }

        if (inCall && callActive) {
            val phoneUiOnTop = !carPlayForeground &&
                (isCarPhonePackage(topPackage) || isLauncherPackage(topPackage) || topPackage == null)
            if (returnOnCall && phoneUiOnTop) {
                if (dialerVisibleSinceMs < 0L) {
                    dialerVisibleSinceMs = nowMs
                } else if (nowMs - dialerVisibleSinceMs >= dialerInterceptDelayMs &&
                    (lastBringToFrontMs < 0L || nowMs - lastBringToFrontMs >= dialerInterceptCooldownMs)
                ) {
                    bringToFront = true
                    lastBringToFrontMs = nowMs
                    dialerVisibleSinceMs = -1L
                }
            } else {
                dialerVisibleSinceMs = -1L
            }

            if (dashboardOnCallEnabled && callConnected && carPlayForeground && !dashboardHomeSentForCall) {
                if (callConnectedSinceMs < 0L) {
                    callConnectedSinceMs = nowMs
                } else if (nowMs - callConnectedSinceMs >= dashboardHomeDelayMs) {
                    sendHome = true
                    dashboardHomeSentForCall = true
                }
            }

            return Decision(
                bringCarPlayToFront = bringToFront,
                sendCarPlayHome = sendHome,
            )
        }

        if (inCall && !callActive) {
            inCall = false
            dialerVisibleSinceMs = -1L
            callConnectedSinceMs = -1L
            dashboardHomeSentForCall = false
            recoverAudio = autoAudioRecoveryEnabled
            preCallMusic = wasMusicPlayingBeforeCall
            wasMusicPlayingBeforeCall = false
            if (returnOnCall) {
                postCallReturnUntilMs = nowMs + postCallWindowMs
            }
            returnOnCall = false
        }

        if (!inCall && postCallReturnUntilMs >= 0L) {
            if (nowMs > postCallReturnUntilMs || carPlayForeground || topPackage == selfPackage) {
                postCallReturnUntilMs = -1L
            } else if (isCarPhonePackage(topPackage) || isLauncherPackage(topPackage)) {
                bringToFront = true
                lastBringToFrontMs = nowMs
                postCallReturnUntilMs = -1L
            } else if (topPackage != null) {
                // User manually opened another app (e.g., HVAC / MG4Control) after the call ended.
                postCallReturnUntilMs = -1L
            }
        }

        // Some SAIC head-unit firmwares handle HFP calls in native BT firmware without updating
        // Android's AudioManager.mode or BluetoothHeadset. If CarPlay was just in the foreground
        // and the car's phone screen steals focus, return to CarPlay anyway.
        if (!inCall && !bringToFront && autoReturnEnabled && !carPlayForeground &&
            recentlyInCarPlay && isCarPhonePackage(topPackage)
        ) {
            if (dialerVisibleSinceMs < 0L) {
                dialerVisibleSinceMs = nowMs
            } else if (nowMs - dialerVisibleSinceMs >= dialerInterceptDelayMs &&
                (lastBringToFrontMs < 0L || nowMs - lastBringToFrontMs >= dialerInterceptCooldownMs)
            ) {
                bringToFront = true
                lastBringToFrontMs = nowMs
                dialerVisibleSinceMs = -1L
            }
        } else if (!inCall) {
            dialerVisibleSinceMs = -1L
        }

        return Decision(
            bringCarPlayToFront = bringToFront,
            recoverAudioAfterCall = recoverAudio,
            wasMusicPlayingBeforeCall = preCallMusic,
        )
    }

    fun reset() {
        lastCarPlayForegroundMs = -1L
        lastMusicActiveMs = -1L
        inCall = false
        returnOnCall = false
        wasMusicPlayingBeforeCall = false
        dialerVisibleSinceMs = -1L
        lastBringToFrontMs = -1L
        postCallReturnUntilMs = -1L
        callConnectedSinceMs = -1L
        dashboardHomeSentForCall = false
    }

    companion object {
        fun isCarPhonePackage(packageName: String?): Boolean {
            val pkg = packageName?.trim()?.lowercase() ?: return false
            if (pkg == "com.shihab.diplay" || pkg.startsWith("com.shihab.diplay.")) return false
            if ("btphone" in pkg ||
                "incallui" in pkg ||
                "dialer" in pkg ||
                "telecom" in pkg ||
                pkg == "com.android.phone" ||
                pkg == "com.saicmotor.hmi.bluetooth" ||
                pkg == "com.saicmotor.bluetooth"
            ) {
                return true
            }
            return "saicmotor" in pkg &&
                ("phone" in pkg || "call" in pkg || "bluetooth" in pkg || ".bt" in pkg)
        }

        fun isLauncherPackage(packageName: String?): Boolean {
            val pkg = packageName?.trim()?.lowercase() ?: return false
            return pkg == "com.saicmotor.hmi.launcher" || pkg == "com.saicmotor.launcher"
        }
    }
}

/**
 * Keeps MG4 CarPlay usable around factory Bluetooth HFP calls:
 * 1) Returns `CarPlayHostActivity` to the foreground when SAIC's dialer steals focus or stays open
 *    after a call ends.
 * 2) Recovers SAIC BT Music routing and A2DP Sink playback after HFP SCO teardown.
 */
internal class Mg4CallAndAudioMonitor(
    context: Context,
    private val isSessionActive: () -> Boolean,
    private val isHostResumed: () -> Boolean,
    private val log: (String) -> Unit,
    private val sendCarPlayHome: () -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mg4-call-recovery").apply { isDaemon = true }
    }
    private val logic = Mg4CallMonitorLogic(appContext.packageName)
    private var running = false
    @Volatile private var scoAudioActive = false
    @Volatile private var hfpClientCallHint = false
    @Volatile private var hfpClientCallConnectedHint = false
    @Volatile private var carPlayCallActive = false
    @Volatile private var carPlayCallConnected = false
    @Volatile private var headsetClientProxy: BluetoothProfile? = null

    fun onCarPlayCallState(active: Boolean, connected: Boolean) {
        if (carPlayCallActive == active && carPlayCallConnected == connected) return
        carPlayCallActive = active
        carPlayCallConnected = connected
        log("CarPlay iAP2 call state changed active=$active connected=$connected")
        if (running) handler.post { pollOnce() }
    }

    private val headsetClientListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (!running) {
                runCatching { bluetoothAdapter()?.closeProfileProxy(profile, proxy) }
                return
            }
            headsetClientProxy = proxy
            pollOnce()
        }

        override fun onServiceDisconnected(profile: Int) {
            headsetClientProxy = null
        }
    }

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED,
                ACTION_HFP_CLIENT_AUDIO_STATE_CHANGED,
                -> {
                    val state = intent.getIntExtra(
                        BluetoothProfile.EXTRA_STATE,
                        BluetoothHeadset.STATE_AUDIO_DISCONNECTED,
                    )
                    val nextSco = state == BluetoothHeadset.STATE_AUDIO_CONNECTED ||
                        state == BluetoothHeadset.STATE_AUDIO_CONNECTING ||
                        state == HFP_CLIENT_STATE_AUDIO_CONNECTED ||
                        state == HFP_CLIENT_STATE_AUDIO_CONNECTING
                    if (nextSco != scoAudioActive) {
                        scoAudioActive = nextSco
                        pollOnce()
                    }
                }
                ACTION_HFP_CLIENT_CALL_CHANGED -> {
                    val call = intent.getParcelableExtra<android.os.Parcelable>(EXTRA_HFP_CLIENT_CALL)
                    val state = call?.let {
                        runCatching { it.javaClass.getMethod("getState").invoke(it) as? Int }.getOrNull()
                    }
                    hfpClientCallHint = state != null && state in 0..5
                    hfpClientCallConnectedHint = state == 0
                    pollOnce()
                }
            }
        }
    }

    private val pollTask = object : Runnable {
        override fun run() {
            if (!running) return
            pollOnce()
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun start() {
        if (running) return
        running = true
        logic.reset()
        scoAudioActive = false
        hfpClientCallHint = false
        hfpClientCallConnectedHint = false
        carPlayCallActive = false
        carPlayCallConnected = false
        val filter = IntentFilter().apply {
            addAction(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED)
            addAction(ACTION_HFP_CLIENT_AUDIO_STATE_CHANGED)
            addAction(ACTION_HFP_CLIENT_CALL_CHANGED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(scoReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(scoReceiver, filter)
            }
        }
        runCatching {
            bluetoothAdapter()?.getProfileProxy(appContext, headsetClientListener, HEADSET_CLIENT_PROFILE)
        }
        handler.post(pollTask)
    }

    fun stop() {
        if (!running) return
        running = false
        handler.removeCallbacksAndMessages(null)
        runCatching { appContext.unregisterReceiver(scoReceiver) }
        headsetClientProxy?.let { proxy ->
            runCatching { bluetoothAdapter()?.closeProfileProxy(HEADSET_CLIENT_PROFILE, proxy) }
        }
        headsetClientProxy = null
        hfpClientCallHint = false
        hfpClientCallConnectedHint = false
        carPlayCallActive = false
        carPlayCallConnected = false
        logic.reset()
    }

    fun destroy() {
        stop()
        worker.shutdownNow()
    }

    fun refreshBluetoothAudioNow() {
        worker.execute {
            val ok = runCatching {
                VehicleIntegration.recoverBluetoothAudioAfterCall(
                    context = appContext,
                    wasPlayingBeforeCall = true,
                    resetA2dpProfile = true,
                )
            }.getOrDefault(false)
            log("Manual MG4 Bluetooth audio refresh completed ok=$ok")
        }
    }

    private fun pollOnce() {
        if (!running || !isSessionActive()) return
        val audio = appContext.getSystemService(AudioManager::class.java)
        val mode = audio?.mode ?: AudioManager.MODE_NORMAL
        val (hfpClientActive, hfpClientConnected) = activeHfpClientCallState()
        val callActive = carPlayCallActive ||
            scoAudioActive ||
            hfpClientActive ||
            hfpClientCallHint ||
            mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION
        val callConnected = carPlayCallConnected ||
            scoAudioActive ||
            hfpClientConnected ||
            hfpClientCallConnectedHint ||
            mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION
        val musicActive = audio?.isMusicActive == true ||
            runCatching { VehicleIntegration.peekBluetoothPlayState(appContext) == true }.getOrDefault(false)
        val topPkg = topActivityPackage()
        val decision = logic.step(
            nowMs = SystemClock.elapsedRealtime(),
            callActive = callActive,
            musicActive = musicActive,
            carPlayForeground = isHostResumed(),
            topPackage = topPkg,
            autoReturnEnabled = AirPlayPersistence.loadAutoReturnOnCallEnabled(appContext),
            autoAudioRecoveryEnabled = AirPlayPersistence.loadPostCallAudioRecoveryEnabled(appContext),
            callConnected = callConnected,
            dashboardOnCallEnabled = AirPlayPersistence.loadReturnDashboardOnCallEnabled(appContext),
        )
        if (decision.bringCarPlayToFront) {
            log("Returning CarPlay to front after phone UI (top=$topPkg mode=$mode call=$callActive)")
            bringCarPlayToFront()
        }
        if (decision.sendCarPlayHome) {
            log("Active call detected; sending CarPlay Home to return to Dashboard")
            worker.execute { runCatching { sendCarPlayHome() } }
        }
        if (decision.recoverAudioAfterCall) {
            val wasPlaying = decision.wasMusicPlayingBeforeCall
            log("Phone call ended; scheduling BT audio recovery wasPlaying=$wasPlaying")
            handler.postDelayed(
                {
                    if (!running || !isSessionActive()) return@postDelayed
                    worker.execute {
                        val ok = runCatching {
                            VehicleIntegration.recoverBluetoothAudioAfterCall(
                                context = appContext,
                                wasPlayingBeforeCall = wasPlaying,
                                resetA2dpProfile = false,
                            )
                        }.getOrDefault(false)
                        log("Post-call BT audio recovery completed ok=$ok")
                    }
                },
                POST_CALL_SETTLE_MS,
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun topActivityPackage(): String? = runCatching {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        am.getRunningTasks(1).firstOrNull()?.topActivity?.packageName
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun bringCarPlayToFront() {
        runCatching {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val task = am?.getRunningTasks(10)?.firstOrNull { info ->
                info.topActivity?.packageName == appContext.packageName ||
                    info.baseActivity?.packageName == appContext.packageName
            }
            if (task != null) {
                am.moveTaskToFront(task.id, 0)
            }
        }
        runCatching {
            appContext.startActivity(
                Intent(appContext, CarPlayHostActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                },
            )
        }.onFailure { error ->
            Log.w(TAG, "Could not bring CarPlay back to front", error)
        }
    }

    private fun bluetoothAdapter(): BluetoothAdapter? = runCatching {
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: BluetoothAdapter.getDefaultAdapter()
    }.getOrNull()

    @Volatile private var cachedGetCurrentCallsMethod: java.lang.reflect.Method? = null
    @Volatile private var cachedCallGetStateMethod: java.lang.reflect.Method? = null

    private fun activeHfpClientCallState(): Pair<Boolean, Boolean> {
        val proxy = headsetClientProxy ?: return false to false
        return runCatching {
            val adapter = bluetoothAdapter() ?: return false to false
            val devices = proxy.connectedDevices
            val getCurrentCalls = cachedGetCurrentCallsMethod ?: proxy.javaClass.getMethod(
                "getCurrentCalls",
                android.bluetooth.BluetoothDevice::class.java,
            ).also { cachedGetCurrentCallsMethod = it }
            val targets = if (devices.isNotEmpty()) devices else adapter.bondedDevices.orEmpty().toList()
            var anyActive = false
            var anyConnected = false
            for (device in targets) {
                val calls = getCurrentCalls.invoke(proxy, device) as? List<*> ?: continue
                for (call in calls) {
                    if (call == null) continue
                    val getState = cachedCallGetStateMethod ?: call.javaClass.getMethod("getState")
                        .also { cachedCallGetStateMethod = it }
                    val state = getState.invoke(call) as? Int ?: continue
                    if (state in 0..5) anyActive = true
                    if (state == 0) anyConnected = true
                }
            }
            anyActive to anyConnected
        }.getOrDefault(false to false)
    }

    private companion object {
        const val TAG = "DiPlay-CallMonitor"
        const val POLL_INTERVAL_MS = 500L
        const val POST_CALL_SETTLE_MS = 750L
        const val HEADSET_CLIENT_PROFILE = 16
        const val ACTION_HFP_CLIENT_AUDIO_STATE_CHANGED =
            "android.bluetooth.headsetclient.profile.action.AUDIO_STATE_CHANGED"
        const val ACTION_HFP_CLIENT_CALL_CHANGED =
            "android.bluetooth.headsetclient.profile.action.CALL_CHANGED"
        const val EXTRA_HFP_CLIENT_CALL = "android.bluetooth.headsetclient.extra.CALL"
        const val HFP_CLIENT_STATE_AUDIO_CONNECTING = 1
        const val HFP_CLIENT_STATE_AUDIO_CONNECTED = 2
    }
}
