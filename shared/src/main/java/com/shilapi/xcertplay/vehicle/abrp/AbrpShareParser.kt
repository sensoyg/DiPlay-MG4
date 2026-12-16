package com.shilapi.xcertplay.vehicle.abrp

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import kotlin.math.abs

/**
 * Turns the text or link an iPhone shares from Yandex Maps / Yandex Navi, Google Maps or Apple Maps
 * into coordinates (or an address fallback that ABRP geocodes natively).
 * [coordinatesFromUrl], [addressFromUrl], [coordinatesFromBody], [parseVCard], and [parseCoordComponent]
 * are pure and unit-tested; [resolve] additionally follows HTTP redirects and HTML metadata.
 */
object AbrpShareParser {
    private const val UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 " +
        "(KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
    private const val NUM = "(-?\\d{1,3}(?:[.,]\\d+)?)"
    private val urlRegex = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
    private val bodyUrlRegex = Regex("(?:https?:)?//[^\\s\"'<>]+", RegexOption.IGNORE_CASE)

    private val googleData = Regex("!3d$NUM!4d$NUM")
    private val googleDirCoords = Regex("!1d$NUM!2d$NUM")
    private val googleAt = Regex("@$NUM,\\s*$NUM")
    private val latLonPair = Regex(
        "(?:^|[?&#])(?:destination|daddr|q|query|ll|coordinate|center|sll|viewpoint)=$NUM,\\s*$NUM",
        RegexOption.IGNORE_CASE,
    )
    private val latLonSeparate = Regex(
        "(?:^|[?&#])lat=$NUM&(?:lon|lng|long)=$NUM",
        RegexOption.IGNORE_CASE,
    )
    private val yandexLatLonTo = Regex(
        "(?:^|[?&#])lat_to=$NUM&lon_to=$NUM",
        RegexOption.IGNORE_CASE,
    )
    private val yandexRtext = Regex("rtext=([^&#]+)", RegexOption.IGNORE_CASE)
    private val yandexPinParam = Regex(
        "(?:^|[?&#])(?:whatshere\\[point]|poi\\[point]|pt)=([^&#]+)",
        RegexOption.IGNORE_CASE,
    )
    private val yandexViewParam = Regex(
        "(?:^|[?&#])(?:ll|sll|point)=([^&#]+)",
        RegexOption.IGNORE_CASE,
    )
    private val jsonLatLon = Regex("\"latitude\"\\s*:\\s*$NUM\\s*,\\s*\"longitude\"\\s*:\\s*$NUM")
    private val yandexJsonCoords = Regex("\"coordinates\"\\s*:\\s*\\[\\s*$NUM\\s*,\\s*$NUM\\s*]")
    private val plainPairRegex = Regex("^(-?\\d{1,3}(?:\\.\\d+)?)\\s*[,;\\s]\\s*(-?\\d{1,3}(?:\\.\\d+)?)$")
    private val geoUriRegex = Regex("^geo:$NUM,$NUM", RegexOption.IGNORE_CASE)
    private val metaTagRegex = Regex("<meta\\b[^>]+>", RegexOption.IGNORE_CASE)
    private val titleTagRegex = Regex("<title[^>]*>([^<]+)</title>", RegexOption.IGNORE_CASE)

    fun parseCoordComponent(s: String?): Double? {
        val normalized = s?.trim()?.replace(',', '.') ?: return null
        val v = normalized.toDoubleOrNull() ?: return null
        return if (v.isNaN() || v.isInfinite()) null else v
    }

    fun isYandexUrl(s: String): Boolean =
        s.contains("yandex", ignoreCase = true) ||
            s.contains("ya.cc", ignoreCase = true) ||
            s.contains("yandexnavi:", ignoreCase = true)

    fun firstUrl(text: String): String? =
        urlRegex.find(text)?.value?.trimEnd('.', ',', ')', ';', ']')

    private fun valid(lat: Double, lon: Double): Boolean {
        if (lat.isNaN() || lon.isNaN()) return false
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return false
        if (lat == 0.0 && lon == 0.0) return false
        // Google Maps SSR fallback HTML embeds a staticmap of Kansas, USA (37.0625, -95.677068).
        if (abs(lat - 37.0625) < 1e-3 && abs(lon - (-95.677068)) < 1e-3) return false
        return true
    }

    private fun decodeOnce(s: String): String =
        runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

