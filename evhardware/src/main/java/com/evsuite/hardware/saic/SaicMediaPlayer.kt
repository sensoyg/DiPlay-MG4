package com.evsuite.hardware.saic

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import android.view.KeyEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Best-effort SAIC media player bridge for `CarPlayController` and post-call audio recovery.
 *
 * Supports the SWI68 / DBI68 `com.saicmotor.service.media.MediaService` binders (`BT_MUSIC_ACTION`,
 * `PLAY_STATUS_ACTION`) as well as standard Android `MediaSession` (`com.android.bluetooth`) and
 * HFP SCO / A2DP Sink cleanup on Android 9 head units.
 */
object SaicMediaPlayer {
    private const val TAG = "EVHardware-Media"
    private const val MEDIA_PKG_OLD = "com.saicmotor.service.media"
    private const val MEDIA_CLS_OLD = "com.saicmotor.service.media.MediaService"
    private const val ACT_BT_OLD = "com.saicmotor.service.media.BT_MUSIC_ACTION"
    private const val DESC_BT_OLD = "com.saicmotor.sdk.media.IBtMusicBinderInterface"
    private const val ACT_STATUS_OLD = "com.saicmotor.service.media.PLAY_STATUS_ACTION"
    private const val DESC_STATUS_OLD = "com.saicmotor.sdk.media.IPlayStatusBinderInterface"
    private const val TX_BT_PAUSE = 1
    private const val TX_BT_PLAY = 2
    private const val TX_BT_PLAY_STATE = 0x9
    private const val TX_STATUS_CURRENT_SOURCE = 0x9
    private const val SRC_BT = 5
    private const val BLUETOOTH_PROFILE_A2DP_SINK = 11
    private const val A2DP_PULSE_DELAY_MS = 400L
    private const val A2DP_RECONNECT_DELAY_MS = 1_200L

    @Volatile private var appContext: Context? = null
    private val binders = ConcurrentHashMap<String, IBinder>()
    private val connections = ConcurrentHashMap<String, ServiceConnection>()

    fun connect(context: Context) {
        val app = context.applicationContext
        appContext = app
        ensureBound(app, ACT_BT_OLD)
        ensureBound(app, ACT_STATUS_OLD)
    }

    fun playPause(): Boolean {
        val ctx = appContext ?: return false
        val audio = ctx.getSystemService(AudioManager::class.java)
        if (audio?.isMusicActive == true) return true
        return sendBluetoothPlay(ctx)
    }

    /** Ensures SAIC SWI68/DBI68 is on BT Music (`SRC_BT = 5`) and resumes if idle. */
    fun ensureBluetoothMusicActive(context: Context? = appContext): Boolean {
        val ctx = context?.applicationContext ?: appContext ?: return false
        appContext = ctx
        connect(ctx)
        val source = currentMediaSource(ctx)
        val btPlaying = bluetoothPlayState(ctx)
        val audio = ctx.getSystemService(AudioManager::class.java)
        if (source == SRC_BT && (btPlaying == true || audio?.isMusicActive == true)) {
            return true
        }
        return sendBluetoothPlay(ctx)
    }

    /** Returns SAIC current source code (`5` = Bluetooth), or `null` when unavailable. */
    fun currentMediaSource(context: Context? = appContext): Int? {
        val ctx = context?.applicationContext ?: return null
        val binder = waitForBinder(ctx, ACT_STATUS_OLD) ?: return null
        return readBinderInt(binder, DESC_STATUS_OLD, TX_STATUS_CURRENT_SOURCE)
    }

    /** Non-blocking playback state check for UI/polling threads (uses cached binder or MediaSession). */
    fun peekBluetoothPlayState(context: Context? = appContext): Boolean? {
        val ctx = context?.applicationContext ?: return null
        val cachedBinder = binders[ACT_BT_OLD]?.takeIf { it.isBinderAlive }
        if (cachedBinder != null) {
            readBinderInt(cachedBinder, DESC_BT_OLD, TX_BT_PLAY_STATE)?.let { return it != 0 }
        }
        ensureBound(ctx, ACT_BT_OLD)
        return runCatching {
            val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            val bt = msm?.getActiveSessions(null)?.firstOrNull { it.packageName == "com.android.bluetooth" }
            bt?.playbackState?.state == PlaybackState.STATE_PLAYING
        }.getOrNull()
    }

