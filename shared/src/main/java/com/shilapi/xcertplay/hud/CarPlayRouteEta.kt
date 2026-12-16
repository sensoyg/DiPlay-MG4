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

/**
 * Tracks active CarPlay route ETA and remaining distance updates from iAP2 `0x5201`
 * without requiring maneuver entries (so apps that only report ETA/distance still display).
 */
class CarPlayRouteEtaTracker(private val nanoTime: () -> Long = System::nanoTime) {
    private var routeActive = false
    private var arrivalEpochSeconds: Long? = null
    private var remainingSeconds: Long? = null
    private var remainingMeters: Long? = null
    private var lastUpdateNs: Long? = null

    var current: CarPlayRouteSummary? = null
        private set

    fun accept(frame: Iap2Frame): Pair<Boolean, CarPlayRouteSummary?> {
        if (frame.messageId != BydHudRouteState.ROUTE_GUIDANCE_UPDATE) return false to current
        val data = frame.payload
        if (!validTlvs(data)) return false to current

        var state: Int? = null
        var arrival: Long? = null
        var remSec: Long? = null
        var remMeters: Long? = null

        var offset = 0
        while (offset < data.size) {
            val length = u16(data, offset)
            val type = u16(data, offset + 2)
            val value = offset + TLV_HEADER_BYTES
            val valueLength = length - TLV_HEADER_BYTES
            when {
                type == 0x01 && valueLength >= 1 -> state = data[value].toInt() and 0xff
                type == 0x05 && valueLength >= 8 -> arrival = u64(data, value).takeIf { it > 0L }
                type == 0x06 && valueLength >= 8 -> remSec = u64(data, value).takeIf { it >= 0L }
                type == 0x07 && valueLength >= 4 -> remMeters = u32(data, value)
            }
            offset += length
        }

        if (state == 0 || state == 2) {
            val prev = current
            clearState()
            return (prev != null) to null
        }

        lastUpdateNs = nanoTime()
        if (state != null) routeActive = true
        if (arrival != null) {
            arrivalEpochSeconds = arrival
            routeActive = true
        }
        if (remSec != null) {
            remainingSeconds = remSec
            routeActive = true
        }
        if (remMeters != null) remainingMeters = remMeters

        val next = if (routeActive) {
            CarPlayRouteSummary(
                arrivalEpochSeconds = arrivalEpochSeconds,
                remainingSeconds = remainingSeconds,
                remainingMeters = remainingMeters,
            ).takeIf { it.hasEta }
        } else {
            null
        }
        if (next == current) return false to current
        current = next
        return true to next
    }

    fun clear(): CarPlayRouteSummary? {
        clearState()
        if (current == null) return null
        current = null
        return null
    }

    private fun clearState() {
        routeActive = false
        arrivalEpochSeconds = null
        remainingSeconds = null
        remainingMeters = null
        lastUpdateNs = null
    }

    private fun validTlvs(data: ByteArray): Boolean {
        var offset = 0
        while (offset < data.size) {
            if (offset + TLV_HEADER_BYTES > data.size) return false
            val length = u16(data, offset)
            if (length < TLV_HEADER_BYTES || length > data.size - offset) return false
            offset += length
        }
        return offset == data.size
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xff) shl 8) or (data[offset + 1].toInt() and 0xff)

    private fun u32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xff) shl 24) or
            ((data[offset + 1].toLong() and 0xff) shl 16) or
            ((data[offset + 2].toLong() and 0xff) shl 8) or
            (data[offset + 3].toLong() and 0xff)

    private fun u64(data: ByteArray, offset: Int): Long =
        (u32(data, offset) shl 32) or u32(data, offset + 4)

    companion object {
        private const val TLV_HEADER_BYTES = 4
    }
}
