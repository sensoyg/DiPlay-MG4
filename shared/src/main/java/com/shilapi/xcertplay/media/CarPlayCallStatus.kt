package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.iap2.body.Iap2BodyReader
import com.shilapi.xcertplay.iap2.wire.Iap2Frame

/**
 * Tracks whether the iPhone reports an active or connected call (cellular or CallKit/VoIP such as
 * WhatsApp) via iAP2 CallStateUpdate (0x4155), which DiPlay already subscribes to.
 */
class CarPlayCallStatus {
    data class State(
        val active: Boolean = false,
        val connected: Boolean = false,
    )

    var state = State()
        private set

    /** Returns the updated [State] when [frame] changed it, otherwise null. */
    fun accept(frame: Iap2Frame): State? {
        if (frame.messageId != CALL_STATE_UPDATE) return null
        val callStatus = runCatching {
            Iap2BodyReader.of(frame).optionalU8(PARAM_STATUS)
        }.getOrNull() ?: return null
        val next = State(
            active = callStatus in STATUS_SENDING..STATUS_HELD,
            connected = callStatus == STATUS_ACTIVE,
        )
        if (next == state) return null
        state = next
        return next
    }

    /** Clears call state when the CarPlay session ends. */
    fun clear(): State? {
        if (!state.active && !state.connected) return null
        state = State()
        return state
    }

    companion object {
        const val CALL_STATE_UPDATE = 0x4155
        private const val PARAM_STATUS = 2
        private const val STATUS_SENDING = 1
        private const val STATUS_ACTIVE = 4
        private const val STATUS_HELD = 5
    }
}
