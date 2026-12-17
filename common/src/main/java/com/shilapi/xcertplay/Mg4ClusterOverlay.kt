package com.shilapi.xcertplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayInsets
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import com.shilapi.xcertplay.hud.CarPlayRouteSummary
import com.shilapi.xcertplay.vehicle.Mg4SaicSignals
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Pure toggle logic for hiding/showing the MG4 cluster map on steering-wheel center long press. */
internal class Mg4ClusterToggleLogic(
    private val cooldownMs: Long = 800L,
) {
    var userHidden: Boolean = false
        private set
    private var lastToggleMs: Long = Long.MIN_VALUE / 2

    fun onHardkey(
        keyCode: Int,
        isDown: Boolean,
        isLongPress: Boolean,
        swcMode: Int?,
        currentTab: Int?,
        nowMs: Long,
    ): Boolean {
        if (keyCode != KEY_CENTER) return false
        if (!isLongPress || !isDown) return false
        if (swcMode != null && swcMode != SWC_MODE_CLUSTER) return false
        if (currentTab != null && currentTab != TAB_NAVIGATION) return false
        if (nowMs - lastToggleMs < cooldownMs) return false
        lastToggleMs = nowMs
        userHidden = !userHidden
        return true
    }

    companion object {
        const val KEY_CENTER = 301
        const val SWC_MODE_CLUSTER = 1
        const val TAB_NAVIGATION = 1
    }
}

/**
 * Projects CarPlay's secondary cluster stream (`STREAM_TYPE_ALT_SCREEN`) into the 260×260 px
 * central window of the MG4 DBI68/SWI68/SWI133 instrument cluster (`Display #1`, 800×480),
 * following the steering-wheel Navigation tab (`1`). Long-pressing the center joystick button (301)
 * in Window mode toggles map visibility so MG4Control modules underneath can be viewed.
 */
