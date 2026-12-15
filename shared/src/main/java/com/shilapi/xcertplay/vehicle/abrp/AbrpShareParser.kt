package com.shilapi.xcertplay.vehicle.abrp

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

/** Destination extracted from a Google / Apple / Yandex Maps share link. */
data class AbrpTarget(val lat: Double, val lon: Double, val name: String?)

/**
 * Turns the text an iPhone shares from Yandex, Google or Apple Maps into coordinates.
 * [coordinatesFromUrl] is pure (unit tested); [resolve] additionally follows short links.
 */
object AbrpShareParser {
    private const val UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 " +
        "(KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
    private const val NUM = "(-?\\d{1,3}(?:\\.\\d+)?)"
    private val urlRegex = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)

    private val googleData = Regex("!3d$NUM!4d$NUM")
    private val googleAt = Regex("@$NUM,$NUM")
    private val latLonPair = Regex("(?:^|[?&#])(?:q|query|destination|daddr|ll|coordinate|center|sll)=$NUM,\\s*$NUM")
    private val latLonSeparate = Regex("[?&]lat=$NUM&(?:lon|lng|long)=$NUM")
    private val yandexLonLat = Regex("(?:^|[?&#])(?:whatshere\\[point]|poi\\[point]|pt|ll|point)=$NUM,\\s*$NUM")
    private val yandexRtext = Regex("rtext=([^&#]+)")
    private val jsonLatLon = Regex("\"latitude\"\\s*:\\s*$NUM\\s*,\\s*\"longitude\"\\s*:\\s*$NUM")
    private val yandexJsonCoords = Regex("\"coordinates\"\\s*:\\s*\\[\\s*$NUM\\s*,\\s*$NUM\\s*]")

    fun firstUrl(text: String): String? =
        urlRegex.find(text)?.value?.trimEnd('.', ',', ')', ';')

    private fun valid(lat: Double, lon: Double) =
        lat in -90.0..90.0 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)

    private fun decodeOnce(s: String): String =
        runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

    /** Candidate strings: the URL plus up to two decoded forms (consent pages embed the target). */
    private fun variants(url: String): List<String> {
        val a = url
        val b = decodeOnce(a)
        val c = decodeOnce(b)
        return listOf(a, b, c).distinct()
    }

    fun coordinatesFromUrl(url: String): Pair<Double, Double>? {
        for (v in variants(url)) {
            val yandex = v.contains("yandex", ignoreCase = true)
            if (yandex) {
                yandexRtext.find(v)?.groupValues?.get(1)?.let { rt ->
                    val last = rt.split('~').lastOrNull { it.isNotBlank() }
                    val m = last?.let { Regex("^$NUM,$NUM").find(it) }
                    if (m != null) {
                        val lat = m.groupValues[1].toDouble()
                        val lon = m.groupValues[2].toDouble()
                        if (valid(lat, lon)) return lat to lon
                    }
                }
                yandexLonLat.find(v)?.let {
                    val lon = it.groupValues[1].toDouble()
                    val lat = it.groupValues[2].toDouble()
                    if (valid(lat, lon)) return lat to lon
                }
            }
            googleData.findAll(v).lastOrNull()?.let {
                val lat = it.groupValues[1].toDouble()
                val lon = it.groupValues[2].toDouble()
                if (valid(lat, lon)) return lat to lon
            }
            latLonSeparate.find(v)?.let {
                val lat = it.groupValues[1].toDouble()
                val lon = it.groupValues[2].toDouble()
                if (valid(lat, lon)) return lat to lon
            }
            if (!yandex) {
                latLonPair.find(v)?.let {
                    val lat = it.groupValues[1].toDouble()
                    val lon = it.groupValues[2].toDouble()
                    if (valid(lat, lon)) return lat to lon
                }
                googleAt.find(v)?.let {
                    val lat = it.groupValues[1].toDouble()
                    val lon = it.groupValues[2].toDouble()
                    if (valid(lat, lon)) return lat to lon
                }
            }
        }
        return null
    }

    fun nameFromUrl(url: String): String? {
        val v = decodeOnce(url)
        Regex("[?&](?:name|q)=([^&#]+)").find(v)?.groupValues?.get(1)?.let {
            val n = decodeOnce(it).trim()
            if (n.isNotEmpty() && !Regex("^-?\\d+\\.\\d+,.*").matches(n)) return n.take(60)
        }
        Regex("/maps/place/([^/@?]+)").find(v)?.groupValues?.get(1)?.let {
            val n = it.replace('+', ' ').trim()
            if (n.isNotEmpty()) return n.take(60)
        }
        return null
    }

    private fun coordinatesFromBody(body: String): Pair<Double, Double>? {
        googleData.findAll(body).firstOrNull()?.let {
            val lat = it.groupValues[1].toDouble(); val lon = it.groupValues[2].toDouble()
            if (valid(lat, lon)) return lat to lon
        }
        jsonLatLon.find(body)?.let {
            val lat = it.groupValues[1].toDouble(); val lon = it.groupValues[2].toDouble()
            if (valid(lat, lon)) return lat to lon
        }
        yandexJsonCoords.find(body)?.let {
            val lon = it.groupValues[1].toDouble(); val lat = it.groupValues[2].toDouble()
            if (valid(lat, lon)) return lat to lon
        }
        // Meta / link tags such as ...?ll=41.0,29.0 or center=41.0%2C29.0 inside the page.
        for (m in Regex("(?:ll|center|coordinate)=$NUM(?:,|%2C)$NUM").findAll(body)) {
            val lat = m.groupValues[1].toDouble(); val lon = m.groupValues[2].toDouble()
            if (valid(lat, lon)) return lat to lon
        }
        return null
    }

    /** Extracts coordinates from shared text; follows short links over the network. Blocking. */
    fun resolve(shared: String): AbrpTarget? {
        val trimmed = shared.trim()
        // Plain "lat,lon" text.
        Regex("^$NUM\\s*,\\s*$NUM$").find(trimmed)?.let {
            val lat = it.groupValues[1].toDouble(); val lon = it.groupValues[2].toDouble()
            if (valid(lat, lon)) return AbrpTarget(lat, lon, null)
        }
        var url = firstUrl(trimmed) ?: return null
        // Shared text from Maps often begins with the place name: "Cafe X\nhttps://...".
        val textName = trimmed.substringBefore(url).lineSequence()
            .map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(60)
        var name = nameFromUrl(url)
        coordinatesFromUrl(url)?.let { return AbrpTarget(it.first, it.second, name ?: textName) }
        repeat(7) {
            val conn = try {
                (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 8000
                    readTimeout = 10000
                    setRequestProperty("User-Agent", UA)
                    setRequestProperty("Accept-Language", "en")
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*")
                }
            } catch (_: Exception) { return null }
            try {
                val code = conn.responseCode
                val location = conn.getHeaderField("Location")
                if (code in 300..399 && location != null) {
                    url = runCatching { URL(URL(url), location).toString() }.getOrDefault(location)
                    name = name ?: nameFromUrl(url)
                    coordinatesFromUrl(url)?.let { return AbrpTarget(it.first, it.second, name ?: textName) }
                } else {
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val body = stream?.use { s ->
                        val buf = ByteArray(300 * 1024)
                        var n = 0
                        while (n < buf.size) {
                            val r = s.read(buf, n, buf.size - n)
                            if (r < 0) break
                            n += r
                        }
                        String(buf, 0, n, Charsets.UTF_8)
                    }.orEmpty()
                    val found = coordinatesFromBody(body)
                    return found?.let { AbrpTarget(it.first, it.second, name ?: textName) }
                }
            } catch (_: Exception) {
                return null
            } finally {
                conn.disconnect()
            }
        }
        return null
    }
}
