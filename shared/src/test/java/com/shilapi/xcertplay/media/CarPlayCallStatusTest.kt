package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.iap2.body.Iap2BodyBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarPlayCallStatusTest {
    @Test
    fun parsesCallStateUpdatesForRingingActiveAndDisconnected() {
        val tracker = CarPlayCallStatus()

        val ringing = Iap2BodyBuilder.opaque(CarPlayCallStatus.CALL_STATE_UPDATE) {
            u8(2, 2)
        }.build()
        assertEquals(
            CarPlayCallStatus.State(active = true, connected = false),
            tracker.accept(ringing),
        )
        assertNull(tracker.accept(ringing))

        val active = Iap2BodyBuilder.opaque(CarPlayCallStatus.CALL_STATE_UPDATE) {
            u8(2, 4)
        }.build()
        assertEquals(
            CarPlayCallStatus.State(active = true, connected = true),
            tracker.accept(active),
        )

        val disconnected = Iap2BodyBuilder.opaque(CarPlayCallStatus.CALL_STATE_UPDATE) {
            u8(2, 0)
        }.build()
        assertEquals(
            CarPlayCallStatus.State(active = false, connected = false),
            tracker.accept(disconnected),
        )
        assertNull(tracker.clear())
    }
}
