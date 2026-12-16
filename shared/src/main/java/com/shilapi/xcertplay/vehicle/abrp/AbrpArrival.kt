package com.shilapi.xcertplay.vehicle.abrp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.vehicle.Mg4Vehicle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

data class AbrpArrivalState(
    val arrivalPercent: Int,
    val directPercent: Int,
    val chargeStops: Int,
    val belowZero: Boolean,
    val destinationName: String?,
    val atElapsed: Long,
    val durationSec: Long? = null,
    val distanceMeters: Long? = null,
    val atWallMs: Long = System.currentTimeMillis(),
)

/**
 * Asks ABRP's planner for the arrival state of charge to the destination the user shared from
 * Yandex / Google / Apple Maps. ABRP's own map and route are never shown.
 */
object AbrpArrival {
    private const val TAG = "AbrpArrival"
    private const val TICK_SECONDS = 20L
    private const val REFRESH_MILLIS = 90_000L
    private const val STALE_MILLIS = 15 * 60_000L
    private const val DESTINATION_TTL_MILLIS = 12 * 3_600_000L
    private const val ARRIVED_METERS = 50f
    private const val ROUTE_ENDED_GRACE_MILLIS = 120_000L
    private const val TLM_REFRESH_MILLIS = 30_000L

    fun interface Listener {
        fun onArrival(state: AbrpArrivalState?)
    }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val main = Handler(Looper.getMainLooper())
    private val latestFixes = ConcurrentHashMap<String, Location>()
    private val candidateProviders = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)

    @Volatile private var app: Context? = null
    @Volatile private var executor: ScheduledExecutorService? = null
    @Volatile var state: AbrpArrivalState? = null
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile private var lastAttempt = 0L
    @Volatile private var forced = false
    @Volatile private var locationSubscribed = false
    @Volatile private var destinationSetElapsed = 0L
    @Volatile private var maxDistanceObservedMeters = 0f
    @Volatile private var carPlayRouteActiveSinceElapsed = 0L
    @Volatile private var carPlayRouteEndedAtElapsed = 0L
    @Volatile private var shortcutOrigin: Triple<Double, Double, Long>? = null
    @Volatile private var lastVehicleFetch = 0L

    private var accessToken: AbrpTokens? = null
    private var cachedVehicle: AbrpVehicleSnapshot? = null
    private var lastSoc = -1.0
    private var lastDestKey: String? = null

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val provider = location.provider ?: return
            if (isUsableLocation(location)) {
                latestFixes[provider] = location
            }
        }

        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onStatusChanged(provider: String, status: Int, extras: Bundle?) = Unit
    }

    fun addListener(l: Listener) {
        listeners.add(l)
        val s = state
        main.post { l.onArrival(s) }
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    @Synchronized
    fun start(context: Context) {
        val appCtx = context.applicationContext
        app = appCtx
        if (executor != null) {
            refreshNow()
            return
        }
        executor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "diplay-abrp-arrival").apply { isDaemon = true }
        }.also { ex ->
            ex.scheduleWithFixedDelay({ safeTick() }, 2, TICK_SECONDS, TimeUnit.SECONDS)
        }
    }

    @Synchronized
    fun stop() {
        app?.let { ensureLocationUpdates(it, active = false) }
        executor?.shutdownNow()
        executor = null
        publish(null)
    }

    /** Called after the destination or settings changed. */
    fun refreshNow() {
        forced = true
        executor?.execute { safeTick() }
    }

    fun setDestination(
        context: Context,
        target: AbrpTarget?,
        originLat: Double? = null,
        originLon: Double? = null,
    ) {
        val appCtx = context.applicationContext
        app = appCtx
        AbrpArrivalSettings.setDestination(appCtx, target)
        lastError = null
        lastDestKey = null
        maxDistanceObservedMeters = 0f
        carPlayRouteActiveSinceElapsed = 0L
        carPlayRouteEndedAtElapsed = 0L
        if (target == null) {
            shortcutOrigin = null
            destinationSetElapsed = 0L
            ensureLocationUpdates(appCtx, active = false)
            publish(null)
        } else {
            destinationSetElapsed = SystemClock.elapsedRealtime()
            shortcutOrigin = if (
                originLat != null && originLon != null &&
                originLat in -90.0..90.0 && originLon in -180.0..180.0 &&
                !(originLat == 0.0 && originLon == 0.0)
            ) {
                Triple(originLat, originLon, SystemClock.elapsedRealtime())
            } else {
                null
            }
            ensureLocationUpdates(appCtx, active = true)
            Mg4Vehicle.start(appCtx)
            if (executor == null) start(appCtx) else refreshNow()
        }
    }

    /** Clears the ABRP destination if active CarPlay guidance starts cleanly and stays inactive for 2 minutes. */
    fun onCarPlayRouteChanged(context: Context, hasActiveRoute: Boolean) {
        val appCtx = context.applicationContext
        if (AbrpArrivalSettings.destination(appCtx) == null) {
            carPlayRouteActiveSinceElapsed = 0L
            carPlayRouteEndedAtElapsed = 0L
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (hasActiveRoute) {
            carPlayRouteEndedAtElapsed = 0L
            if (carPlayRouteActiveSinceElapsed == 0L && now - destinationSetElapsed >= 15_000L) {
                carPlayRouteActiveSinceElapsed = now
            }
        } else {
            val activeSince = carPlayRouteActiveSinceElapsed
            if (activeSince > 0L && now - activeSince >= 20_000L && carPlayRouteEndedAtElapsed == 0L) {
                carPlayRouteEndedAtElapsed = now
            }
        }
    }

    private fun publish(s: AbrpArrivalState?) {
        state = s
        main.post { listeners.forEach { it.onArrival(s) } }
    }

    private fun safeTick() {
        try {
            tick()
        } catch (e: Throwable) {
            Log.w(TAG, "tick failed", e)
            if (!(e is AbrpException && e.authProblem)) {
                lastError = e.message ?: e.javaClass.simpleName
            }
        }
    }

    /** Starts or stops the feature according to the user's setting. */
    fun sync(context: Context) {
        val appCtx = context.applicationContext
        if (AbrpArrivalSettings.enabled(appCtx)) {
            AbrpTargetServer.start(appCtx)
            start(appCtx)
        } else {
            AbrpTargetServer.stop()
            stop()
        }
    }

    fun shutdown() {
        AbrpTargetServer.stop()
        stop()
    }

    private fun tick() {
        val c = app ?: return
        if (!AbrpArrivalSettings.enabled(c)) {
            ensureLocationUpdates(c, active = false)
            if (state != null) publish(null)
            return
        }
        val dest = AbrpArrivalSettings.destination(c)
        if (dest == null) {
            ensureLocationUpdates(c, active = false)
            if (state != null) publish(null)
            return
        }
        val age = System.currentTimeMillis() - AbrpArrivalSettings.destinationTime(c)
        if (age > DESTINATION_TTL_MILLIS) {
            setDestination(c, null)
            return
        }
        ensureLocationUpdates(c, active = true)
        Mg4Vehicle.start(c)

        val now = SystemClock.elapsedRealtime()
        val endedAt = carPlayRouteEndedAtElapsed
        if (endedAt > 0L && now - endedAt >= ROUTE_ENDED_GRACE_MILLIS) {
            Log.i(TAG, "CarPlay navigation stayed inactive for 2m; clearing ABRP destination")
            setDestination(c, null)
            return
        }
        val s = state
        if (s != null && now - s.atElapsed > STALE_MILLIS) publish(null)

        val localSoc = Mg4Vehicle.snapshot()?.batteryPercent
        val localLoc = bestLocation(c)

        if (dest.hasCoordinates && localLoc != null && System.currentTimeMillis() - localLoc.time <= 60_000L) {
            val dist = Location("d").apply {
                latitude = dest.lat!!
                longitude = dest.lon!!
            }.distanceTo(localLoc)
            if (dist > maxDistanceObservedMeters) maxDistanceObservedMeters = dist
            if (dist < ARRIVED_METERS && (now - destinationSetElapsed > 45_000L || maxDistanceObservedMeters > 350f)) {
                Log.i(TAG, "Arrived near destination (${dist.roundToInt()}m); clearing target")
                setDestination(c, null)
                return
            }
        }

        val key = if (dest.hasCoordinates) "${dest.lat},${dest.lon}" else "addr:${dest.address}"
        val destChanged = key != lastDestKey
        val socChanged = localSoc != null && lastSoc >= 0 && abs(localSoc - lastSoc) >= 1.0
        val needsInitialOrRetry = state == null && (now - lastAttempt >= TICK_SECONDS * 1_000L || lastAttempt == 0L)
        val due = now - lastAttempt >= REFRESH_MILLIS
        if (!(forced || destChanged || socChanged || needsInitialOrRetry || due)) return
        forced = false
        lastAttempt = now

        val token = if (AbrpArrivalSettings.linked(c)) {
            runCatching { ensureToken(c) }.getOrNull()
        } else {
            null
        }
        val shouldFetchTlm = token != null &&
            (cachedVehicle == null || localLoc == null || localSoc == null) &&
            (now - lastVehicleFetch >= TLM_REFRESH_MILLIS || cachedVehicle == null)
        val tlmVehicle = if (shouldFetchTlm && token != null) {
            lastVehicleFetch = now
            runCatching {
                AbrpApi.vehicle(token).also {
                    cachedVehicle = it
                    AbrpArrivalSettings.setVehicle(c, it.vehicleId, it.typeCode, it.refConsumption)
                }
            }.getOrNull()
        } else {
            null
        }

        val veh = tlmVehicle
            ?: cachedVehicle
            ?: AbrpArrivalSettings.vehicleType(c)?.let {
                AbrpVehicleSnapshot(
                    vehicleId = AbrpArrivalSettings.vehicleId(c),
                    typeCode = it,
                    refConsumption = AbrpArrivalSettings.refConsumption(c),
                )
            }
            ?: AbrpVehicleSnapshot(
                vehicleId = null,
                typeCode = AbrpApi.defaultMg4TypeCode(Mg4Vehicle.snapshot()?.maxChargeWh),
                refConsumption = null,
            )

        val origin: Pair<Double, Double>? = localLoc?.let { it.latitude to it.longitude }
            ?: shortcutOrigin?.takeIf { now - it.third <= 3 * 60_000L }?.let { it.first to it.second }
            ?: tlmVehicle?.takeIf {
                it.tlmLat != null && it.tlmLon != null &&
                    (it.tlmUtcSeconds == null || (System.currentTimeMillis() / 1000L - it.tlmUtcSeconds) <= 15 * 60L)
            }?.let { it.tlmLat!! to it.tlmLon!! }

        if (origin == null) {
            lastError = "Konum alınamadı"
            return
        }
        val effSoc = localSoc ?: tlmVehicle?.tlmSocPercent
        if (effSoc == null) {
            lastError = "Batarya yüzdesi okunamadı"
            return
        }

        try {
            val r = AbrpApi.plan(token, veh, effSoc, origin.first, origin.second, dest)
            if (!dest.hasCoordinates && r.resolvedLat != null && r.resolvedLon != null) {
                val geocoded = AbrpTarget(
                    lat = r.resolvedLat,
                    lon = r.resolvedLon,
                    name = dest.name ?: r.resolvedName,
                    address = dest.address,
                )
                AbrpArrivalSettings.setDestination(c, geocoded, preserveTime = true)
                lastDestKey = "${geocoded.lat},${geocoded.lon}"
            } else {
                lastDestKey = key
            }
            lastSoc = effSoc
            lastError = null
            publish(
                AbrpArrivalState(
                    arrivalPercent = r.finalArrivalPercent.roundToInt(),
                    directPercent = r.directNoChargePercent.roundToInt(),
                    chargeStops = r.chargeStops,
                    belowZero = r.belowZero,
                    destinationName = dest.name ?: r.resolvedName,
                    atElapsed = SystemClock.elapsedRealtime(),
                    durationSec = r.durationSec,
                    distanceMeters = r.distanceMeters,
                    atWallMs = System.currentTimeMillis(),
                ),
            )
        } catch (e: AbrpException) {
            lastError = e.message
            if (e.code in 400..499 && e.code != 429) {
                cachedVehicle = null
                AbrpArrivalSettings.setVehicle(c, null, null, null)
            }
            throw e
        }
    }

    private fun ensureToken(c: Context): String {
        val cached = accessToken
        if (cached != null && cached.expiresAtMillis - 60_000 > System.currentTimeMillis()) return cached.accessToken
        val refresh = AbrpArrivalSettings.refreshToken(c) ?: throw AbrpException("ABRP hesabı bağlı değil")
        val t = try {
            AbrpOAuth.refresh(refresh)
        } catch (e: AbrpException) {
            if (e.authProblem) lastError = "ABRP oturumu sona erdi, hesabı yeniden bağlayın"
            throw e
        }
        t.refreshToken?.let { AbrpArrivalSettings.setRefreshToken(c, it) }
        accessToken = t
        return t.accessToken
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun ensureLocationUpdates(c: Context, active: Boolean) {
        val lm = c.getSystemService(LocationManager::class.java) ?: return
        if (!active) {
            if (locationSubscribed) {
                locationSubscribed = false
                main.post { runCatching { lm.removeUpdates(locationListener) } }
                latestFixes.clear()
            }
            return
        }
        if (c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) return
        if (locationSubscribed) return
        locationSubscribed = true
        for (p in candidateProviders) {
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()?.takeIf(::isUsableLocation)?.let {
                latestFixes[p] = it
            }
        }
        main.post {
            if (!locationSubscribed) return@post
            for (p in candidateProviders) {
                runCatching {
                    lm.requestLocationUpdates(p, 5_000L, 20f, locationListener, Looper.getMainLooper())
                }
            }
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun bestLocation(c: Context): Location? {
        if (c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) return null
        val lm = c.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        var best: Location? = null
        val now = System.currentTimeMillis()
        for (l in latestFixes.values) {
            if (isUsableLocation(l) && (best == null || l.time > best!!.time)) best = l
        }
        val providers = (candidateProviders + runCatching { lm.getProviders(true) }.getOrDefault(emptyList())).distinct()
        for (p in providers) {
            val l = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (isUsableLocation(l) && (best == null || l.time > best!!.time)) best = l
        }
        return best?.takeIf { now - it.time <= 10 * 60_000L }
    }

    private fun isUsableLocation(l: Location): Boolean =
        !(l.latitude == 0.0 && l.longitude == 0.0) &&
            l.latitude in -90.0..90.0 &&
            l.longitude in -180.0..180.0

    fun badgeText(s: AbrpArrivalState?): String? {
        s ?: return null
        return when {
            (s.belowZero || s.arrivalPercent < 0) && s.chargeStops == 0 -> "⚡ <%0"
            s.chargeStops > 0 && s.belowZero -> "⚠ %${s.directPercent} · ${s.chargeStops}⚡"
            s.chargeStops > 0 -> "⚡ %${s.directPercent} · ${s.chargeStops}⚡→%${s.arrivalPercent}"
            else -> "⚡ %${s.arrivalPercent}"
        }
    }

    fun clusterText(s: AbrpArrivalState?): String? {
        s ?: return null
        return when {
            (s.belowZero || s.arrivalPercent < 0) && s.chargeStops == 0 -> "⚡<%0"
            s.chargeStops > 0 && s.belowZero -> "⚠%${s.directPercent}(+${s.chargeStops}⚡)"
            s.chargeStops > 0 -> "⚡%${s.directPercent}(+${s.chargeStops}⚡)"
            else -> "⚡%${s.arrivalPercent}"
        }
    }

    fun fallbackRouteSummary(s: AbrpArrivalState?): com.shilapi.xcertplay.hud.CarPlayRouteSummary? {
        s ?: return null
        val dur = s.durationSec?.takeIf { it > 0L } ?: return null
        val arrivalEpoch = (s.atWallMs / 1_000L) + dur
        return com.shilapi.xcertplay.hud.CarPlayRouteSummary(
            arrivalEpochSeconds = arrivalEpoch,
            remainingSeconds = dur,
            remainingMeters = s.distanceMeters,
        )
    }
}
