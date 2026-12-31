package com.chartune.walk

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * WGS-84 location feed from the platform LocationManager (no Play
 * Services dependency, keeping to the locked stack). GPS is primary;
 * the network provider fills in under tree cover / indoors. Callbacks
 * are throttled to one fix per [minIntervalMs] so the engine receives
 * its 100-500 ms environment cadence without flooding.
 *
 * Android Location coordinates are WGS-84; nothing here converts to
 * GCJ-02. That conversion exists only inside the AMap MapAdapter.
 */
class LocationTracker(
    context: Context,
    private val minIntervalMs: Long = 500L,
) {
    private val appContext = context.applicationContext
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private var listener: LocationListener? = null
    private var lastEmittedElapsedMs: Long? = null
    private var lastGpsElapsedMs: Long? = null

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED

    fun hasPrecisePermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Start emitting fixes. Returns false when permission is missing;
     * the UI is responsible for requesting it first.
     */
    fun start(onFix: (LocationFix) -> Unit): Boolean {
        if (!hasPermission()) return false
        stop()
        val locationListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (listener === this) emit(location, onFix)
            }

            @Deprecated("Required override on older API levels")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
                // Provider status does not change the fix stream contract.
            }

            override fun onProviderEnabled(provider: String) {
                // The other provider keeps the stream alive meanwhile.
            }

            override fun onProviderDisabled(provider: String) {
                // GPS loss is handled by the engine locking its current
                // segment; the network provider may still deliver.
            }
        }
        listener = locationListener
        try {
            if (hasPrecisePermission() &&
                locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            ) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    minIntervalMs,
                    0f, // Request fresh fixes even when stationary.
                    locationListener,
                    Looper.getMainLooper(),
                )
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    minIntervalMs,
                    0f,
                    locationListener,
                    Looper.getMainLooper(),
                )
            }
            // A recent cached fix can seed the UI only.
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .mapNotNull { provider ->
                    runCatching { locationManager.getLastKnownLocation(provider) }
                        .getOrNull()
                }
                .maxByOrNull { it.elapsedRealtimeNanos }
                ?.let { emit(it, onFix, force = true) }
        } catch (e: SecurityException) {
            stop()
            return false
        }
        return true
    }

    fun stop() {
        val previous = listener
        listener = null
        if (previous != null) {
            try {
                locationManager.removeUpdates(previous)
            } catch (_: SecurityException) {
                // Permission was revoked. Ignore any callbacks already queued.
            }
        }
        lastEmittedElapsedMs = null
        lastGpsElapsedMs = null
    }

    private fun emit(location: Location, onFix: (LocationFix) -> Unit, force: Boolean = false) {
        if (location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) return
        val sampledAtMs = location.elapsedRealtimeNanos / 1_000_000L
        if (SystemClock.elapsedRealtime() - sampledAtMs !in 0L..MAX_FIX_AGE_MS) return
        if (!force) {
            if (location.provider == LocationManager.GPS_PROVIDER) {
                if (sampledAtMs > (lastGpsElapsedMs ?: -1L)) lastGpsElapsedMs = sampledAtMs
            } else if (lastGpsElapsedMs?.let { sampledAtMs - it < GPS_PRIORITY_MS } == true) {
                // Do not interleave coarse fixes with a healthy GPS stream.
                return
            }
            val previous = lastEmittedElapsedMs
            if (previous != null && sampledAtMs - previous < minIntervalMs) return
            lastEmittedElapsedMs = sampledAtMs
        }
        val timestampUtcMs = if (location.time > 0) location.time else System.currentTimeMillis()
        val bearing = location.bearing.takeIf { location.hasBearing() && it in 0f..360f }
        val fix = LocationFix(
            point = GeoPoint(latWgs84 = location.latitude, lngWgs84 = location.longitude),
            timestampUtcMs = timestampUtcMs,
            // A cached fix or an unavailable speed is not evidence of a stop.
            speedMps = if (!force && location.hasSpeed() && location.speed.isFinite() &&
                location.speed >= 0f && location.hasAccuracy() && location.accuracy in 0f..65f
            ) location.speed else -1f,
            headingDeg = bearing ?: 0f,
            courseDeg = if (force) -1f else bearing ?: -1f,
            accuracyM = if (location.hasAccuracy()) location.accuracy else Float.MAX_VALUE,
            elapsedRealtimeMs = if (force) null else sampledAtMs,
        )
        onFix(fix)
    }

    companion object {
        internal const val MAX_FIX_AGE_MS = 15_000L
        private const val GPS_PRIORITY_MS = 3_000L
    }
}