    /** Returns whether Bluetooth music is currently playing according to SAIC or MediaSession. */
    fun bluetoothPlayState(context: Context? = appContext): Boolean? {
        val ctx = context?.applicationContext ?: return null
        val saicState = waitForBinder(ctx, ACT_BT_OLD, timeoutMs = 400L)?.let { binder ->
            readBinderInt(binder, DESC_BT_OLD, TX_BT_PLAY_STATE)?.let { it != 0 }
        }
        if (saicState != null) return saicState
        return runCatching {
            val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            val bt = msm?.getActiveSessions(null)?.firstOrNull { it.packageName == "com.android.bluetooth" }
            bt?.playbackState?.state == PlaybackState.STATE_PLAYING
        }.getOrNull()
    }

    fun sendBluetoothPlay(context: Context? = appContext): Boolean {
        val ctx = context?.applicationContext ?: appContext ?: return false
        appContext = ctx
        val saicSwitched = transactBinder(waitForBinder(ctx, ACT_BT_OLD), DESC_BT_OLD, TX_BT_PLAY)
        val sessionPlayed = controlBluetoothSession(ctx, play = true)
        if (saicSwitched || sessionPlayed) return true
        val audio = ctx.getSystemService(AudioManager::class.java) ?: return false
        return runCatching {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
            true
        }.getOrDefault(false)
    }

    fun sendBluetoothPause(context: Context? = appContext): Boolean {
        val ctx = context?.applicationContext ?: appContext ?: return false
        appContext = ctx
        val saicPaused = transactBinder(waitForBinder(ctx, ACT_BT_OLD), DESC_BT_OLD, TX_BT_PAUSE)
        val sessionPaused = controlBluetoothSession(ctx, play = false)
        return saicPaused || sessionPaused
    }

