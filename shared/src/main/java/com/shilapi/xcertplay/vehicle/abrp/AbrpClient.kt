package com.shilapi.xcertplay.vehicle.abrp

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

private const val TAG = "AbrpArrival"
private const val BROWSER_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
    "(KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"

class AbrpException(message: String, val code: Int = 0, val authProblem: Boolean = false) : Exception(message)

internal class HttpResp(val code: Int, private val headers: Map<String, List<String>>, val body: String) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    fun setCookies(): List<String> =
        headers.entries.filter { it.key.equals("Set-Cookie", ignoreCase = true) }.flatMap { it.value }
}

internal object AbrpHttp {
    fun request(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        cookies: MutableMap<String, String>? = null,
    ): HttpResp {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", BROWSER_UA)
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (!cookies.isNullOrEmpty()) {
                conn.setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            }
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..399) conn.inputStream else conn.errorStream)
                ?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            val resp = HttpResp(code, conn.headerFields.filterKeys { it != null }, text)
            if (cookies != null) {
                resp.setCookies().forEach { line ->
                    val pair = line.substringBefore(';')
                    val name = pair.substringBefore('=').trim()
                    val value = pair.substringAfter('=', "").trim()
                    if (name.isNotEmpty()) cookies[name] = value
                }
            }
            return resp
        } finally {
            conn.disconnect()
        }
    }

    fun form(vararg pairs: Pair<String, String>): String =
        pairs.joinToString("&") { "${URLEncoder.encode(it.first, "UTF-8")}=${URLEncoder.encode(it.second, "UTF-8")}" }
}

class AbrpTokens(val accessToken: String, val refreshToken: String?, val expiresAtMillis: Long)

/** In-flight QR login. [connectUrl] is shown as a QR code / link for the iPhone signed in to ABRP. */
class AbrpLoginSession internal constructor(
    val connectUrl: String,
    internal val connectToken: String,
    internal val session: String,
    internal val verifier: String,
    internal val cookies: MutableMap<String, String>,
)

object AbrpOAuth {
    private const val ACCOUNTS = "https://accounts.abetterrouteplanner.com"
    private const val REDIRECT = "https://abetterrouteplanner.com/abrpAuthRedirect"
    private val random = SecureRandom()

