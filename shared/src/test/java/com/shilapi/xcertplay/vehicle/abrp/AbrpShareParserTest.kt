package com.shilapi.xcertplay.vehicle.abrp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AbrpShareParserTest {
    private fun check(url: String, lat: Double, lon: Double) {
        val c = AbrpShareParser.coordinatesFromUrl(url)
        assertNotNull(url, c)
        assertEquals(lat, c!!.first, 1e-6)
        assertEquals(lon, c.second, 1e-6)
    }

    @Test fun google() {
        check("https://www.google.com/maps/place/Cafe/@41.0100,28.9700,17z/data=!3m1!4b1!4m6!3m5!1s0x0:0x1!8m2!3d41.0082!4d28.9784", 41.0082, 28.9784)
        check("https://www.google.com/maps/search/?api=1&query=41.0082,28.9784", 41.0082, 28.9784)
        check("https://consent.google.com/m?continue=https://www.google.com/maps/place/X/@40.5,29.5,15z/data%3D!3d40.51!4d29.52&gl=TR", 40.51, 29.52)
    }

    @Test fun apple() {
        check("https://maps.apple.com/place?address=Istanbul&coordinate=41.0082,28.9784&name=Foo", 41.0082, 28.9784)
        check("https://maps.apple.com/?ll=41.0082%2C28.9784&q=Foo", 41.0082, 28.9784)
    }

    @Test fun yandex() {
        check("https://yandex.com/maps/11508/istanbul/?ll=28.9784%2C41.0082&z=16&whatshere%5Bpoint%5D=28.9784%2C41.0082", 41.0082, 28.9784)
        check("https://yandex.com.tr/maps/?rtext=40.1,29.1~41.0082,28.9784", 41.0082, 28.9784)
        check("https://yandex.com/maps/?pt=28.9784,41.0082&z=14", 41.0082, 28.9784)
    }

    @Test fun noCoordinates() {
        assertNull(AbrpShareParser.coordinatesFromUrl("https://maps.app.goo.gl/abc123"))
    }

    @Test fun firstUrl() {
        assertEquals("https://maps.app.goo.gl/abc", AbrpShareParser.firstUrl("Cafe\nhttps://maps.app.goo.gl/abc."))
    }
}