    /**
     * Recovers Bluetooth A2DP music after an HFP phone call on MG4 Android 9 (MT2712).
     *
     * Clears dangling SCO audio routes, switches SAIC's audio source back to BT Music, and
     * pulses playback (`pause -> play`) when music was active or interrupted so A2DP Sink
     * re-synchronizes without requiring a CarPlay disconnect.
     */
    fun recoverBluetoothAudioAfterCall(
        context: Context,
        wasPlayingBeforeCall: Boolean,
        resetA2dpProfile: Boolean = false,
    ): Boolean {
        val ctx = context.applicationContext
        appContext = ctx
        connect(ctx)
        val audio = ctx.getSystemService(AudioManager::class.java)
        clearDanglingSco(ctx, audio)

        val currentSource = currentMediaSource(ctx)
        val currentlyPlaying = bluetoothPlayState(ctx) == true || audio?.isMusicActive == true
        Log.i(
            TAG,
            "post-call BT recovery: source=$currentSource wasPlaying=$wasPlayingBeforeCall " +
                "currentlyPlaying=$currentlyPlaying resetA2dp=$resetA2dpProfile",
        )

        if (resetA2dpProfile) {
            softReconnectA2dpSink(ctx)
        }

        if (currentSource != null && currentSource != SRC_BT) {
            sendBluetoothPlay(ctx)
        }

        if (wasPlayingBeforeCall || currentlyPlaying || resetA2dpProfile) {
            sendBluetoothPause(ctx)
            runCatching { Thread.sleep(A2DP_PULSE_DELAY_MS) }
            return sendBluetoothPlay(ctx)
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun clearDanglingSco(context: Context, audio: AudioManager?) {
        if (audio != null && audio.mode == AudioManager.MODE_NORMAL) {
            runCatching {
                @Suppress("DEPRECATION")
                if (audio.isBluetoothScoOn) {
                    audio.isBluetoothScoOn = false
                }
                audio.stopBluetoothSco()
            }.onFailure {
                Log.w(TAG, "stopBluetoothSco failed: ${it.javaClass.simpleName}")
            }
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return
        if (!adapter.isEnabled) return
        val latch = CountDownLatch(1)
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                try {
                    val headset = proxy as? BluetoothHeadset
                    val connected = runCatching { proxy.connectedDevices }.getOrNull().orEmpty()
                    val stuckAudio = headset != null && connected.any { device ->
                        runCatching { headset.isAudioConnected(device) }.getOrDefault(false)
                    }
                    if (stuckAudio) {
                        val disconnected = runCatching {
                            BluetoothHeadset::class.java.getMethod("disconnectAudio").invoke(proxy)
                        }.getOrNull()
                        Log.i(TAG, "disconnected lingering HFP SCO audio result=$disconnected")
                    }
                } finally {
                    adapter.closeProfileProxy(profile, proxy)
                    latch.countDown()
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                latch.countDown()
            }
        }
        if (adapter.getProfileProxy(context, listener, BluetoothProfile.HEADSET)) {
            runCatching { latch.await(1_500L, TimeUnit.MILLISECONDS) }
        }
    }

    private fun softReconnectA2dpSink(context: Context) {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return
        if (!adapter.isEnabled) return
        if (bounceProfile(context, adapter, BLUETOOTH_PROFILE_A2DP_SINK)) return
        bounceProfile(context, adapter, BluetoothProfile.A2DP)
    }

    @SuppressLint("MissingPermission")
    private fun bounceProfile(context: Context, adapter: BluetoothAdapter, profileId: Int): Boolean {
        val latch = CountDownLatch(1)
        var bounced = false
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                try {
                    val devices = runCatching { proxy.connectedDevices }.getOrNull().orEmpty()
                    if (devices.isNotEmpty()) {
                        val disconnect = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                        val connect = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                        for (device in devices) {
                            runCatching { disconnect.invoke(proxy, device) }
                        }
                        runCatching { Thread.sleep(A2DP_RECONNECT_DELAY_MS) }
                        for (device in devices) {
                            runCatching { connect.invoke(proxy, device) }
                        }
                        bounced = true
                        Log.i(TAG, "bounced BT profile=$profileId for ${devices.size} device(s)")
                    }
                } catch (error: Throwable) {
                    Log.w(TAG, "BT profile=$profileId bounce unavailable: ${error.javaClass.simpleName}")
                } finally {
                    adapter.closeProfileProxy(profile, proxy)
                    latch.countDown()
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                latch.countDown()
            }
        }
        if (!adapter.getProfileProxy(context, listener, profileId)) return false
        runCatching { latch.await(3_000L, TimeUnit.MILLISECONDS) }
        return bounced
    }

    private fun controlBluetoothSession(context: Context, play: Boolean): Boolean = runCatching {
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        val bt = msm?.getActiveSessions(null)?.firstOrNull { it.packageName == "com.android.bluetooth" }
            ?: return@runCatching false
        val state = bt.playbackState?.state
        if (play) {
            if (state != PlaybackState.STATE_PLAYING) bt.transportControls.play()
        } else {
            bt.transportControls.pause()
        }
        true
    }.getOrDefault(false)

    private fun ensureBound(context: Context, action: String) {
        if (binders[action]?.isBinderAlive == true) return
        if (connections.containsKey(action)) return
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service != null) binders[action] = service
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                binders.remove(action)
            }
        }
        connections[action] = conn
        val bound = runCatching {
            context.bindService(
                Intent(action).setClassName(MEDIA_PKG_OLD, MEDIA_CLS_OLD),
                conn,
                Context.BIND_AUTO_CREATE,
            )
        }.getOrDefault(false)
        if (!bound) {
            connections.remove(action)
        }
    }

    private fun waitForBinder(context: Context, action: String, timeoutMs: Long = 800L): IBinder? {
        ensureBound(context, action)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val binder = binders[action]
            if (binder != null && binder.isBinderAlive) return binder
            runCatching { Thread.sleep(40L) }
        }
        return binders[action]?.takeIf { it.isBinderAlive }
    }

    private fun transactBinder(binder: IBinder?, descriptor: String, code: Int): Boolean {
        if (binder == null || !binder.isBinderAlive) return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(descriptor)
            val ok = binder.transact(code, data, reply, 0)
            reply.readException()
            ok
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun readBinderInt(binder: IBinder, descriptor: String, code: Int): Int? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(descriptor)
            binder.transact(code, data, reply, 0)
            reply.readException()
            reply.readInt()
        } catch (_: Throwable) {
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