    private fun hex(n: Int) = ByteArray(n).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private fun b64url(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    fun begin(): AbrpLoginSession {
        val verifier = b64url(ByteArray(48).also { random.nextBytes(it) })
        val challenge = b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val cookies = mutableMapOf<String, String>()
        val scope = URLEncoder.encode("oidc profile email offline_access", "UTF-8")
        val authUrl = "$ACCOUNTS/authorize?response_type=code&client_id=app" +
            "&redirect_uri=${URLEncoder.encode(REDIRECT, "UTF-8")}&scope=$scope" +
            "&state=${hex(16)}&nonce=${hex(16)}&code_challenge=$challenge&code_challenge_method=S256"
        val first = AbrpHttp.request("GET", authUrl, cookies = cookies)
        val session = Regex("[?&]session=([^&#\\s]+)").find(first.header("Location").orEmpty())?.groupValues?.get(1)
            ?: throw AbrpException("ABRP oturumu başlatılamadı (${first.code})", first.code)
        val page = AbrpHttp.request("GET", "$ACCOUNTS/login/abrp?session=$session", cookies = cookies)
        val token = Regex("connect_session_token=([A-Za-z0-9\\-]+)").find(page.body)?.groupValues?.get(1)
            ?: throw AbrpException("ABRP QR kodu alınamadı (${page.code})", page.code)
        return AbrpLoginSession("https://abetterrouteplanner.com/?connect_session_token=$token", token, session, verifier, cookies)
    }

    fun isApproved(s: AbrpLoginSession): Boolean {
        val r = AbrpHttp.request("GET", "$ACCOUNTS/login/abrp/status?code=${s.connectToken}", cookies = s.cookies)
        if (r.code !in 200..299) return false
        return runCatching { JSONObject(r.body).optBoolean("approved", false) }.getOrDefault(false)
    }

    fun finish(s: AbrpLoginSession): AbrpTokens {
        val csrf = s.cookies["_csrf"] ?: s.cookies.entries.firstOrNull { it.key.contains("csrf", true) }?.value.orEmpty()
        val post = AbrpHttp.request(
            "POST", "$ACCOUNTS/login/abrp",
            mapOf("Content-Type" to "application/x-www-form-urlencoded"),
            AbrpHttp.form("session" to s.session, "csrf" to csrf), s.cookies,
        )
        val code = Regex("[?&]code=([^&#\\s]+)").find(post.header("Location").orEmpty())?.groupValues?.get(1)
            ?: throw AbrpException("ABRP onayı tamamlanamadı (${post.code})", post.code)
        return token(
            AbrpHttp.form(
                "grant_type" to "authorization_code", "code" to code, "redirect_uri" to REDIRECT,
                "client_id" to "app", "code_verifier" to s.verifier,
            ),
        )
    }

    fun refresh(refreshToken: String): AbrpTokens =
        token(AbrpHttp.form("grant_type" to "refresh_token", "refresh_token" to refreshToken, "client_id" to "app"))

    private fun token(form: String): AbrpTokens {
        val r = AbrpHttp.request("POST", "$ACCOUNTS/token", mapOf("Content-Type" to "application/x-www-form-urlencoded"), form)
        if (r.code !in 200..299) {
            val invalid = r.body.contains("invalid_grant") || r.code == 400 || r.code == 401
            throw AbrpException("ABRP token hatası (${r.code})", r.code, authProblem = invalid)
        }
        val j = JSONObject(r.body)
        val access = j.optString("access_token").takeIf { it.isNotEmpty() }
            ?: throw AbrpException("ABRP token yanıtı geçersiz")
        val expires = j.optLong("expires_in", 900L)
        return AbrpTokens(access, j.optString("refresh_token").takeIf { it.isNotEmpty() }, System.currentTimeMillis() + expires * 1000)
    }
}

data class AbrpVehicleSnapshot(
    val vehicleId: Int?,
    val typeCode: String,
    val refConsumption: Double?,
    val tlmSocPercent: Double? = null,
    val tlmLat: Double? = null,
    val tlmLon: Double? = null,
    val tlmUtcSeconds: Long? = null,
)

data class AbrpPlanResult(
    val finalArrivalPercent: Double,
    val directNoChargePercent: Double,
    val chargeStops: Int,
    val belowZero: Boolean,
    val resolvedLat: Double? = null,
    val resolvedLon: Double? = null,
    val resolvedName: String? = null,
    val durationSec: Long? = null,
    val distanceMeters: Long? = null,
)

object AbrpApi {
    private const val BASE = "https://api.iternio.com"
    @Volatile private var apiKey = "f4128c06-5e39-4852-95f9-3286712a9f3a"
    @Volatile private var appVersion = "8.0.0"
    @Volatile private var scrapedAtMs = 0L

    fun defaultMg4TypeCode(maxChargeWh: Long?): String = when {
        maxChargeWh != null && maxChargeWh in 20_000L..55_000L -> "mg:mg4:22:51"
        maxChargeWh != null && maxChargeWh >= 72_000L -> "mg:mg4:23:77:luxury"
        else -> "mg:mg4:22:64:luxury"
    }

    private fun headers(session: String?): Map<String, String> = buildMap {
        put("Accept", "application/json")
        put("Content-Type", "application/json")
        put("Authorization", "APIKEY $apiKey")
        put("X-API-KEY", apiKey)
        put("x-abrp-version", appVersion)
        put("Origin", "https://abetterrouteplanner.com")
        put("Referer", "https://abetterrouteplanner.com/")
        if (!session.isNullOrBlank()) put("X-ABRP-SESSION", session)
    }

