package com.chartune.walk

import java.io.File
import kotlin.math.exp
import org.json.JSONObject

/**
 * Echo (时空回声) models. Wire shapes mirror server/cmd/api/echo.go
 * and the iOS implementation (EchoModels.swift) exactly.
 * Coordinates are WGS-84 with explicit lat/lng (SPEC iron rule 4.1);
 * timestamps are UTC Unix milliseconds (`_ms`); distances are
 * meters. The server has no heading field yet, so heading is kept
 * in the local record only and never sent as an unknown JSON field
 * -- the API decoder rejects unknown fields.
 */

enum class EchoVisibility(val apiValue: String, val displayName: String) {
    PUBLIC("public", "公开 · 融入未来陌生人的演奏"),
    PRIVATE("private", "私密 · 只有我重走时听见"),
    ;

    companion object {
        fun fromApi(value: String): EchoVisibility =
            entries.firstOrNull { it.apiValue == value } ?: PUBLIC
    }
}

enum class EchoModerationStatus(val apiValue: String, val displayName: String) {
    PENDING("pending", "审核中"),
    APPROVED("approved", "已通过"),
    REJECTED("rejected", "未通过"),
    ;

    companion object {
        fun fromApi(value: String): EchoModerationStatus =
            entries.firstOrNull { it.apiValue == value } ?: PENDING
    }
}

/**
 * One Echo as returned by POST /api/v1/echoes and
 * GET /api/v1/scenes/{sceneID}/echoes.
 */
data class EchoItem(
    val id: String,
    val sceneId: String,
    val anchorId: String?,
    val nodeId: String,
    val userId: String,
    val objectKey: String,
    val downloadUrl: String?,
    val durationMs: Long,
    val visibility: EchoVisibility,
    val moderationStatus: EchoModerationStatus,
    val moderationReason: String,
    val transcript: String,
    val featured: Boolean,
    val playCount: Long,
    val latWgs84: Double?,
    val lngWgs84: Double?,
    val createdAtMs: Long,
    val expiresAtMs: Long?,
    val moderatedBy: String,
    val moderatedAtMs: Long?,
    val lastPlayedAtMs: Long?,
) {
    val point: GeoPoint?
        get() = if (latWgs84 != null && lngWgs84 != null) {
            GeoPoint(latWgs84 = latWgs84, lngWgs84 = lngWgs84)
        } else {
            null
        }

    /** File extension of the stored audio ("wav" / "ogg"). */
    val fileExtension: String
        get() = objectKey.substringAfterLast('.', "").lowercase()

    companion object {
        fun fromJson(json: JSONObject): EchoItem = EchoItem(
            id = json.getString("id"),
            sceneId = json.optString("scene_id"),
            anchorId = json.optString("anchor_id").takeIf { it.isNotBlank() },
            nodeId = json.optString("node_id"),
            userId = json.optString("user_id"),
            objectKey = json.optString("object_key"),
            downloadUrl = json.optString("download_url")
                .takeIf { it.isNotBlank() },
            durationMs = json.optLong("duration_ms", 0L),
            visibility = EchoVisibility.fromApi(json.optString("visibility")),
            moderationStatus = EchoModerationStatus.fromApi(
                json.optString("moderation_status")
            ),
            moderationReason = json.optString("moderation_reason"),
            transcript = json.optString("transcript"),
            featured = json.optBoolean("featured", false),
            playCount = json.optLong("play_count", 0L),
            latWgs84 = if (json.has("lat") && !json.isNull("lat")) {
                json.getDouble("lat")
            } else {
                null
            },
            lngWgs84 = if (json.has("lng") && !json.isNull("lng")) {
                json.getDouble("lng")
            } else {
                null
            },
            createdAtMs = json.optLong("created_at_ms", 0L),
            expiresAtMs = json.optLongOrNull("expires_at_ms"),
            moderatedBy = json.optString("moderated_by"),
            moderatedAtMs = json.optLongOrNull("moderated_at_ms"),
            lastPlayedAtMs = json.optLongOrNull("last_played_at_ms"),
        )
    }
}

internal fun JSONObject.optLongOrNull(name: String): Long? =
    if (has(name) && !isNull(name)) optLong(name) else null

/** POST /api/v1/echoes/upload-url response. */
data class EchoUploadTicket(
    val sceneId: String,
    val objectKey: String,
    val uploadUrl: String,
    val contentType: String,
    val expiresAtMs: Long,
) {
    companion object {
        fun fromJson(json: JSONObject): EchoUploadTicket = EchoUploadTicket(
            sceneId = json.optString("scene_id"),
            objectKey = json.getString("object_key"),
            uploadUrl = json.getString("upload_url"),
            contentType = json.optString("content_type", "audio/wav"),
            expiresAtMs = json.optLong("expires_at_ms", 0L),
        )
    }
}

/**
 * A submission of mine persisted locally. GET /scenes/{id}/echoes
 * returns approved public Echoes plus the viewer's own private
 * ones; a public Echo still in moderation is not listed, so the
 * moderation state from the create response is kept here and
 * flipped to approved once it shows up in the nearby list
 * (same contract as iOS LocalEchoRecord).
 */