    private fun decodeQueryText(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrElse { s.replace('+', ' ') }

    /** Candidate strings: the URL plus up to two decoded forms (consent pages embed the target). */
    private fun variants(url: String): List<String> {
        val a = url
        val b = decodeOnce(a)
        val c = decodeOnce(b)
        return listOf(a, b, c).distinct()
    }

    private fun parseYandexLonLatList(rawValue: String): Pair<Double, Double>? {
        val segments = rawValue.split('~').asReversed()
        val pairRe = Regex("^$NUM,\\s*$NUM")
        for (seg in segments) {
            val m = pairRe.find(seg.trim()) ?: continue
            val lon = parseCoordComponent(m.groupValues[1]) ?: continue
            val lat = parseCoordComponent(m.groupValues[2]) ?: continue
            if (valid(lat, lon)) return lat to lon
        }
        return null
    }

    fun coordinatesFromUrl(url: String): Pair<Double, Double>? {
        if (url.contains("staticmap", ignoreCase = true) &&
            (url.contains("zoom=4", ignoreCase = true) || url.contains("37.0625"))
        ) {
            return null
        }
        val cand = variants(url)
        val yandexCand = cand.filter(::isYandexUrl)

        // 1. Yandex explicit route / destination pins first across all decoded forms.
        for (v in yandexCand) {
            yandexRtext.find(v)?.groupValues?.get(1)?.let { rt ->
                val segs = rt.split('~').asReversed()
                for (seg in segs) {
                    val m = Regex("^$NUM,\\s*$NUM").find(seg.trim()) ?: continue
                    val lat = parseCoordComponent(m.groupValues[1]) ?: continue
                    val lon = parseCoordComponent(m.groupValues[2]) ?: continue
                    if (valid(lat, lon)) return lat to lon
                }
            }
            yandexLatLonTo.find(v)?.let {
                val lat = parseCoordComponent(it.groupValues[1])
                val lon = parseCoordComponent(it.groupValues[2])
                if (lat != null && lon != null && valid(lat, lon)) return lat to lon
            }
            yandexPinParam.findAll(v).lastOrNull()?.groupValues?.get(1)?.let { rawPin ->
                parseYandexLonLatList(rawPin)?.let { return it }
            }
        }
        for (v in yandexCand) {
            yandexViewParam.findAll(v).lastOrNull()?.groupValues?.get(1)?.let { rawView ->
                parseYandexLonLatList(rawView)?.let { return it }
            }
        }

        // 2. Google Place/Dir embedded coordinates (!3dLAT!4dLON and !1dLON!2dLAT).
        for (v in cand) {
            googleData.findAll(v).lastOrNull()?.let {
                val lat = parseCoordComponent(it.groupValues[1])
                val lon = parseCoordComponent(it.groupValues[2])
                if (lat != null && lon != null && valid(lat, lon)) return lat to lon
            }
        }
        for (v in cand) {
            googleDirCoords.findAll(v).lastOrNull()?.let {
                val lon = parseCoordComponent(it.groupValues[1])
                val lat = parseCoordComponent(it.groupValues[2])
                if (lat != null && lon != null && valid(lat, lon)) return lat to lon
            }
        }
        // 3. Google /maps/dir/<origin>/<destLat,destLon>/... path segments.
        for (v in cand) {
            if (v.contains("/maps/dir/", ignoreCase = true)) {
                val dirPart = v.substringAfter("/maps/dir/")
                    .substringBefore("/@")
                    .substringBefore("/data=")
                    .substringBefore('?')
                    .substringBefore('#')
                val segments = dirPart.split('/').map { it.trim() }.filter { it.isNotEmpty() }
                for (seg in segments.asReversed()) {
                    val m = Regex("^$NUM,\\s*$NUM$").find(seg) ?: continue
                    val lat = parseCoordComponent(m.groupValues[1])
                    val lon = parseCoordComponent(m.groupValues[2])
                    if (lat != null && lon != null && valid(lat, lon)) return lat to lon
                }
            }
        }
        // 4. Explicit query coordinates (safe for both Google, Apple, and Yandex lat=&lon=).
        for (v in cand) {
            latLonSeparate.find(v)?.let {
                val lat = parseCoordComponent(it.groupValues[1])
                val lon = parseCoordComponent(it.groupValues[2])
                if (lat != null && lon != null && valid(lat, lon)) return lat to lon
            }
            if (!isYandexUrl(v)) {
                latLonPair.findAll(v).lastOrNull()?.let {
                    val lat = parseCoordComponent(it.groupValues[1])
                    val lon = parseCoordComponent(it.groupValues[2])
                    if (lat != null && lon != null && valid(lat, lon)) return lat to lon
                }
            }
        }
        // 5. Fallback viewport `/@lat,lon` ONLY when NOT a `/maps/dir/` URL (where `/@` is midpoint).
        for (v in cand) {
            if (!isYandexUrl(v) && !v.contains("/maps/dir/", ignoreCase = true)) {
                googleAt.find(v)?.let {
                    val lat = parseCoordComponent(it.groupValues[1])
                    val lon = parseCoordComponent(it.groupValues[2])
                    if (lat != null && lon != null && valid(lat, lon)) return lat to lon
                }
            }
        }
        return null
    }

    private fun cleanPlaceLabel(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (Regex("^-?\\d+(?:[.,]\\d+)?\\s*[,;\\s]\\s*-?\\d+(?:[.,]\\d+)?$").matches(trimmed)) return null
        if (trimmed.equals("My Location", ignoreCase = true) ||
            trimmed.equals("Your location", ignoreCase = true) ||
            trimmed.equals("Current Location", ignoreCase = true) ||
            trimmed.equals("Konumum", ignoreCase = true)
        ) return null
        return trimmed
    }

    fun nameFromUrl(url: String): String? {
        val v = decodeOnce(url)
        Regex("[?&](?:name|q)=([^&#]+)").find(v)?.groupValues?.get(1)?.let {
            cleanPlaceLabel(decodeQueryText(it))?.let { n -> return n.take(60) }
        }
        Regex("/maps/place/([^/@?]+)").find(v)?.groupValues?.get(1)?.let {
            cleanPlaceLabel(decodeQueryText(it))?.let { n -> return n.take(60) }
        }
        if (v.contains("/maps/dir/", ignoreCase = true)) {
            val dirPart = v.substringAfter("/maps/dir/")
                .substringBefore("/@")
                .substringBefore("/data=")
                .substringBefore('?')
                .substringBefore('#')
            dirPart.split('/').asReversed().firstNotNullOfOrNull { cleanPlaceLabel(decodeQueryText(it)) }
                ?.let { return it.take(60) }
        }
        return null
    }

    fun addressFromUrl(url: String): String? {
        for (v in variants(url)) {
            for (key in listOf("destination", "daddr", "address", "q", "query", "text", "name")) {
                Regex("(?:^|[?&#])$key=([^&#]+)", RegexOption.IGNORE_CASE).find(v)?.groupValues?.get(1)?.let { raw ->
                    cleanPlaceLabel(decodeQueryText(raw))?.let { return it.take(160) }
                }
            }
            if (v.contains("/maps/dir/", ignoreCase = true)) {
                val dirPart = v.substringAfter("/maps/dir/")
                    .substringBefore("/@")
                    .substringBefore("/data=")
                    .substringBefore('?')
                    .substringBefore('#')
                dirPart.split('/').asReversed().firstNotNullOfOrNull { cleanPlaceLabel(decodeQueryText(it)) }
                    ?.let { return it.take(160) }
            }
            Regex("/maps/place/([^/@?#]+)").find(v)?.groupValues?.get(1)?.let { raw ->
                cleanPlaceLabel(decodeQueryText(raw))?.let { return it.take(160) }
            }
        }
        return null
    }

    private fun extractMetaContent(tag: String, key: String): String? {
        val hasKey = tag.contains("property=\"$key\"", ignoreCase = true) ||
            tag.contains("property='$key'", ignoreCase = true) ||
            tag.contains("name=\"$key\"", ignoreCase = true) ||
            tag.contains("name='$key'", ignoreCase = true)
        if (!hasKey) return null
        return Regex("\\bcontent\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1)?.trim()
    }

    private fun titleFromBody(body: String): String? {
        for (m in metaTagRegex.findAll(body)) {
            val content = extractMetaContent(m.value, "og:title") ?: continue
            val clean = content.trim()
            if (clean.isNotEmpty() &&
                !clean.equals("Google Maps", ignoreCase = true) &&
                !clean.equals("Apple Maps", ignoreCase = true) &&
                !clean.equals("Yandex Maps", ignoreCase = true) &&
                !clean.equals("Yandex Haritalar", ignoreCase = true) &&
                !clean.equals("Maps", ignoreCase = true)
            ) {
                return clean.take(60)
            }
        }
        titleTagRegex.find(body)?.groupValues?.get(1)?.trim()?.let { t ->
            val stripped = t.replace(" - Google Maps", "").replace(" — Yandex Maps", "").trim()
            if (stripped.isNotEmpty() &&
                !stripped.equals("Google Maps", ignoreCase = true) &&
                !stripped.equals("Apple Maps", ignoreCase = true) &&
                !stripped.equals("Yandex Maps", ignoreCase = true)
            ) {
                return stripped.take(60)
            }
        }
        return null
    }

    fun coordinatesFromBody(body: String, currentUrl: String = ""): Pair<Double, Double>? {
        var metaLat: Double? = null
        var metaLon: Double? = null
        var ogLat: Double? = null
        var ogLon: Double? = null
        for (m in metaTagRegex.findAll(body)) {
            val tag = m.value
            extractMetaContent(tag, "place:location:latitude")?.let { parseCoordComponent(it)?.let { v -> metaLat = v } }
            extractMetaContent(tag, "place:location:longitude")?.let { parseCoordComponent(it)?.let { v -> metaLon = v } }
            extractMetaContent(tag, "og:latitude")?.let { parseCoordComponent(it)?.let { v -> ogLat = v } }
            extractMetaContent(tag, "og:longitude")?.let { parseCoordComponent(it)?.let { v -> ogLon = v } }
        }
        if (metaLat != null && metaLon != null && valid(metaLat!!, metaLon!!)) return metaLat!! to metaLon!!
        if (ogLat != null && ogLon != null && valid(ogLat!!, ogLon!!)) return ogLat!! to ogLon!!

        googleData.findAll(body).firstOrNull()?.let {
            val lat = parseCoordComponent(it.groupValues[1])
            val lon = parseCoordComponent(it.groupValues[2])
            if (lat != null && lon != null && valid(lat, lon)) return lat to lon
        }
        googleDirCoords.findAll(body).firstOrNull()?.let {
            val lon = parseCoordComponent(it.groupValues[1])
            val lat = parseCoordComponent(it.groupValues[2])
            if (lat != null && lon != null && valid(lat, lon)) return lat to lon
        }
        jsonLatLon.find(body)?.let {
            val lat = parseCoordComponent(it.groupValues[1])
            val lon = parseCoordComponent(it.groupValues[2])
            if (lat != null && lon != null && valid(lat, lon)) return lat to lon
        }
        if (isYandexUrl(currentUrl) || body.contains("yandex", ignoreCase = true)) {
            yandexJsonCoords.find(body)?.let {
                val lon = parseCoordComponent(it.groupValues[1])
                val lat = parseCoordComponent(it.groupValues[2])
                if (lat != null && lon != null && valid(lat, lon)) return lat to lon
            }
        }
        for (m in bodyUrlRegex.findAll(body)) {
            val raw = m.value
                .replace("&amp;", "&")
                .replace("\\u0026", "&", ignoreCase = true)
                .replace("\\u003d", "=", ignoreCase = true)
                .replace("\\u002f", "/", ignoreCase = true)
                .replace("\\u0021", "!", ignoreCase = true)
            val candidate = if (raw.startsWith("//")) "https:$raw" else raw
            coordinatesFromUrl(candidate)?.let { return it }
        }
        return null
    }

    /** Parses iOS Maps Contact/Location vCards (FN, GEO, or escaped URL). */
    fun parseVCard(text: String): AbrpTarget? {
        if (!text.contains("BEGIN:VCARD", ignoreCase = true)) return null
        val unfolded = text.replace(Regex("\r?\n[ \t]"), "")
        var fn: String? = null
        var geo: Pair<Double, Double>? = null
        var url: String? = null
        for (line in unfolded.lineSequence()) {
            val cleanLine = line.trim()
            if (cleanLine.startsWith("FN", ignoreCase = true) && cleanLine.contains(':')) {
                fn = cleanLine.substringAfter(':').replace("\\,", ",").trim().take(60).takeIf { it.isNotEmpty() }
            } else if (cleanLine.startsWith("GEO", ignoreCase = true) && cleanLine.contains(':')) {
                val raw = cleanLine.substringAfter(':').trim()
                val m = Regex("^$NUM\\s*[,;]\\s*$NUM").find(raw)
                if (m != null) {
                    val lat = parseCoordComponent(m.groupValues[1])
                    val lon = parseCoordComponent(m.groupValues[2])
                    if (lat != null && lon != null && valid(lat, lon)) geo = lat to lon
                }
            } else if (cleanLine.contains("URL", ignoreCase = true) && cleanLine.contains(':')) {
                val raw = cleanLine.substringAfter(':')
                    .replace("\\:", ":")
                    .replace("\\,", ",")
                    .replace("\\;", ";")
                    .replace("\\\\", "\\")
                    .trim()
                if (raw.startsWith("http", ignoreCase = true)) url = raw
            }
        }
        if (geo != null) return AbrpTarget(geo.first, geo.second, fn, null)
        if (url != null) {
            coordinatesFromUrl(url)?.let { return AbrpTarget(it.first, it.second, fn ?: nameFromUrl(url), null) }
            addressFromUrl(url)?.let { return AbrpTarget(null, null, fn ?: nameFromUrl(url) ?: it.take(60), it) }
        }
        if (fn != null) return AbrpTarget(null, null, fn, fn)
        return null
    }

    /** Extracts coordinates or geocodable address from shared text; follows short links over the network. Blocking. */
    fun resolve(shared: String): AbrpTarget? {
        val trimmed = shared.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.contains("BEGIN:VCARD", ignoreCase = true)) {
            val parsedCard = parseVCard(trimmed)
            if (parsedCard != null && parsedCard.hasCoordinates) return parsedCard
            val unfolded = trimmed.replace(Regex("\r?\n[ \t]"), "")
            val unescaped = unfolded.replace("\\:", ":").replace("\\,", ",").replace("\\;", ";")
            firstUrl(unescaped)?.let { vcardUrl ->
                return resolveUrl(vcardUrl, parsedCard?.name)
            }
            if (parsedCard != null) return parsedCard
        }

        geoUriRegex.find(trimmed)?.let { m ->
            val lat = parseCoordComponent(m.groupValues[1])
            val lon = parseCoordComponent(m.groupValues[2])
            if (lat != null && lon != null && valid(lat, lon)) {
                val qName = Regex("[?&]q=([^&#]+)").find(trimmed)?.groupValues?.get(1)?.let { cleanPlaceLabel(decodeQueryText(it)) }
                return AbrpTarget(lat, lon, qName?.take(60))
            }
        }

        plainPairRegex.find(trimmed)?.let { m ->
            val lat = parseCoordComponent(m.groupValues[1])
            val lon = parseCoordComponent(m.groupValues[2])
            if (lat != null && lon != null && valid(lat, lon)) return AbrpTarget(lat, lon, null)
        }

        val url = firstUrl(trimmed)
        if (url == null) {
            return if (trimmed.length >= 3) {
                AbrpTarget(lat = null, lon = null, name = trimmed.take(60), address = trimmed.take(160))
            } else {
                null
            }
        }

        // Shared text from Maps often begins with the place name: "Cafe X\nhttps://...".
        val textName = trimmed.substringBefore(url).lineSequence()
            .map { it.trim() }
            .firstOrNull { cleanPlaceLabel(it) != null }
            ?.take(60)
        return resolveUrl(url, textName)
    }

    private fun resolveUrl(initialUrl: String, textName: String?): AbrpTarget? {
        var url = initialUrl
        var name = nameFromUrl(url) ?: textName
        var address = addressFromUrl(url) ?: textName
        coordinatesFromUrl(url)?.let { return AbrpTarget(it.first, it.second, name) }

        repeat(7) {
            val conn = try {
                (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 8000
                    readTimeout = 10000
                    setRequestProperty("User-Agent", UA)
                    setRequestProperty("Accept-Language", "tr-TR,tr;q=0.9,en;q=0.8")
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*")
                }
            } catch (_: Exception) {
                return address?.let { AbrpTarget(null, null, name ?: it.take(60), it) }
            }
            try {
                val code = conn.responseCode
                val location = conn.getHeaderField("Location")
                if (code in 300..399 && location != null) {
                    url = runCatching { URL(URL(url), location).toString() }.getOrDefault(location)
                    name = name ?: nameFromUrl(url)
                    address = addressFromUrl(url) ?: address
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
                    name = name ?: titleFromBody(body) ?: textName
                    val found = coordinatesFromBody(body, url)
                    if (found != null) return AbrpTarget(found.first, found.second, name)
                    val fallbackAddr = address ?: name
                    return fallbackAddr?.let { AbrpTarget(null, null, name ?: it.take(60), it) }
                }
            } catch (_: Exception) {
                val fallbackAddr = address ?: name
                return fallbackAddr?.let { AbrpTarget(null, null, name ?: it.take(60), it) }
            } finally {
                conn.disconnect()
            }
        }
        val fallbackAddr = address ?: name
        return fallbackAddr?.let { AbrpTarget(null, null, name ?: it.take(60), it) }
    }
}
