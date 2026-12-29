package com.chartune.walk

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Authenticated HTTP access to chartune's own Go backend for Echo
 * and generic storage presigning, mirroring iOS EchoClient.swift.
 *
 * OkHttp is the already-declared minimal dependency outside the
 * locked stack (see build.gradle.kts); it is reused here instead of
 * adding another HTTP library. Audio bytes are PUT straight to
 * object storage through presigned URLs and never transit the Go
 * server (SPEC 5.3). Coordinates are WGS-84 with explicit lat/lng
 * names; timestamps are UTC milliseconds.
 *
 * The Bearer JWT is supplied by [authTokenProvider] (the login flow
 * owns it; WalkViewModel holds it in memory only).
 */
class ChartuneApiException(message: String) : IOException(message)

internal class AuthenticatedApiClient(
    private val apiBaseUrl: String = BuildConfig.API_BASE_URL,
    private val authTokenProvider: () -> String,
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    /**
     * JSON request against the backend. [path] is relative to the
     * API base (e.g. "api/v1/echoes"). Failures surface the server's
     * {"error": "...", "timestamp_ms": ...} message verbatim.
     */
    suspend fun requestJson(
        method: String,
        path: String,
        query: Map<String, String> = emptyMap(),
        jsonBody: JSONObject? = null,
        requiresAuth: Boolean = true,
    ): JSONObject = withContext(Dispatchers.IO) {
        val url = buildString {
            append(apiBaseUrl.trimEnd('/'))
            append('/')
            append(path.trimStart('/'))
            if (query.isNotEmpty()) {
                append('?')
                append(
                    query.entries.joinToString("&") { (key, value) ->
                        "$key=${BackendHttp.encodeQueryValue(value)}"
                    }
                )
            }
        }
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
        if (requiresAuth) {
            val token = authTokenProvider()
            if (token.isBlank()) {
                throw ChartuneApiException("尚未登录，无法使用回声功能")
            }
            builder.header("Authorization", "Bearer $token")
        }
        val body = jsonBody?.toString()
            ?.toRequestBody("application/json".toMediaType())
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            "POST" -> builder.post(body ?: EMPTY_JSON_BODY)
            "PUT" -> builder.put(body ?: EMPTY_JSON_BODY)
            else -> throw IllegalArgumentException("unsupported method $method")
        }
        httpClient.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val message = runCatching {
                    JSONObject(text).optString("error")
                }.getOrNull().orEmpty()
                throw ChartuneApiException(
                    message.ifBlank { "服务返回 ${response.code}" }
                )
            }
            if (text.isBlank()) JSONObject() else JSONObject(text)
        }
    }

    /**
     * PUT a file straight to object storage through a presigned
     * URL. The Content-Type must match the one the URL was signed
     * with, or storage rejects the signature.
     */
    suspend fun putFile(file: File, uploadUrl: String, contentType: String) {
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(uploadUrl)
                .header("Content-Type", contentType)
                .put(file.asRequestBody(contentType.toMediaType()))
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw ChartuneApiException(
                        "音频上传失败（${response.code}），请检查网络后重试"
                    )
                }
            }
        }
    }

    /** PUT in-memory data (score.json drafts) through a presigned URL. */
    suspend fun putBytes(bytes: ByteArray, uploadUrl: String, contentType: String) {
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(uploadUrl)
                .header("Content-Type", contentType)
                .put(bytes.toRequestBody(contentType.toMediaType()))
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw ChartuneApiException(
                        "上传失败（${response.code}），请检查网络后重试"
                    )
                }
            }
        }
    }

    private companion object {
        val EMPTY_JSON_BODY =
            "{}".toRequestBody("application/json".toMediaType())
    }
}

/**
 * Echo endpoints (server/cmd/api/echo.go). Every call needs the
 * Bearer JWT. Android records WAV natively (AudioRecord PCM, see
 * EchoRecorder), matching iOS and one of the two extensions the
 * server accepts.
 */
class EchoClient(authTokenProvider: () -> String) {

    private val api = AuthenticatedApiClient(
        authTokenProvider = authTokenProvider,
    )

    /** Step 1 of publishing: presigned PUT under
     * echoes/{scene_id}/{user_id}/. */
    suspend fun requestUploadTicket(sceneId: String): EchoUploadTicket {
        val json = api.requestJson(
            method = "POST",
            path = "api/v1/echoes/upload-url",
            jsonBody = JSONObject()
                .put("scene_id", sceneId)
                .put("extension", "wav")
                .put("content_type", "audio/wav"),
        )
        return EchoUploadTicket.fromJson(json)
    }

