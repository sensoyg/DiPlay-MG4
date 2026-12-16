package com.shilapi.xcertplay.vehicle.abrp

import android.content.Context
import android.content.SharedPreferences

/** Destination extracted from a Yandex / Google / Apple Maps share link or address. */
data class AbrpTarget(
    val lat: Double? = null,
    val lon: Double? = null,
    val name: String? = null,
    val address: String? = null,
) {
    val hasCoordinates: Boolean
        get() = lat != null && lon != null &&
            lat in -90.0..90.0 && lon in -180.0..180.0 &&
            !(lat == 0.0 && lon == 0.0)
}

/** Persistent state for the ABRP arrival-charge feature (own prefs file; nothing else shares it). */
object AbrpArrivalSettings {
    private const val FILE = "diplay_abrp_arrival"
    private fun prefs(c: Context): SharedPreferences = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun enabled(c: Context) = prefs(c).getBoolean("enabled", true)
    fun setEnabled(c: Context, v: Boolean) = prefs(c).edit().putBoolean("enabled", v).apply()

    fun refreshToken(c: Context): String? = prefs(c).getString("refresh", null)?.takeIf { it.isNotBlank() }
    fun setRefreshToken(c: Context, v: String?) {
        prefs(c).edit().apply { if (v == null) remove("refresh") else putString("refresh", v) }.apply()
    }
    fun linked(c: Context) = refreshToken(c) != null

    fun vehicleId(c: Context): Int? = prefs(c).getInt("vid", -1).takeIf { it > 0 }
    fun vehicleType(c: Context): String? = prefs(c).getString("typecode", null)?.takeIf { it.isNotBlank() }
    fun refConsumption(c: Context): Double? = prefs(c).getString("refcons", null)?.toDoubleOrNull()
    fun setVehicle(c: Context, vehicleId: Int?, type: String?, refCons: Double?) {
        prefs(c).edit().apply {
            if (vehicleId != null && vehicleId > 0) putInt("vid", vehicleId) else remove("vid")
            if (type.isNullOrBlank()) remove("typecode") else putString("typecode", type)
            if (refCons == null || refCons.isNaN()) remove("refcons") else putString("refcons", refCons.toString())
        }.apply()
    }

    fun destination(c: Context): AbrpTarget? {
        val p = prefs(c)
        val lat = p.getString("dlat", null)?.toDoubleOrNull()
        val lon = p.getString("dlon", null)?.toDoubleOrNull()
        val name = p.getString("dname", null)?.takeIf { it.isNotBlank() }
        val address = p.getString("daddr", null)?.takeIf { it.isNotBlank() }
        if ((lat == null || lon == null) && address == null) return null
        return AbrpTarget(lat = lat, lon = lon, name = name, address = address)
    }

    fun destinationTime(c: Context) = prefs(c).getLong("dtime", 0L)

    fun setDestination(c: Context, t: AbrpTarget?, preserveTime: Boolean = false) {
        val p = prefs(c)
        val existingTime = if (preserveTime) p.getLong("dtime", 0L).takeIf { it > 0L } else null
        p.edit().apply {
            if (t == null) {
                remove("dlat"); remove("dlon"); remove("dname"); remove("daddr"); remove("dtime")
            } else {
                if (t.lat != null && t.lon != null) {
                    putString("dlat", t.lat.toString())
                    putString("dlon", t.lon.toString())
                } else {
                    remove("dlat"); remove("dlon")
                }
                if (t.name.isNullOrBlank()) remove("dname") else putString("dname", t.name)
                if (t.address.isNullOrBlank()) remove("daddr") else putString("daddr", t.address)
                putLong("dtime", existingTime ?: System.currentTimeMillis())
            }
        }.apply()
    }

    fun badgeOffsetX(c: Context): Int? = prefs(c).takeIf { it.contains("badge_x") }?.getInt("badge_x", 0)
    fun badgeOffsetY(c: Context): Int? = prefs(c).takeIf { it.contains("badge_y") }?.getInt("badge_y", 0)
    fun setBadgeOffset(c: Context, x: Int?, y: Int?) {
        prefs(c).edit().apply {
            if (x == null || y == null) {
                remove("badge_x"); remove("badge_y")
            } else {
                putInt("badge_x", x); putInt("badge_y", y)
            }
        }.apply()
    }
}
