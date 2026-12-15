package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.iap2.message.Iap2Messages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarPlayCallStatusTest {
    @Test
    fun parsesCallStateUpdatesForRingingActiveAndDisconnected() {
        val tracker = CarPlayCallStatus()

        val ringing = Iap2Messages.buildRaw(CarPlayCallStatus.CALL_STATE_UPDATE) {
            u8(2, 2)
        }
        assertEquals(
            CarPlayCallStatus.State(active = true, connected = false),
            tracker.accept(ringing),
        )
        assertNull(tracker.accept(ringing))

        val active = Iap2Messages.buildRaw(CarPlayCallStatus.CALL_STATE_UPDATE) {
            u8(2, 4)
        }
        assertEquals(
            CarPlayCallStatus.State(active = true, connected = true),
            tracker.accept(active),
        )

        val disconnected = Iap2Messages.buildRaw(CarPlayCallStatus.CALL_STATE_UPDATE) {
            u8(2, 0)
        }
        assertEquals(
            CarPlayCallStatus.State(active = false, connected = false),
            tracker.accept(disconnected),
        )
        assertNull(tracker.clear())
    }
}
