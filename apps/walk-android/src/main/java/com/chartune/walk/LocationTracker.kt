package com.chartune.walk

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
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
    private val minDistanceM: Float = 1f,
) {
    private val appContext = context.applicationContext
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private var listener: LocationListener? = null
    private var lastEmittedUtcMs: Long = 0L
    private var lastFix: LocationFix? = null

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
                emit(location, onFix)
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
                    minDistanceM,
                    locationListener,
                    Looper.getMainLooper(),
                )
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    minIntervalMs,
                    minDistanceM,
                    locationListener,
                    Looper.getMainLooper(),
                )
            }
            // Seed the UI/engine immediately with the freshest cached fix.
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .mapNotNull { provider ->
                    runCatching { locationManager.getLastKnownLocation(provider) }
                        .getOrNull()
                }
                .maxByOrNull { it.time }
                ?.let { emit(it, onFix, force = true) }
        } catch (e: SecurityException) {
            stop()
            return false
        }
        return true
    }

    fun stop() {
        listener?.let { locationManager.removeUpdates(it) }
        listener = null
    }

    private fun emit(location: Location, onFix: (LocationFix) -> Unit, force: Boolean = false) {
        val timestampUtcMs = if (location.time > 0) location.time else System.currentTimeMillis()
        if (!force && timestampUtcMs - lastEmittedUtcMs < minIntervalMs) return
        val fix = LocationFix(
            point = GeoPoint(latWgs84 = location.latitude, lngWgs84 = location.longitude),
            timestampUtcMs = timestampUtcMs,
            speedMps = if (location.hasSpeed()) location.speed else derivedSpeedMps(location),
            headingDeg = if (location.hasBearing()) location.bearing else 0f,
            accuracyM = if (location.hasAccuracy()) location.accuracy else Float.MAX_VALUE,
            elapsedRealtimeMs = if (force) null else location.elapsedRealtimeNanos / 1_000_000L,
        )
        lastEmittedUtcMs = timestampUtcMs
        lastFix = fix
        onFix(fix)
    }

    private fun derivedSpeedMps(location: Location): Float {
        val previous = lastFix ?: return 0f
        val elapsedMs = location.time - previous.timestampUtcMs
        if (elapsedMs <= 0) return 0f
        val distanceM = GeoMath.haversineMeters(
            previous.point,
            GeoPoint(location.latitude, location.longitude),
        )
        return (distanceM * 1000.0 / elapsedMs).toFloat()
    }
}
