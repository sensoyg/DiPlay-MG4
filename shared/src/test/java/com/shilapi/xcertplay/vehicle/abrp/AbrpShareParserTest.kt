package com.shilapi.xcertplay.vehicle.abrp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AbrpShareParserTest {
    private fun check(url: String, lat: Double, lon: Double) {
        val c = AbrpShareParser.coordinatesFromUrl(url)
        assertNotNull(url, c)
        assertEquals(lat, c!!.first, 1e-6)
        assertEquals(lon, c.second, 1e-6)
    }

    @Test
    fun googlePlaceAndConsentUrls() {
        check(
            "https://www.google.com/maps/place/Cafe/@41.0100,28.9700,17z/data=!3m1!4b1!4m6!3m5!1s0x0:0x1!8m2!3d41.0082!4d28.9784",
            41.0082,
            28.9784,
        )
        check("https://www.google.com/maps/search/?api=1&query=41.0082,28.9784", 41.0082, 28.9784)
        check(
            "https://consent.google.com/m?continue=https://www.google.com/maps/place/X/@40.5,29.5,15z/data%3D!3d40.51!4d29.52&gl=TR",
            40.51,
            29.52,
        )
    }

    @Test
    fun googleDirectionsAvoidsMidpointAndUsesDestOrAddress() {
        // /maps/dir/ with !2m2!1dLON!2dLAT must pick final destination, not /@ midpoint.
        check(
            "https://www.google.com/maps/dir/Kadikoy/Ankara/@40.45,30.94,8z/data=!4m9!4m8!1m2!2m1!1sX!1m3!2m2!1d32.8597!2d39.9334",
            39.9334,
            32.8597,
        )
        // /maps/dir/ with coordinate destination segment must pick destination segment, not /@ midpoint.
        check(
            "https://www.google.com/maps/dir/40.9903,29.0291/40.8986,29.3092/@40.94,29.17,11z",
            40.8986,
            29.3092,
        )
        // /maps/dir/ with named destination and only viewport /@ midpoint MUST NOT return /@ midpoint!
        val namedDir = "https://www.google.com/maps/dir/My+Location/Sabiha+Gokcen+Havalimani/@40.9400,29.1700,11z/data=!4m2!4m1!3e0"
        assertNull(AbrpShareParser.coordinatesFromUrl(namedDir))
        assertEquals("Sabiha Gokcen Havalimani", AbrpShareParser.addressFromUrl(namedDir))
    }

    @Test
    fun googleDummyKansasStaticMapIsRejected() {
        val html = """
            <meta content="https://maps.google.com/maps/api/staticmap?center=37.0625%2C-95.677068&amp;zoom=4&amp;size=900x900" itemprop="image">
        """.trimIndent()
        assertNull(AbrpShareParser.coordinatesFromBody(html, "https://www.google.com/maps/place/Test"))
    }

    @Test
    fun appleMapsUrlsAndHtmlMetaAndVCard() {
        check("https://maps.apple.com/place?address=Istanbul&coordinate=41.0082,28.9784&name=Foo", 41.0082, 28.9784)
        check("https://maps.apple.com/?ll=41.0082%2C28.9784&q=Foo", 41.0082, 28.9784)

        val appleHtml = """
            <meta property="place:location:latitude" content="40.906677">
            <meta content="29.312624" property="place:location:longitude">
            <meta property="og:title" content="Sabiha Gokcen">
        """.trimIndent()
        val parsedHtml = AbrpShareParser.coordinatesFromBody(appleHtml, "https://maps.apple/p/abc")
        assertNotNull(parsedHtml)
        assertEquals(40.906677, parsedHtml!!.first, 1e-6)
        assertEquals(29.312624, parsedHtml.second, 1e-6)

        val addressOnly = "https://maps.apple.com/?address=Pendik,%20Istanbul&q=Sabiha%20Gokcen"
        assertNull(AbrpShareParser.coordinatesFromUrl(addressOnly))
        assertEquals("Pendik, Istanbul", AbrpShareParser.addressFromUrl(addressOnly))

        val vcard = """
            BEGIN:VCARD
            VERSION:3.0
            FN:Sabiha Gökçen Havalimanı
            item1.URL;type=pref:https\://maps.apple.com/?ll=40.906677\,29.312624
            END:VCARD
        """.trimIndent()
        val cardTarget = AbrpShareParser.parseVCard(vcard)
        assertNotNull(cardTarget)
        assertTrue(cardTarget!!.hasCoordinates)
        assertEquals("Sabiha Gökçen Havalimanı", cardTarget.name)
        assertEquals(40.906677, cardTarget.lat!!, 1e-6)
        assertEquals(29.312624, cardTarget.lon!!, 1e-6)
    }

    @Test
    fun yandexUrlsAndHtmlBodyAndCommas() {
        check("https://yandex.com/maps/11508/istanbul/?ll=28.9784%2C41.0082&z=16&whatshere%5Bpoint%5D=28.9784%2C41.0082", 41.0082, 28.9784)
        // Pin beats camera ll= even when ll comes earlier in query string.
        check("https://yandex.com.tr/maps/?ll=29.0000,41.0500&whatshere%5Bpoint%5D=28.9784%2C41.0082", 41.0082, 28.9784)
        check("https://yandex.com.tr/maps/?rtext=40.1,29.1~41.0082,28.9784", 41.0082, 28.9784)
        check("https://yandex.com/maps/?pt=28.9784,41.0082,pm2rdm&z=14", 41.0082, 28.9784)

        // Yandex HTML body must NOT swap lon,lat to lat,lon when ll= appears inside static-maps.yandex.ru!
        val yandexHtml = """
            <meta property="og:image" content="https://static-maps.yandex.ru/1.x/?ll=29.0291,40.9903&amp;size=600,450&amp;z=15&amp;l=map">
        """.trimIndent()
        val bodyCoords = AbrpShareParser.coordinatesFromBody(yandexHtml, "https://yandex.com.tr/maps/-/CHd123")
        assertNotNull(bodyCoords)
        assertEquals(40.9903, bodyCoords!!.first, 1e-6)
        assertEquals(29.0291, bodyCoords.second, 1e-6)

        // Turkish comma decimal normalization
        assertEquals(41.0082, AbrpShareParser.parseCoordComponent("41,0082")!!, 1e-6)
        assertFalse(AbrpTarget(null, null, "Test", "Ankara").hasCoordinates)
    }

    @Test
    fun noCoordinatesAndFirstUrl() {
        assertNull(AbrpShareParser.coordinatesFromUrl("https://maps.app.goo.gl/abc123"))
        assertEquals("https://maps.app.goo.gl/abc", AbrpShareParser.firstUrl("Cafe\nhttps://maps.app.goo.gl/abc."))
    }
}