    /** Step 2: PUT the WAV straight to object storage. */
    suspend fun uploadAudio(file: File, ticket: EchoUploadTicket) {
        api.putFile(file, ticket.uploadUrl, ticket.contentType)
    }

    /**
     * Step 3: register the uploaded object. Public Echoes enter
     * pending moderation; private ones are owner-only. Optional
     * fields are omitted entirely (the server decoder rejects
     * unknown fields, and heading has no column yet).
     */
    suspend fun createEcho(
        sceneId: String,
        nodeId: String,
        objectKey: String,
        durationMs: Long,
        visibility: EchoVisibility,
        transcript: String,
        point: GeoPoint,
    ): EchoItem {
        val body = JSONObject()
            .put("scene_id", sceneId)
            .put("node_id", nodeId)
            .put("object_key", objectKey)
            .put("duration_ms", durationMs)
            .put("visibility", visibility.apiValue)
            .put("transcript", transcript)
            .put("lat", point.latWgs84)
            .put("lng", point.lngWgs84)
        val json = api.requestJson(
            method = "POST",
            path = "api/v1/echoes",
            jsonBody = body,
        )
        return EchoItem.fromJson(json)
    }

    /**
     * Approved public Echoes near a point plus the viewer's own
     * private ones, featured first (server-side fair rotation).
     */
    suspend fun listEchoes(
        sceneId: String,
        center: GeoPoint,
        radiusM: Double = EchoProximity.NEARBY_RADIUS_M,
        limit: Int = 50,
    ): List<EchoItem> {
        val json = api.requestJson(
            method = "GET",
            path = "api/v1/scenes/$sceneId/echoes",
            query = mapOf(
                "lat" to center.latWgs84.toString(),
                "lng" to center.lngWgs84.toString(),
                "radius_m" to radiusM.toString(),
                "limit" to limit.toString(),
            ),
        )
        val echoes = json.optJSONArray("echoes") ?: return emptyList()
        return buildList {
            for (i in 0 until echoes.length()) {
                add(EchoItem.fromJson(echoes.getJSONObject(i)))
            }
        }
    }

    /** Count one proximity playback. Best-effort from the caller's
     * perspective; failures never interrupt the walk. */
    suspend fun recordPlay(echoId: String) {
        api.requestJson(
            method = "POST",
            path = "api/v1/echoes/$echoId/play",
        )
    }

    suspend fun report(echoId: String, reason: String) {
        api.requestJson(
            method = "POST",
            path = "api/v1/echoes/$echoId/report",
            jsonBody = JSONObject().put("reason", reason),
        )
    }

    suspend fun delete(echoId: String) {
        api.requestJson(
            method = "DELETE",
            path = "api/v1/echoes/$echoId",
        )
    }
}

/** POST /api/v1/storage/presign-put response. */
data class StoragePresignTicket(
    val objectKey: String,
    val uploadUrl: String,
    val downloadUrl: String?,
    val expiresAtMs: Long,
)

/**
 * Generic storage presign, used by light UGC to publish score.json
 * drafts. There is no scene-registration endpoint yet, so a
 * submitted draft lives in object storage (plus locally) until
 * that API ships -- same contract as iOS StorageClient.
 */
class StorageClient(authTokenProvider: () -> String) {

    private val api = AuthenticatedApiClient(
        authTokenProvider = authTokenProvider,
    )

    private suspend fun presignPut(
        draftId: String,
        fileName: String,
    ): StoragePresignTicket {
        val json = api.requestJson(
            method = "POST",
            path = "api/v1/storage/presign-put",
            jsonBody = JSONObject()
                .put("draft_id", draftId)
                .put("file_name", fileName),
        )
        return StoragePresignTicket(
            objectKey = json.getString("object_key").ifBlank {
                throw ChartuneApiException("上传凭据缺少文件标识")
            },
            uploadUrl = json.getString("upload_url"),
            downloadUrl = json.optString("download_url")
                .takeIf { !json.isNull("download_url") && it.isNotBlank() },
            expiresAtMs = json.optLong("expires_at_ms", 0L),
        )
    }

    suspend fun uploadBytes(
        bytes: ByteArray,
        draftId: String,
        fileName: String,
    ): StoragePresignTicket {
        val ticket = presignPut(draftId, fileName)
        api.putBytes(bytes, ticket.uploadUrl, "application/json")
        return ticket
    }
}