data class LocalEchoRecord(
    val id: String,
    val sceneId: String,
    val sceneTitle: String,
    val nodeId: String,
    val objectKey: String,
    val durationMs: Long,
    val visibility: EchoVisibility,
    val moderationStatus: EchoModerationStatus,
    val moderationReason: String,
    val transcript: String,
    val latWgs84: Double,
    val lngWgs84: Double,
    /** Compass heading at record time, degrees. Local only: the
     * server schema has no heading column yet. */
    val headingDeg: Double,
    val recordedAtMs: Long,
    val createdAtMs: Long,
) {
    val point: GeoPoint get() = GeoPoint(latWgs84, lngWgs84)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("scene_id", sceneId)
        .put("scene_title", sceneTitle)
        .put("node_id", nodeId)
        .put("object_key", objectKey)
        .put("duration_ms", durationMs)
        .put("visibility", visibility.apiValue)
        .put("moderation_status", moderationStatus.apiValue)
        .put("moderation_reason", moderationReason)
        .put("transcript", transcript)
        .put("lat", latWgs84)
        .put("lng", lngWgs84)
        .put("heading_deg", headingDeg)
        .put("recorded_at_ms", recordedAtMs)
        .put("created_at_ms", createdAtMs)

    companion object {
        fun fromEcho(
            echo: EchoItem,
            sceneTitle: String,
            headingDeg: Double,
            recordedAtMs: Long,
        ): LocalEchoRecord = LocalEchoRecord(
            id = echo.id,
            sceneId = echo.sceneId,
            sceneTitle = sceneTitle,
            nodeId = echo.nodeId,
            objectKey = echo.objectKey,
            durationMs = echo.durationMs,
            visibility = echo.visibility,
            moderationStatus = echo.moderationStatus,
            moderationReason = echo.moderationReason,
            transcript = echo.transcript,
            latWgs84 = echo.latWgs84 ?: 0.0,
            lngWgs84 = echo.lngWgs84 ?: 0.0,
            headingDeg = headingDeg,
            recordedAtMs = recordedAtMs,
            createdAtMs = echo.createdAtMs,
        )

        fun fromJson(json: JSONObject): LocalEchoRecord = LocalEchoRecord(
            id = json.getString("id"),
            sceneId = json.optString("scene_id"),
            sceneTitle = json.optString("scene_title"),
            nodeId = json.optString("node_id"),
            objectKey = json.optString("object_key"),
            durationMs = json.optLong("duration_ms", 0L),
            visibility = EchoVisibility.fromApi(json.optString("visibility")),
            moderationStatus = EchoModerationStatus.fromApi(
                json.optString("moderation_status")
            ),
            moderationReason = json.optString("moderation_reason"),
            transcript = json.optString("transcript"),
            latWgs84 = json.optDouble("lat", 0.0),
            lngWgs84 = json.optDouble("lng", 0.0),
            headingDeg = json.optDouble("heading_deg", 0.0),
            recordedAtMs = json.optLong("recorded_at_ms", 0L),
            createdAtMs = json.optLong("created_at_ms", 0L),
        )
    }
}

/** A recording that exists on disk but has not been uploaded yet. */
data class EchoDraft(
    val file: File,
    val durationMs: Long,
    val sceneId: String,
    val sceneTitle: String,
    val nodeId: String,
    val point: GeoPoint,
    val headingDeg: Double,
    val recordedAtMs: Long,
)

/**
 * Proximity playback tuning, identical to iOS EchoProximity so both
 * platforms swell and dissolve an Echo the same way.
 */
object EchoProximity {
    /** Start playing when the walker comes this close (meters). */
    const val TRIGGER_RADIUS_M = 40.0

    /** Stop (fade out) beyond this distance; the gap between the
     * two radii is hysteresis so GPS jitter cannot retrigger. */
    const val EXIT_RADIUS_M = 70.0

    /** Full volume inside this distance. */
    const val FULL_VOLUME_RADIUS_M = 15.0

    /** Server-enforced recording window (geo.EchoMin/MaxDurationMs). */
    const val MIN_DURATION_MS = 3_000L
    const val MAX_DURATION_MS = 10_000L

    /** Nearby pull radius, meters. */
    const val NEARBY_RADIUS_M = 1_000.0

    /**
     * Exponential distance attenuation between the full-volume
     * radius and the exit radius: 1.0 close up, ~0.05 at the edge,
     * so an Echo swells as you approach its spot and dissolves as
     * you leave, instead of switching on/off.
     */
    fun gain(distanceM: Double): Float {
        if (distanceM <= FULL_VOLUME_RADIUS_M) return 1f
        if (distanceM >= EXIT_RADIUS_M) return 0f
        val t = (distanceM - FULL_VOLUME_RADIUS_M) /
            (EXIT_RADIUS_M - FULL_VOLUME_RADIUS_M)
        return exp(-3.0 * t).toFloat()
    }
}