    /** Re-reads the public web key/version from the ABRP web bundle (at most once every 30 min after 401/403). */
    @Synchronized
    private fun scrapeMetadata(): Boolean {
        val now = System.currentTimeMillis()
        if (now - scrapedAtMs < 30 * 60_000L) return false
        scrapedAtMs = now
        return runCatching {
            val home = AbrpHttp.request("GET", "https://abetterrouteplanner.com/").body
            val queue = ArrayDeque<String>()
            Regex("src=\"(/_expo/static/js/[^\"]+\\.js)\"").findAll(home).forEach { queue.addLast(it.groupValues[1]) }
            if (queue.isEmpty()) return false
            var changed = false
            val seen = mutableSetOf<String>()
            var fetched = 0
            while (queue.isNotEmpty() && fetched < 8) {
                val path = queue.removeFirst()
                if (!seen.add(path)) continue
                fetched++
                val js = AbrpHttp.request("GET", "https://abetterrouteplanner.com$path").body
                Regex("API_KEY:'([0-9a-fA-F-]{16,})'").find(js)?.groupValues?.get(1)?.let {
                    if (it != apiKey) changed = true
                    apiKey = it
                }
                Regex("version:\"(\\d+\\.\\d+\\.\\d+)\",buildNumber:\"(\\d+)\"").find(js)?.groupValues?.get(1)?.let {
                    appVersion = it
                }
                if (changed) break
                Regex("/_expo/static/js/[\\w./-]+\\.js").findAll(js).map { it.value }.filter { it !in seen }.take(8).forEach {
                    queue.addLast(it)
                }
            }
            changed
        }.getOrDefault(false)
    }

    private fun <T> withKeyRetry(block: () -> T): T {
        try {
            return block()
        } catch (e: AbrpException) {
            if ((e.code == 401 || e.code == 403) && scrapeMetadata()) return block()
            throw e
        }
    }

    fun vehicle(accessToken: String): AbrpVehicleSnapshot = withKeyRetry {
        val r = AbrpHttp.request(
            "POST", "$BASE/1/session/get_tlm", headers(null),
            JSONObject().put("session_id", accessToken).toString(),
        )
        if (r.code !in 200..299) throw AbrpException("ABRP araç bilgisi alınamadı (${r.code})", r.code)
        val result = JSONObject(r.body).optJSONArray("result") ?: JSONArray()
        var chosen: JSONObject? = null
        for (i in 0 until result.length()) {
            val v = result.optJSONObject(i) ?: continue
            if (v.optString("car_model").isEmpty()) continue
            if (chosen == null) chosen = v
            if (v.optString("car_model").startsWith("mg", ignoreCase = true)) {
                chosen = v
                break
            }
        }
        val v = chosen ?: throw AbrpException("ABRP hesabında araç bulunamadı")
        val vid = v.optInt("vehicle_id", -1).takeIf { it > 0 }
        val tlm = v.optJSONObject("tlm")
        val ref = tlm?.optDouble("calib_ref_cons", Double.NaN)?.takeIf { !it.isNaN() && it > 0 }
        val soc = tlm?.takeIf { it.has("soc") }?.optDouble("soc", Double.NaN)
            ?.takeIf { !it.isNaN() && it in 0.0..100.0 }
        val lat = tlm?.takeIf { it.has("lat") }?.optDouble("lat", Double.NaN)
            ?.takeIf { !it.isNaN() && it in -90.0..90.0 && it != 0.0 }
        val lon = tlm?.takeIf { it.has("lon") }?.optDouble("lon", Double.NaN)
            ?.takeIf { !it.isNaN() && it in -180.0..180.0 && it != 0.0 }
        val tlmUtc = maxOf(
            tlm?.optLong("utc", 0L) ?: 0L,
            v.optLong("tlm_time", 0L),
            tlm?.optJSONObject("timestamps")?.optLong("lat", 0L) ?: 0L,
        ).takeIf { it > 0L }
        AbrpVehicleSnapshot(
            vehicleId = vid,
            typeCode = v.optString("car_model"),
            refConsumption = ref,
            tlmSocPercent = soc,
            tlmLat = lat,
            tlmLon = lon,
            tlmUtcSeconds = tlmUtc,
        )
    }

    private data class PlanAttempt(
        val path: String,
        val useVehicleId: Boolean,
        val withSession: Boolean,
        val withWeatherAndTraffic: Boolean,
        val includeRefCons: Boolean,
    )

