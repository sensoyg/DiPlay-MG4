package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.view.MotionEvent
import kotlin.math.abs

/**
 * Sends commands to MG4Control's External API (`com.mg4.control.action.EXECUTE`).
 * Requires "External API" (Harici API) to be enabled in MG4Control's Advanced Settings.
 */
object Mg4ControlBridge {
    const val ACTION_EXECUTE = "com.mg4.control.action.EXECUTE"
    const val EXTRA_ACTION = "action"
    const val ACTION_HVAC_POPUP = "HVAC_POPUP"
    val PACKAGES = listOf("com.mg4.control", "com.mg4.control.offline")

    fun buildHvacPopupIntent(packageName: String): Intent =
        Intent(ACTION_EXECUTE).apply {
            setPackage(packageName)
            putExtra(EXTRA_ACTION, ACTION_HVAC_POPUP)
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }

    fun installedPackages(context: Context): List<String> {
        val pm = context.packageManager
        return PACKAGES.filter { pkg ->
            runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
        }
    }

    fun openHvacPopup(context: Context): Boolean {
        val installed = installedPackages(context)
        if (installed.isEmpty()) return false
        for (pkg in installed) {
            runCatching { context.sendBroadcast(buildHvacPopupIntent(pkg)) }
        }
        return true
    }
}

/**
 * Tracks an invisible top-edge touch/swipe-down gesture over the CarPlay surface:
 * - Tapping in the very top strip (`y <= tapZonePx`) opens MG4Control's HVAC popup.
 * - Swiping down from the top edge (`y <= swipeZonePx`, `deltaY >= swipeDistancePx`)
 *   cancels the CarPlay touch and opens MG4Control's HVAC popup, while normal taps
 *   between `tapZonePx..swipeZonePx` still pass through to CarPlay.
 */
class TopEdgeHvacGesture(
    private val tapZonePx: Float,
    private val swipeZonePx: Float,
    private val swipeDistancePx: Float,
    private val tapSlopPx: Float,
) {
    enum class Result {
        /** Forward this touch event to CarPlay normally. */
        PASS_THROUGH,
        /** Swallow this event (waiting to see if top-edge tap/swipe completes). */
        CONSUME,
        /** Trigger MG4Control HVAC popup and cancel any forwarded CarPlay touch. */
        TRIGGER_HVAC,
    }

    private var tracking = false
    private var inTapZone = false
    private var triggered = false
    private var startX = 0f
    private var startY = 0f

    fun onTouch(actionMasked: Int, pointerCount: Int, x: Float, y: Float): Result {
        if (pointerCount > 1) {
            reset()
            return Result.PASS_THROUGH
        }
        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                triggered = false
                if (y <= swipeZonePx) {
                    tracking = true
                    inTapZone = y <= tapZonePx
                    startX = x
                    startY = y
                    return if (inTapZone) Result.CONSUME else Result.PASS_THROUGH
                }
                tracking = false
                inTapZone = false
                return Result.PASS_THROUGH
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return Result.PASS_THROUGH
                if (triggered) return Result.CONSUME
                val dx = abs(x - startX)
                val dy = y - startY
                if (dy >= swipeDistancePx && dy > dx * 1.3f) {
                    triggered = true
                    return Result.TRIGGER_HVAC
                }
                return if (inTapZone) Result.CONSUME else Result.PASS_THROUGH
            }
            MotionEvent.ACTION_UP -> {
                if (!tracking) return Result.PASS_THROUGH
                val wasTapZone = inTapZone
                val wasTriggered = triggered
                val dx = abs(x - startX)
                val dy = abs(y - startY)
                reset()
                if (wasTriggered) return Result.CONSUME
                if (wasTapZone && dx <= tapSlopPx && dy <= tapSlopPx) {
                    return Result.TRIGGER_HVAC
                }
                return if (wasTapZone) Result.CONSUME else Result.PASS_THROUGH
            }
            MotionEvent.ACTION_CANCEL -> {
                val wasTapZone = inTapZone
                reset()
                return if (wasTapZone) Result.CONSUME else Result.PASS_THROUGH
            }
            else -> return Result.PASS_THROUGH
        }
    }

    fun reset() {
        tracking = false
        inTapZone = false
        triggered = false
    }
}
