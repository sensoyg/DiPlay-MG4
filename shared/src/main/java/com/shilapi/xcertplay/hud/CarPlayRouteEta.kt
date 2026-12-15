package com.shilapi.xcertplay.hud

import com.shilapi.xcertplay.iap2.wire.Iap2Frame

/** Public route ETA/distance snapshot extracted from iAP2 RouteGuidanceUpdate (0x5201). */
data class CarPlayRouteSummary(
    val arrivalEpochSeconds: Long? = null,
    val remainingSeconds: Long? = null,
    val remainingMeters: Long? = null,
) {
    val hasEta: Boolean
        get() = (arrivalEpochSeconds != null && arrivalEpochSeconds > 0L) ||
            (remainingSeconds != null && remainingSeconds > 0L)
}

/** Tracks active CarPlay route ETA updates without interfering with BYD HUD/cluster outputs. */
class CarPlayRouteEtaTracker(nanoTime: () -> Long = System::nanoTime) {
    private val route = BydHudRouteState(nanoTime)
    var current: CarPlayRouteSummary? = null
        private set

    fun accept(frame: Iap2Frame): Pair<Boolean, CarPlayRouteSummary?> {
        val change = route.accept(frame.messageId, frame.payload)
        if (change == BydHudRouteChange.NONE) return false to current
        val next = if (change == BydHudRouteChange.CLEAR) {
            null
        } else {
            val apple = route.currentApple()
            val summary = if (apple != null) {
                CarPlayRouteSummary(
                    arrivalEpochSeconds = apple.arrivalEpochSeconds,
                    remainingSeconds = apple.remainingSeconds,
                    remainingMeters = apple.remainingMeters,
                )
            } else {
                null
            }
            summary?.takeIf { it.hasEta }
        }
        if (next == current) return false to current
        current = next
        return true to next
    }

    fun clear(): CarPlayRouteSummary? {
        route.clear()
        if (current == null) return null
        current = null
        return null
    }
}