internal class Mg4ClusterOverlay(
    context: Context,
    private val display: Display,
    private val onSurface: (Surface?) -> Unit,
) {
    data class Placement(val x: Int, val y: Int, val side: Int)

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val toggleLogic = Mg4ClusterToggleLogic()
    private var tabExecutor: ScheduledExecutorService? = null
    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private var etaView: TextView? = null
    private var hardkeyRegistered = false
    var outputSurface: Surface? = null
        private set

    @Volatile private var streamActive = false
    @Volatile private var lastTab: Int? = null
    @Volatile private var currentRoute: CarPlayRouteSummary? = null
    private var dismissed = false

    private val hardkeyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (dismissed || intent?.action != HARDKEY_ACTION) return
            val keyCode = intent.getIntExtra("android.intent.extra.hardkey.keycode", -1)
                .takeIf { it >= 0 }
                ?: intent.getIntExtra("keycode", -1).takeIf { it >= 0 }
                ?: intent.getIntExtra("keyCode", -1).takeIf { it >= 0 }
                ?: return
            if (keyCode != Mg4ClusterToggleLogic.KEY_CENTER) return
            val isDown = intent.getBooleanExtra("android.intent.extra.hardkey.down", false) ||
                intent.getBooleanExtra("down", false)
            val isLong = intent.getBooleanExtra("android.intent.extra.hardkey.longpress", false) ||
                intent.getBooleanExtra("longpress", false)
            if (!isLong || !isDown) return
            val executor = tabExecutor ?: return
            executor.execute {
                if (dismissed) return@execute
                val swcMode = runCatching { Mg4SaicSignals.readSwcFocusMode(appContext) }.getOrNull()
                val tab = runCatching { Mg4SaicSignals.readClusterTab(appContext) }.getOrNull() ?: lastTab
                val changed = toggleLogic.onHardkey(
                    keyCode = keyCode,
                    isDown = isDown,
                    isLongPress = isLong,
                    swcMode = swcMode,
                    currentTab = tab,
                    nowMs = SystemClock.elapsedRealtime(),
                )
                if (changed) {
                    Log.i(TAG, "MG4 cluster map toggled userHidden=${toggleLogic.userHidden} (key=$keyCode mode=$swcMode tab=$tab)")
                    mainHandler.post { updateVisibility() }
                }
            }
        }
    }

    fun show(): Boolean {
        if (rootView != null || dismissed) return rootView != null
        val size = sizeOf(display)
        if (size.x <= 0 || size.y <= 0) return false
        val place = placement(size.x, size.y)
        val displayContext = appContext.createDisplayContext(display)
        val wm = displayContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false

        val textureView = TextureView(displayContext).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                    texture.setDefaultBufferSize(STREAM_SIZE_PX, STREAM_SIZE_PX)
                    val surface = Surface(texture)
                    outputSurface = surface
                    onSurface(surface)
                }

                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit

                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                    onSurface(null)
                    outputSurface?.release()
                    outputSurface = null
                    return true
                }
            }
        }
        val etaLabel = TextView(displayContext).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxWidth = (place.side - 12).coerceAtLeast(120)
            setPadding(10, 4, 10, 4)
            background = GradientDrawable().apply {
                setColor(Color.argb(210, 12, 18, 26))
                cornerRadius = 14f
            }
            visibility = View.GONE
        }
        val etaParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply {
            bottomMargin = 6
        }
        val root = FrameLayout(displayContext).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            addView(textureView, FrameLayout.LayoutParams(place.side, place.side))
            addView(etaLabel, etaParams)
        }
        val params = WindowManager.LayoutParams(
            place.side,
            place.side,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = place.x
            y = place.y
        }
        return runCatching {
            wm.addView(root, params)
            windowManager = wm
            rootView = root
            etaView = etaLabel
            registerHardkeyReceiver()
            startTabPolling()
            updateEtaView()
            updateVisibility()
            Log.i(TAG, "MG4 cluster overlay attached display=${display.displayId} place=$place")
            true
        }.onFailure { error ->
            Log.w(TAG, "Failed to attach MG4 cluster overlay", error)
        }.getOrDefault(false)
    }

    fun setStreamActive(active: Boolean) {
        if (streamActive == active) return
        streamActive = active
        mainHandler.post { updateVisibility() }
    }

    fun updateRouteSummary(summary: CarPlayRouteSummary?) {
        if (currentRoute == summary) return
        currentRoute = summary
        mainHandler.post { updateEtaView() }
    }

    fun dismiss() {
        if (dismissed) return
        dismissed = true
        unregisterHardkeyReceiver()
        tabExecutor?.shutdownNow()
        tabExecutor = null
        mainHandler.removeCallbacksAndMessages(null)
        rootView?.let { view ->
            runCatching { windowManager?.removeViewImmediate(view) }
        }
        rootView = null
        etaView = null
        windowManager = null
        outputSurface?.let { surface ->
            onSurface(null)
            runCatching { surface.release() }
        }
        outputSurface = null
    }

    @Volatile private var arrivalText: String? = null
    @Volatile private var fallbackRoute: CarPlayRouteSummary? = null

    /** ABRP-computed arrival charge (and optional ABRP ETA fallback), shown in the cluster pill. */
    fun updateArrivalSoc(text: String?, fallbackSummary: CarPlayRouteSummary? = null) {
        arrivalText = text
        fallbackRoute = fallbackSummary
        mainHandler.post { updateEtaView() }
    }

    private fun updateEtaView() {
        val view = etaView ?: return
        val eta = formatEtaText(currentRoute ?: fallbackRoute, System.currentTimeMillis())
        val arrival = arrivalText
        val text = when {
            eta != null && arrival != null -> "$eta · $arrival"
            eta != null -> eta
            else -> arrival
        }
        if (text == null) {
            view.visibility = View.GONE
        } else {
            view.text = text
            view.visibility = View.VISIBLE
        }
    }

    private fun registerHardkeyReceiver() {
        if (hardkeyRegistered) return
        val filter = IntentFilter(HARDKEY_ACTION)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(hardkeyReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(hardkeyReceiver, filter)
            }
            hardkeyRegistered = true
        }.onFailure { error ->
            Log.w(TAG, "Could not register hardkey receiver", error)
        }
    }

    private fun unregisterHardkeyReceiver() {
        if (!hardkeyRegistered) return
        runCatching { appContext.unregisterReceiver(hardkeyReceiver) }
        hardkeyRegistered = false
    }

    private fun startTabPolling() {
        if (tabExecutor != null) return
        val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "mg4-cluster-tab").apply { isDaemon = true }
        }
        tabExecutor = executor
        executor.scheduleWithFixedDelay(
            {
                if (dismissed) return@scheduleWithFixedDelay
                val tab = runCatching { Mg4SaicSignals.readClusterTab(appContext) }.getOrNull()
                if (tab != lastTab) {
                    lastTab = tab
                    mainHandler.post { updateVisibility() }
                }
            },
            0L,
            TAB_POLL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun updateVisibility() {
        val view = rootView ?: return
        val tab = lastTab
        val visible = !dismissed && streamActive && !toggleLogic.userHidden && (tab == null || tab == TAB_NAVIGATION)
        view.visibility = if (visible) View.VISIBLE else View.GONE
    }

    companion object {
        const val TAG = "DiPlay-MG4-Cluster"
        const val STREAM_SIZE_PX = 400
        private const val HARDKEY_ACTION = "com.saic.keyevent.hardkey.report"
        private const val SIDE_PX = 260
        private const val OFFSET_X_PX = 424
        private const val OFFSET_Y_PX = 32
        private const val TAB_NAVIGATION = 1
        private const val TAB_POLL_MS = 350L
        private const val DISPLAY_TYPE_VIRTUAL = 5

        fun isSupported(): Boolean = Mg4SaicSignals.isSwi68Family()

        fun findDisplay(context: Context): Display? {
            val dm = context.getSystemService(DisplayManager::class.java) ?: return null
            val displays = runCatching { dm.displays.toList() }.getOrDefault(emptyList())
            displays.firstOrNull { it.displayId == 1 }?.let { d ->
                if (displayType(d) != DISPLAY_TYPE_VIRTUAL) return d
            }
            return displays.firstOrNull { d ->
                d.displayId != Display.DEFAULT_DISPLAY && displayType(d) != DISPLAY_TYPE_VIRTUAL
            }
        }

        fun placement(width: Int, height: Int): Placement {
            val side = minOf(SIDE_PX, width, height).coerceAtLeast(0)
            val x = if (width >= OFFSET_X_PX + side) {
                OFFSET_X_PX + (width - OFFSET_X_PX - side) / 2
            } else {
                (width - side) / 2
            }
            val y = if (height >= OFFSET_Y_PX + side) {
                OFFSET_Y_PX + (height - OFFSET_Y_PX - side) / 2
            } else {
                (height - side) / 2
            }
            return Placement(x = x, y = y, side = side)
        }

        fun streamConfig(): AirPlayDisplayConfig = AirPlayDisplayConfig(
            widthPixels = STREAM_SIZE_PX,
            heightPixels = STREAM_SIZE_PX,
            widthPhysicalMm = 80,
            heightPhysicalMm = 80,
            fps = 30,
            primaryInputDevice = 0,
            features = 0,
            initialUrl = CarPlayClusterDisplay.Content.INSTRUMENTS.url,
            safeArea = AirPlayInsets(top = 48, bottom = 48, left = 48, right = 48),
            safeAreaDrawOutside = true,
        )

        fun sizeOf(display: Display): Point = Point().also {
            @Suppress("DEPRECATION")
            display.getRealSize(it)
        }

        fun formatEtaText(summary: CarPlayRouteSummary?, nowWallMs: Long): String? {
            if (summary == null || !summary.hasEta) return null
            val remSec = when {
                summary.remainingSeconds != null && summary.remainingSeconds!! > 0L ->
                    summary.remainingSeconds!!
                summary.arrivalEpochSeconds != null && summary.arrivalEpochSeconds!! > 0L ->
                    ((summary.arrivalEpochSeconds!! * 1_000L - nowWallMs) / 1_000L).coerceAtLeast(0L)
                else -> return null
            }
            val totalMin = if (remSec == 0L) 0L else ((remSec + 30L) / 60L).coerceAtLeast(1L)
            val durStr = when {
                totalMin < 60L -> "$totalMin dk"
                totalMin % 60L == 0L -> "${totalMin / 60L} sa"
                else -> "${totalMin / 60L} sa ${totalMin % 60L} dk"
            }
            val meters = summary.remainingMeters?.takeIf { it > 0L } ?: return durStr
            val distStr = when {
                meters < 1_000L -> "$meters m"
                meters < 10_000L -> String.format(Locale.US, "%.1f km", meters / 1_000.0)
                else -> "${(meters / 1_000.0).roundToInt()} km"
            }
            return "$durStr · $distStr"
        }

        private fun displayType(display: Display): Int? = runCatching {
            Display::class.java.getMethod("getType").invoke(display) as? Int
        }.getOrNull()
    }
}
