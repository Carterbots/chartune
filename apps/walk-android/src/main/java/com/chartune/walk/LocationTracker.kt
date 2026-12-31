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
 * Services dependency). Discovery prefers network fixes; high frequency
 * updates with zero minimum displacement are reserved for active sessions.
 *
 * Android Location coordinates are WGS-84; nothing here converts to
 * GCJ-02. That conversion exists only inside the AMap MapAdapter.
 */
class LocationTracker(context: Context) {
    enum class Purpose(val minIntervalMs: Long, val requestPrecise: Boolean, val seedCache: Boolean) {
        DISCOVERY(3_000L, false, true),
        PREPARATION(1_000L, true, true),
        AUTHORING(1_000L, true, false),
        WALKING(500L, true, false),
        RECORDING(500L, true, false),
    }
    private val appContext = context.applicationContext
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private var listener: LocationListener? = null
    private var lastEmittedElapsedMs: Long? = null
    private var lastGpsElapsedMs: Long? = null
    var activePurpose: Purpose? = null
        private set
    private var acceptedAfterElapsedMs = 0L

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
     * Returns false when permission or a usable provider is missing.
     * Listener identity and sample time both isolate successive registrations.
     */
    fun start(purpose: Purpose, onFix: (LocationFix) -> Unit): Boolean {
        stop()
        if (!hasPermission() || (purpose == Purpose.RECORDING && !hasPrecisePermission())) return false
        activePurpose = purpose
        acceptedAfterElapsedMs = SystemClock.elapsedRealtime()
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
            val providers = mutableListOf<String>()
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                providers += LocationManager.NETWORK_PROVIDER
            }
            // Devices without a network provider must still be able to discover works.
            if ((purpose.requestPrecise || providers.isEmpty()) && hasPrecisePermission() &&
                locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            ) providers += LocationManager.GPS_PROVIDER
            if (providers.isEmpty()) {
                stop()
                return false
            }
            for (provider in providers) {
                locationManager.requestLocationUpdates(
                    provider, purpose.minIntervalMs,
                    if (purpose == Purpose.DISCOVERY) 50f else 0f,
                    locationListener, Looper.getMainLooper(),
                )
            }
            // Cached coordinates seed discovery/preparation UI only. Authoring,
            // walking and recording require a measurement delivered after start.
            if (purpose.seedCache) providers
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
        activePurpose = null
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
        val purpose = activePurpose ?: return
        if ((purpose == Purpose.AUTHORING || purpose == Purpose.RECORDING) &&
            (!location.hasAccuracy() || !location.accuracy.isFinite() ||
                location.accuracy <= 0f || location.accuracy > 65f)
        ) return
        val sampledAtMs = location.elapsedRealtimeNanos / 1_000_000L
        if (SystemClock.elapsedRealtime() - sampledAtMs !in 0L..MAX_FIX_AGE_MS) return
        if (!force) {
            if (sampledAtMs <= acceptedAfterElapsedMs) return
            if (location.provider == LocationManager.GPS_PROVIDER) {
                if (sampledAtMs > (lastGpsElapsedMs ?: -1L)) lastGpsElapsedMs = sampledAtMs
            } else if (lastGpsElapsedMs?.let { sampledAtMs - it < GPS_PRIORITY_MS } == true) {
                // Do not interleave coarse fixes with a healthy GPS stream.
                return
            }
            val previous = lastEmittedElapsedMs
            if (previous != null && sampledAtMs - previous < purpose.minIntervalMs) return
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
            guidanceCourseDeg = bearing?.takeIf {
                !force && location.hasBearingAccuracy() && location.bearingAccuracyDegrees in 0f..25f
            } ?: -1f,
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
