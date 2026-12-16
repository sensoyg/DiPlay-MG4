package com.shilapi.xcertplay.vehicle.abrp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
class AbrpPlanParserTest {
    @Test
    fun parsesDirectRouteArrivalSocAndAddressGeocode() {
        val json = """
            {
              "planId": "2-test-1",
              "routes": [
                {
                  "score": 3114,
                  "tags": [],
                  "legTags": [],
                  "summary": { "consumedSoc": 14, "distanceM": 46587, "durationSec": 3114 },
                  "legs": [
                    {
                      "origin": { "type": "DESTINATION", "name": "Start", "arrivalSocFrac": 0.75 }
                    },
                    {
                      "origin": {
                        "type": "DESTINATION",
                        "name": "Istanbul Sabiha Gökçen Havalimani",
                        "lat": 40.91156,
                        "long": 29.31336,
                        "arrivalSocFrac": 0.6072845
                      }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val res = AbrpApi.parsePlan(json, 75.0)
        assertNotNull(res)
        assertEquals(60.72845, res!!.finalArrivalPercent, 1e-4)
        assertEquals(60.72845, res.directNoChargePercent, 1e-4)
        assertEquals(0, res.chargeStops)
        assertFalse(res.belowZero)
        assertEquals(40.91156, res.resolvedLat!!, 1e-5)
        assertEquals(29.31336, res.resolvedLon!!, 1e-5)
        assertEquals("Istanbul Sabiha Gökçen Havalimani", res.resolvedName)
        assertEquals(3114L, res.durationSec)
        assertEquals(46587L, res.distanceMeters)

        val state = AbrpArrivalState(
            arrivalPercent = res.finalArrivalPercent.roundToInt(),
            directPercent = res.directNoChargePercent.roundToInt(),
            chargeStops = res.chargeStops,
            belowZero = res.belowZero,
            destinationName = res.resolvedName,
            atElapsed = 1L,
            durationSec = res.durationSec,
            distanceMeters = res.distanceMeters,
            atWallMs = 1_700_000_000_000L,
        )
        assertEquals("⚡ %61", AbrpArrival.badgeText(state))
        assertEquals("⚡%61", AbrpArrival.clusterText(state))
        val fallback = AbrpArrival.fallbackRouteSummary(state)
        assertNotNull(fallback)
        assertTrue(fallback!!.hasEta)
        assertEquals(3114L, fallback.remainingSeconds)
        assertEquals(46587L, fallback.remainingMeters)
        assertEquals(1_700_003_114L, fallback.arrivalEpochSeconds)

        // Verify CarPlayRouteEtaTracker parses 0x5201 ETA/distance even without maneuver list entries.
        val frame = com.shilapi.xcertplay.iap2.message.Iap2Messages.buildRaw(
            com.shilapi.xcertplay.hud.BydHudRouteState.ROUTE_GUIDANCE_UPDATE,
        ) {
            u8(0x01, 1)
            u64(0x05, 1_700_003_114L)
            u64(0x06, 3114L)
            u32(0x07, 46587L)
        }
        val tracker = com.shilapi.xcertplay.hud.CarPlayRouteEtaTracker()
        val (changed, summary) = tracker.accept(frame)
        assertTrue(changed)
        assertNotNull(summary)
        assertEquals(46587L, summary!!.remainingMeters)
        assertEquals(3114L, summary.remainingSeconds)
    }

    @Test
    fun parsesMultiStopRouteWithDirectBalanceAndLowestScore() {
        val json = """
            {
              "routes": [
                {
                  "score": 25000,
                  "summary": { "consumedSoc": 120 },
                  "legs": [
                    { "origin": { "type": "DESTINATION", "arrivalSocFrac": 0.75 } },
                    { "origin": { "type": "ADDED_CHARGER", "arrivalSocFrac": 0.20 } },
                    { "origin": { "type": "ADDED_CHARGER", "arrivalSocFrac": 0.20 } },
                    { "origin": { "type": "DESTINATION", "arrivalSocFrac": 0.12 } }
                  ]
                },
                {
                  "score": 18250,
                  "tags": [],
                  "legTags": [],
                  "summary": { "consumedSoc": 166 },
                  "legs": [
                    { "origin": { "type": "DESTINATION", "name": "Kadikoy", "arrivalSocFrac": 0.75 } },
                    { "origin": { "type": "ADDED_CHARGER", "name": "Akyazi", "arrivalSocFrac": 0.22 } },
                    { "origin": { "type": "ADDED_CHARGER", "name": "Dortdivan", "arrivalSocFrac": 0.16 } },
                    { "origin": { "type": "DESTINATION", "name": "Ankara", "lat": 39.9334, "long": 32.8597, "arrivalSocFrac": 0.0535 } }
                  ]
                }
              ]
            }
        """.trimIndent()
        val res = AbrpApi.parsePlan(json, 75.0)
        assertNotNull(res)
        assertEquals(5.35, res!!.finalArrivalPercent, 1e-4)
        assertEquals(-91.0, res.directNoChargePercent, 1e-4)
        assertEquals(2, res.chargeStops)
        assertFalse(res.belowZero)

        val state = AbrpArrivalState(
            arrivalPercent = res.finalArrivalPercent.roundToInt(),
            directPercent = res.directNoChargePercent.roundToInt(),
            chargeStops = res.chargeStops,
            belowZero = res.belowZero,
            destinationName = res.resolvedName,
            atElapsed = 1L,
        )
        assertEquals("⚡ %-91 · 2⚡→%5", AbrpArrival.badgeText(state))
        assertEquals("⚡%-91(+2⚡)", AbrpArrival.clusterText(state))
    }

    @Test
    fun parsesBelowZeroAndDefaultTypeCodes() {
        val json = """
            {
              "routes": [
                {
                  "score": 5000,
                  "legTags": ["ARRIVAL_SOC_BELOW_ZERO"],
                  "summary": { "consumedSoc": 40 },
                  "legs": [
                    { "origin": { "type": "DESTINATION", "arrivalSocFrac": 0.25 } },
                    { "origin": { "type": "DESTINATION", "arrivalSocFrac": -0.15 } }
                  ]
                }
              ]
            }
        """.trimIndent()
        val res = AbrpApi.parsePlan(json, 25.0)
        assertNotNull(res)
        assertTrue(res!!.belowZero)
        assertEquals(0, res.chargeStops)

        val state = AbrpArrivalState(
            arrivalPercent = res.finalArrivalPercent.roundToInt(),
            directPercent = res.directNoChargePercent.roundToInt(),
            chargeStops = res.chargeStops,
            belowZero = res.belowZero,
            destinationName = "Hedef",
            atElapsed = 1L,
        )
        assertEquals("⚡ <%0", AbrpArrival.badgeText(state))
        assertEquals("⚡<%0", AbrpArrival.clusterText(state))
        assertNull(AbrpArrival.badgeText(null))
        assertEquals("mg:mg4:22:51", AbrpApi.defaultMg4TypeCode(51_000L))
        assertEquals("mg:mg4:22:64:luxury", AbrpApi.defaultMg4TypeCode(64_000L))
        assertEquals("mg:mg4:23:77:luxury", AbrpApi.defaultMg4TypeCode(77_000L))
    }

    @Test
    fun extractsMultipartJsonAndRouteCommaCoordinates() {
        val boundary = "Boundary-Test-123"
        val multipart = "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"url\"\r\n\r\n" +
            "https://maps.apple.com/?ll=41.0082,28.9784&q=Istanbul\r\n" +
            "--$boundary--\r\n"
        val multiParams = AbrpTargetServer.extractParams(
            "",
            "multipart/form-data; boundary=$boundary",
            multipart,
        )
        assertEquals(
            "https://maps.apple.com/?ll=41.0082,28.9784&q=Istanbul",
            multiParams["url"],
        )

        val jsonParams = AbrpTargetServer.extractParams(
            "",
            "application/json",
            """{"lat":40.9903,"lon":29.0291,"name":"Kadikoy"}""",
        )
        assertEquals("40.9903", jsonParams["lat"])
        assertEquals("Kadikoy", jsonParams["name"])

        val context = org.robolectric.RuntimeEnvironment.getApplication()
        try {
            val (code, _, reply) = AbrpTargetServer.route(
                context = context,
                method = "POST",
                path = "/abrp-target",
                params = mapOf("lat" to "40,9903", "lon" to "29,0291", "name" to "Kadikoy"),
            )
            assertEquals(200, code)
            assertTrue(reply.contains("OK Kadikoy"))
            val saved = AbrpArrivalSettings.destination(context)
            assertNotNull(saved)
            assertEquals(40.9903, saved!!.lat!!, 1e-6)
            assertEquals(29.0291, saved.lon!!, 1e-6)

            val (htmlCode, htmlMime, htmlBody) = AbrpTargetServer.route(
                context = context,
                method = "GET",
                path = "/",
                params = emptyMap(),
                hostHeader = "192.168.43.1:8765",
            )
            assertEquals(200, htmlCode)
            assertTrue(htmlMime.contains("text/html"))
            assertTrue(htmlBody.contains("http://192.168.43.1:8765/abrp-target"))

            val (clrCode, _, _) = AbrpTargetServer.route(context, "POST", "/abrp-clear", emptyMap())
            assertEquals(200, clrCode)
            assertNull(AbrpArrivalSettings.destination(context))
        } finally {
            AbrpArrival.stop()
        }
    }
}
