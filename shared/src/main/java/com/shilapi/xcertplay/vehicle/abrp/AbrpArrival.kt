package com.shilapi.xcertplay.vehicle.abrp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.vehicle.Mg4Vehicle
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class AbrpArrivalState(
    val arrivalPercent: Int,
    val chargeStops: Int,
    val belowZero: Boolean,
    val destinationName: String?,
    val atElapsed: Long,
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
    private const val ARRIVED_METERS = 250f

    fun interface Listener { fun onArrival(state: AbrpArrivalState?) }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var app: Context? = null
    @Volatile private var executor: ScheduledExecutorService? = null
    @Volatile var state: AbrpArrivalState? = null
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile private var lastAttempt = 0L
    @Volatile private var forced = false
    private var accessToken: AbrpTokens? = null
    private var vehicle: AbrpVehicle? = null
    private var lastSoc = -1.0
    private var lastDestKey: String? = null

    fun addListener(l: Listener) {
        listeners.add(l)
        val s = state
        main.post { l.onArrival(s) }
    }
    fun removeListener(l: Listener) { listeners.remove(l) }

    @Synchronized
    fun start(context: Context) {
        app = context.applicationContext
        if (executor != null) { refreshNow(); return }
        executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "diplay-abrp-arrival").apply { isDaemon = true } }
            .also { ex -> ex.scheduleWithFixedDelay({ safeTick() }, 3, TICK_SECONDS, TimeUnit.SECONDS) }
    }

    @Synchronized
    fun stop() {
        executor?.shutdownNow()
        executor = null
        publish(null)
    }

    /** Called after the destination or settings changed. */
    fun refreshNow() {
        forced = true
        executor?.execute { safeTick() }
    }

    fun setDestination(context: Context, target: AbrpTarget?) {
        AbrpArrivalSettings.setDestination(context, target)
        lastError = null
        if (target == null) publish(null) else { app = app ?: context.applicationContext; refreshNow() }
    }

    private fun publish(s: AbrpArrivalState?) {
        state = s
        main.post { listeners.forEach { it.onArrival(s) } }
    }

    private fun safeTick() {
        try { tick() } catch (e: Throwable) {
            Log.w(TAG, "tick failed", e)
            if (!(e is AbrpException && e.authProblem)) lastError = e.message ?: e.javaClass.simpleName
        }
    }

    /** Starts or stops the feature according to the user's setting. */
    fun sync(context: Context) {
        if (AbrpArrivalSettings.enabled(context)) {
            AbrpTargetServer.start(context)
            start(context)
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
        if (!AbrpArrivalSettings.enabled(c) || !AbrpArrivalSettings.linked(c)) {
            if (state != null) publish(null)
            return
        }
        val dest = AbrpArrivalSettings.destination(c)
        if (dest == null) {
            if (state != null) publish(null)
            return
        }
        val age = System.currentTimeMillis() - AbrpArrivalSettings.destinationTime(c)
        if (age > DESTINATION_TTL_MILLIS) { AbrpArrivalSettings.setDestination(c, null); publish(null); return }
        val now = SystemClock.elapsedRealtime()
        val s = state
        if (s != null && now - s.atElapsed > STALE_MILLIS) publish(null)

        val soc = Mg4Vehicle.snapshot()?.batteryPercent
        val loc = bestLocation(c)
        if (loc == null) { lastError = "Konum alınamadı"; return }
        if (Location("d").apply { latitude = dest.lat; longitude = dest.lon }.distanceTo(loc) < ARRIVED_METERS) {
            AbrpArrivalSettings.setDestination(c, null); publish(null); return
        }
        if (soc == null) { lastError = "Batarya yüzdesi okunamadı"; return }

        val key = "${dest.lat},${dest.lon}"
        val destChanged = key != lastDestKey
        val socChanged = lastSoc >= 0 && kotlin.math.abs(soc - lastSoc) >= 1.0
        val due = now - lastAttempt >= REFRESH_MILLIS
        if (!(forced || destChanged || socChanged || due)) return
        forced = false
        lastAttempt = now

        val token = ensureToken(c)
        val veh = vehicle ?: (
            AbrpArrivalSettings.vehicleType(c)?.let { AbrpVehicle(it, AbrpArrivalSettings.refConsumption(c)) }
                ?: AbrpApi.vehicle(token).also { AbrpArrivalSettings.setVehicle(c, it.typeCode, it.refConsumption) }
            ).also { vehicle = it }
        try {
            val r = AbrpApi.plan(token, veh, soc, loc.latitude, loc.longitude, dest)
            lastDestKey = key
            lastSoc = soc
            lastError = null
            publish(AbrpArrivalState(r.arrivalPercent.roundToInt(), r.chargeStops, r.belowZero, dest.name, SystemClock.elapsedRealtime()))
        } catch (e: AbrpException) {
            lastError = e.message
            // A rejected vehicle type may be stale (user changed car in ABRP): re-read it next time.
            if (e.code in 400..499 && e.code != 429) { vehicle = null; AbrpArrivalSettings.setVehicle(c, null, null) }
            throw e
        }
    }

    private fun ensureToken(c: Context): String {
        val cached = accessToken
        if (cached != null && cached.expiresAtMillis - 60_000 > System.currentTimeMillis()) return cached.accessToken
        val refresh = AbrpArrivalSettings.refreshToken(c) ?: throw AbrpException("ABRP hesabı bağlı değil")
        val t = try { AbrpOAuth.refresh(refresh) } catch (e: AbrpException) {
            if (e.authProblem) lastError = "ABRP oturumu sona erdi, hesabı yeniden bağlayın"
            throw e
        }
        t.refreshToken?.let { AbrpArrivalSettings.setRefreshToken(c, it) }
        accessToken = t
        return t.accessToken
    }

    private fun bestLocation(c: Context): Location? {
        if (c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val lm = c.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        var best: Location? = null
        for (p in runCatching { lm.getProviders(true) }.getOrDefault(emptyList())) {
            val l = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (best == null || l.time > best.time) best = l
        }
        return best?.takeIf { System.currentTimeMillis() - it.time <= 10 * 60_000L }
    }

    fun badgeText(s: AbrpArrivalState?): String? {
        s ?: return null
        val stops = if (s.chargeStops > 0) " +${s.chargeStops}⚡" else ""
        return if (s.belowZero || s.arrivalPercent < 0) "⚠ <0%$stops" else "→ ${s.arrivalPercent}%$stops"
    }
}