    private fun buildPlanBody(
        vehicle: AbrpVehicleSnapshot,
        socPercent: Double,
        lat: Double,
        lon: Double,
        dest: AbrpTarget,
        attempt: PlanAttempt,
    ): String {
        val startPoint = JSONObject()
            .put("location", JSONObject().put("type", "COORDINATES").put("lat", lat).put("long", lon))
            .put("name", "Start")

        val endLocation = if (dest.hasCoordinates) {
            JSONObject().put("type", "COORDINATES").put("lat", dest.lat).put("long", dest.lon)
        } else {
            val addr = dest.address?.takeIf { it.isNotBlank() }
                ?: dest.name?.takeIf { it.isNotBlank() }
                ?: throw AbrpException("Hedef adresi boş")
            JSONObject().put("type", "ADDRESS").put("value", addr)
        }
        val endPoint = JSONObject().put("location", endLocation)
            .apply { dest.name?.takeIf { it.isNotBlank() }?.let { put("name", it) } }

        val identifier = if (attempt.useVehicleId && vehicle.vehicleId != null) {
            JSONObject().put("type", "VEHICLE_ID").put("value", vehicle.vehicleId)
        } else {
            JSONObject().put("type", "TYPECODE").put("value", vehicle.typeCode)
        }
        val veh = JSONObject()
            .put("identifier", identifier)
            .put("currentSocFrac", (socPercent / 100.0).coerceIn(0.01, 1.0))
        if (attempt.includeRefCons && !attempt.useVehicleId) {
            vehicle.refConsumption?.let { veh.put("referenceConsumption", it) }
        }

        val root = JSONObject()
            .put("destinations", JSONArray().put(startPoint).put(endPoint))
            .put("vehicle", veh)
            .put(
                "charging",
                JSONObject()
                    .put("minimumDestinationSocFrac", 0.01)
                    .put("minimumChargerArrivalSocFrac", 0.05),
            )
        if (attempt.withWeatherAndTraffic) {
            root.put("weather", JSONObject().put("type", "REAL_TIME"))
            root.put("traffic", "REAL_TIME")
        } else {
            root.put("weather", JSONObject().put("type", "REAL_TIME"))
        }
        return root.toString()
    }

    fun plan(
        accessToken: String?,
        vehicle: AbrpVehicleSnapshot,
        socPercent: Double,
        lat: Double,
        lon: Double,
        dest: AbrpTarget,
    ): AbrpPlanResult = withKeyRetry {
        val attempts = buildList {
            if (!accessToken.isNullOrBlank() && vehicle.vehicleId != null) {
                add(PlanAttempt("/2/abrp/plan", useVehicleId = true, withSession = true, withWeatherAndTraffic = true, includeRefCons = false))
                add(PlanAttempt("/2/abrp/plan", useVehicleId = true, withSession = true, withWeatherAndTraffic = false, includeRefCons = false))
            }
            if (!accessToken.isNullOrBlank()) {
                add(PlanAttempt("/2/abrp/plan", useVehicleId = false, withSession = true, withWeatherAndTraffic = true, includeRefCons = true))
            }
            add(PlanAttempt("/2/abrp/plan", useVehicleId = false, withSession = false, withWeatherAndTraffic = true, includeRefCons = true))
            add(PlanAttempt("/2/abrp/plan", useVehicleId = false, withSession = false, withWeatherAndTraffic = false, includeRefCons = false))
            add(PlanAttempt("/2/plan", useVehicleId = false, withSession = false, withWeatherAndTraffic = false, includeRefCons = true))
            add(PlanAttempt("/2/plan", useVehicleId = false, withSession = false, withWeatherAndTraffic = false, includeRefCons = false))
        }

        var last: AbrpException? = null
        for (attempt in attempts) {
            try {
                val r = AbrpHttp.request(
                    "POST",
                    "$BASE${attempt.path}",
                    headers(if (attempt.withSession) accessToken else null),
                    buildPlanBody(vehicle, socPercent, lat, lon, dest, attempt),
                )
                if (r.code in 200..299) {
                    val parsed = parsePlan(r.body, socPercent)
                    if (parsed != null) return@withKeyRetry parsed
                    last = AbrpException("ABRP plan yanıtı çözülemedi")
                } else {
                    Log.w(
                        TAG,
                        "plan ${attempt.path} vid=${attempt.useVehicleId} sess=${attempt.withSession} " +
                            "wt=${attempt.withWeatherAndTraffic} -> ${r.code} ${r.body.take(200)}",
                    )
                    last = AbrpException("ABRP plan hatası (${r.code})", r.code)
                    if (r.code == 429) throw AbrpException("ABRP istek sınırı (429)", 429)
                }
            } catch (e: AbrpException) {
                throw e
            } catch (e: Exception) {
                last = AbrpException("ABRP bağlantı hatası: ${e.javaClass.simpleName}")
                break
            }
        }
        throw last ?: AbrpException("ABRP plan başarısız")
    }

