package com.chartune.walk

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Shared model types. Iron rules (SPEC section 4): every coordinate
 * outside a MapAdapter is WGS-84 and named lat/lng explicitly, every
 * timestamp is UTC Unix milliseconds with an `_ms` suffix in JSON and
 * `Ms` in Kotlin, every distance is meters.
 */

/** WGS-84 geographic point. GCJ-02 points never use this type. */
data class GeoPoint(
    val latWgs84: Double,
    val lngWgs84: Double,
)

enum class Region(val apiValue: String) {
    CN("CN"),
    GLOBAL("GLOBAL"),
}

/** Mirrors ctune_weather_code_t in ctune_api.h. */
enum class WeatherCode(val nativeValue: Int) {
    UNKNOWN(0),
    CLEAR(1),
    CLOUDY(2),
    OVERCAST(3),
    RAIN(4),
    SNOW(5),
    FOG(6),
    THUNDERSTORM(7),
    ;

    companion object {
        fun fromNative(value: Int): WeatherCode =
            entries.firstOrNull { it.nativeValue == value } ?: UNKNOWN
    }
}

/** Mirrors ctune_sun_phase_t in ctune_api.h. */
enum class SunPhase(val nativeValue: Int) {
    NIGHT(0),
    DAWN(1),
    DAY(2),
    DUSK(3),
    ;

    companion object {
        fun fromNative(value: Int): SunPhase =
            entries.firstOrNull { it.nativeValue == value } ?: NIGHT
    }
}

/** Mirrors ctune_env_state_t; pushed to the engine every 100-500 ms. */
data class EnvState(
    val latWgs84: Double,
    val lngWgs84: Double,
    val timestampUtcMs: Long,
    val weatherCode: WeatherCode,
    val temperatureC: Float,
    val windSpeedMps: Float,
    val speedMps: Float,
    val headingDeg: Float,
)

/** An engine input with a payload specific to its replay event type. */
sealed interface WalkBounceEvent {
    data class Environment(val state: EnvState) : WalkBounceEvent
    data class Peer(val latWgs84: Double, val lngWgs84: Double, val timestampUtcMs: Long) : WalkBounceEvent
    data object ClearPeer : WalkBounceEvent
    data object Pause : WalkBounceEvent
    data object Resume : WalkBounceEvent
    data class MasterGain(val gainLinear: Float) : WalkBounceEvent
}

data class LoggedBounceEvent(val offsetMs: Long, val event: WalkBounceEvent)

data class WalkTriggerEvent(val barIndex: Long, val kind: Int, val flags: Int) {
    fun isValid(): Boolean = barIndex >= 0L && kind in 1..4 &&
        flags in 1..63 && (flags and 0x07) != 0
}

data class WalkTriggerHistory(val total: Long, val events: List<WalkTriggerEvent>) {
    companion object {
        const val CAPACITY = 64

        // Engine snapshots and stored rows obey the same prefix and ordering rules.
        fun checked(total: Long, events: List<WalkTriggerEvent>): WalkTriggerHistory? {
            if (total < 0 || events.size.toLong() != minOf(total, CAPACITY.toLong())) return null
            var previousBar = 0L
            for (event in events) {
                if (!event.isValid() || event.barIndex < previousBar) return null
                previousBar = event.barIndex
            }
            return WalkTriggerHistory(total, events)
        }
    }
}

/** Mirrors ctune_sun_state_t. Constructed from JNI; keep the
 * constructor signature stable (see proguard-rules.pro). */
data class SunState(
    val altitudeDeg: Double,
    val azimuthDeg: Double,
    val phase: Int,
    val sunriseUtcMs: Long,
    val sunsetUtcMs: Long,
) {
    val sunPhase: SunPhase get() = SunPhase.fromNative(phase)
}

/** Mirrors ctune_playback_state_t. Constructed from JNI; keep the
 * constructor signature stable (see proguard-rules.pro). */
data class PlaybackState(
    val segmentId: String,
    val nearestNodeId: String,
    val distanceToNearestNodeM: Double,
    val peerDistanceM: Double,
    val barIndex: Long,
    val beatInBar: Int,
    val reverbWet: Float,
    val sunPhase: Int,
)

/** Weather as cleaned by the Go backend (SPEC 5.1). */
data class WeatherSnapshot(
    val weatherCode: WeatherCode,
    val temperatureC: Float,
    val windSpeedMps: Float,
    val fetchedAtUtcMs: Long,
)

/** One GPS fix, WGS-84, from LocationTracker. */
data class LocationFix(
    val point: GeoPoint,
    val timestampUtcMs: Long,
    val speedMps: Float,
    val headingDeg: Float,
    val accuracyM: Float,
    /** Monotonic sample time for live fixes; cached/synthetic fixes have no value. */
    val elapsedRealtimeMs: Long? = null,
    /** Ground course for route matching. Never substitute a default UI heading. */
    val courseDeg: Float = -1f,
    /** Guidance needs a measured bearing uncertainty, unlike the UI heading. */
    val guidanceCourseDeg: Float = -1f,
)

/** peer_state sync message (SPEC 5.2), WGS-84. */
data class PeerState(
    val userId: String,
    val latWgs84: Double,
    val lngWgs84: Double,
    val headingDeg: Double,
    val timestampMs: Long,
)

/**
 * A discoverable spatial work from GET /api/v1/scenes/nearby.
 * [packageObjectKey] and [updatedAtMs] identify the published revision.
 * [id] is the server UUID used by Echo, independent of the score's id.
 */
data class SceneSummary(
    val id: String,
    val title: String,
    val artist: String,
    val lengthM: Double,
    val playersMin: Int,
    val playersMax: Int,
    val weatherTag: String,
    val mood: String,
    val accessible: Boolean,
    val startPoint: GeoPoint,
    val routePoints: List<GeoPoint>,
    val packageObjectKey: String,
    val updatedAtMs: Long,
    val downloaded: Boolean = false,
    val navigationStart: GeoPoint? = null,
    val checkedNavigationStart: Boolean = false,
    val offlineRoute: OfflineRoute? = null,
) {
    val canEnableRouteGuidance: Boolean
        get() = navigationStart != null && !offlineRoute?.lines.isNullOrEmpty()
    val isLocalImport: Boolean get() = packageObjectKey.startsWith("local:")
}

object GeoMath {
    private const val EARTH_RADIUS_M = 6_371_008.8
    private val compassDirections = listOf("北", "东北", "东", "东南", "南", "西南", "西", "西北")

    fun cardinalDirection(from: GeoPoint, to: GeoPoint): String {
        val lat1 = Math.toRadians(from.latWgs84)
        val lat2 = Math.toRadians(to.latWgs84)
        val deltaLng = Math.toRadians(to.lngWgs84 - from.lngWgs84)
        val y = sin(deltaLng) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(deltaLng)
        val degrees = (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
        return compassDirections[((degrees + 22.5) / 45).toInt() % 8]
    }

    fun haversineMeters(a: GeoPoint, b: GeoPoint): Double {
        val dLat = Math.toRadians(b.latWgs84 - a.latWgs84)
        val dLng = Math.toRadians(b.lngWgs84 - a.lngWgs84)
        val h = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(a.latWgs84)) * cos(Math.toRadians(b.latWgs84)) *
            sin(dLng / 2) * sin(dLng / 2)
        return 2 * EARTH_RADIUS_M * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }
}
