package com.shilapi.xcertplay.vehicle.abrp

import android.content.Context
import android.content.SharedPreferences

/** Persistent state for the ABRP arrival-charge feature (own prefs file; nothing else shares it). */
object AbrpArrivalSettings {
    private const val FILE = "diplay_abrp_arrival"
    private fun prefs(c: Context): SharedPreferences = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun enabled(c: Context) = prefs(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, v: Boolean) = prefs(c).edit().putBoolean("enabled", v).apply()

    fun refreshToken(c: Context): String? = prefs(c).getString("refresh", null)?.takeIf { it.isNotBlank() }
    fun setRefreshToken(c: Context, v: String?) {
        prefs(c).edit().apply { if (v == null) remove("refresh") else putString("refresh", v) }.apply()
    }
    fun linked(c: Context) = refreshToken(c) != null

    fun vehicleType(c: Context): String? = prefs(c).getString("typecode", null)
    fun refConsumption(c: Context): Double? = prefs(c).getString("refcons", null)?.toDoubleOrNull()
    fun setVehicle(c: Context, type: String?, refCons: Double?) {
        prefs(c).edit().putString("typecode", type).putString("refcons", refCons?.toString()).apply()
    }

    fun destination(c: Context): AbrpTarget? {
        val p = prefs(c)
        val lat = p.getString("dlat", null)?.toDoubleOrNull() ?: return null
        val lon = p.getString("dlon", null)?.toDoubleOrNull() ?: return null
        return AbrpTarget(lat, lon, p.getString("dname", null))
    }
    fun destinationTime(c: Context) = prefs(c).getLong("dtime", 0L)
    fun setDestination(c: Context, t: AbrpTarget?) {
        prefs(c).edit().apply {
            if (t == null) { remove("dlat"); remove("dlon"); remove("dname"); remove("dtime") }
            else {
                putString("dlat", t.lat.toString()); putString("dlon", t.lon.toString())
                putString("dname", t.name); putLong("dtime", System.currentTimeMillis())
            }
        }.apply()
    }
}