    internal fun parsePlan(text: String, startSocPercent: Double): AbrpPlanResult? {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val routes = root.optJSONArray("routes") ?: return null
        var best: JSONObject? = null
        for (i in 0 until routes.length()) {
            val r = routes.optJSONObject(i) ?: continue
            if (best == null || (r.has("score") && best.has("score") && r.optDouble("score") < best.optDouble("score"))) {
                best = r
            }
        }
        val legs = best?.optJSONArray("legs") ?: return null
        if (legs.length() == 0) return null

        var stops = 0
        var below = false
        fun scanTags(arr: JSONArray?) {
            if (arr == null) return
            for (t in 0 until arr.length()) {
                if (arr.optString(t) == "ARRIVAL_SOC_BELOW_ZERO") below = true
            }
        }
        scanTags(best.optJSONArray("legTags"))
        scanTags(best.optJSONArray("tags"))
        for (i in 0 until legs.length()) {
            val leg = legs.optJSONObject(i) ?: continue
            if (leg.optJSONObject("origin")?.optString("type") == "ADDED_CHARGER") stops++
            scanTags(leg.optJSONArray("legTags"))
            scanTags(leg.optJSONArray("tags"))
        }

        val last = legs.optJSONObject(legs.length() - 1) ?: return null
        val targetOrigin = last.optJSONObject("destination")?.takeIf { it.has("arrivalSocFrac") }
            ?: last.optJSONObject("origin")?.takeIf { it.has("arrivalSocFrac") }
            ?: return null
        val frac = targetOrigin.optDouble("arrivalSocFrac", Double.NaN)
        if (frac.isNaN()) return null
        val finalPct = frac * 100.0

        val summary = best.optJSONObject("summary")
        val consumedSoc = summary
            ?.takeIf { it.has("consumedSoc") }
            ?.optDouble("consumedSoc", Double.NaN)
            ?.takeIf { !it.isNaN() }
        val durationSec = summary?.takeIf { it.has("durationSec") }?.optLong("durationSec", -1L)
            ?.takeIf { it > 0L }
            ?: summary?.takeIf { it.has("driveDurationSec") }?.optLong("driveDurationSec", -1L)
                ?.takeIf { it > 0L }
        val distanceMeters = summary?.takeIf { it.has("distanceM") }?.optLong("distanceM", -1L)
            ?.takeIf { it > 0L }
            ?: summary?.takeIf { it.has("driveDistanceM") }?.optLong("driveDistanceM", -1L)
                ?.takeIf { it > 0L }
        val directPct = if (stops > 0 && consumedSoc != null) {
            startSocPercent - consumedSoc
        } else {
            finalPct
        }

        val resolvedLat = targetOrigin.takeIf { it.has("lat") }?.optDouble("lat", Double.NaN)
            ?.takeIf { !it.isNaN() && it in -90.0..90.0 && it != 0.0 }
        val resolvedLon = targetOrigin.takeIf { it.has("long") }?.optDouble("long", Double.NaN)
            ?.takeIf { !it.isNaN() && it in -180.0..180.0 && it != 0.0 }
        val resolvedName = targetOrigin.optString("name", "").trim()
            .takeIf { it.isNotEmpty() && !it.equals("Hedef", ignoreCase = true) }

        return AbrpPlanResult(
            finalArrivalPercent = finalPct,
            directNoChargePercent = directPct,
            chargeStops = stops,
            belowZero = below || frac < 0.0,
            resolvedLat = resolvedLat,
            resolvedLon = resolvedLon,
            resolvedName = resolvedName,
            durationSec = durationSec,
            distanceMeters = distanceMeters,
        )
    }
}
