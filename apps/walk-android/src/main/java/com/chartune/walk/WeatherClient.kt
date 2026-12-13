package com.chartune.walk

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * HTTP access to chartune's own Go backend only.
 *
 * Weather (SPEC 5.1): the client calls
 * GET /api/v1/weather?lat=<lat>&lng=<lng>&region=CN|GLOBAL and the
 * backend proxies QWeather/OpenWeather behind a 15-minute Redis grid
 * cache. No third-party weather API key exists on the client.
 * Coordinates sent are WGS-84 with explicit lat/lng names.
 *
 * Expected weather response JSON:
 * {"weather_code":4,"temperature_c":18.5,"wind_speed_mps":3.2}
 */
class WeatherClient(private val apiBaseUrl: String = BuildConfig.API_BASE_URL) {

    suspend fun fetchWeather(point: GeoPoint, region: Region): WeatherSnapshot {
        val url = "$apiBaseUrl/api/v1/weather" +
            "?lat=${point.latWgs84}&lng=${point.lngWgs84}&region=${region.apiValue}"
        val body = BackendHttp.get(url)
        val json = JSONObject(body)
        return WeatherSnapshot(
            weatherCode = WeatherCode.fromNative(json.optInt("weather_code", 0)),
            temperatureC = json.optDouble("temperature_c", 0.0).toFloat(),
            windSpeedMps = json.optDouble("wind_speed_mps", 0.0).toFloat(),
            fetchedAtUtcMs = System.currentTimeMillis(),
        )
    }
}

/**
 * Catalogue + score download from the same backend/CDN.
 *
 * GET /api/v1/scenes/nearby?lat=<lat>&lng=<lng>&radius_m=<meters>
 * returns {"scenes":[{id,title,artist,length_m,players_min,
 * players_max,weather_tag,mood,accessible,start_lat,start_lng,
 * score_url,route:[{lat,lng}]}]} with WGS-84 coordinates.
 */
class SceneClient(private val apiBaseUrl: String = BuildConfig.API_BASE_URL) {

    suspend fun fetchNearbyScenes(
        center: GeoPoint,
        radiusM: Double = 20_000.0,
    ): List<SceneSummary> {
        val url = "$apiBaseUrl/api/v1/scenes/nearby" +
            "?lat=${center.latWgs84}&lng=${center.lngWgs84}&radius_m=$radiusM"
        val json = JSONObject(BackendHttp.get(url))
        val scenes = json.optJSONArray("scenes") ?: return emptyList()
        return buildList {
            for (i in 0 until scenes.length()) {
                val item = scenes.getJSONObject(i)
                val route = item.optJSONArray("route")
                val routePoints = buildList {
                    if (route != null) {
                        for (j in 0 until route.length()) {
                            val node = route.getJSONObject(j)
                            add(
                                GeoPoint(
                                    latWgs84 = node.getDouble("lat"),
                                    lngWgs84 = node.getDouble("lng"),
                                )
                            )
                        }
                    }
                }
                add(
                    SceneSummary(
                        id = item.getString("id"),
                        title = item.optString("title"),
                        artist = item.optString("artist"),
                        lengthM = item.optDouble("length_m", 0.0),
                        playersMin = item.optInt("players_min", 1),
                        playersMax = item.optInt("players_max", 1),
                        weatherTag = item.optString("weather_tag"),
                        mood = item.optString("mood"),
                        accessible = item.optBoolean("accessible", false),
                        startPoint = GeoPoint(
                            latWgs84 = item.getDouble("start_lat"),
                            lngWgs84 = item.getDouble("start_lng"),
                        ),
                        routePoints = routePoints,
                        scoreUrl = item.optString("score_url"),
                    )
                )
            }
        }
    }

    /** Download score.json text for a scene from its CDN URL. */
    suspend fun downloadScoreJson(scoreUrl: String): String {
        require(scoreUrl.isNotBlank()) { "scene has no score_url" }
        return BackendHttp.get(scoreUrl)
    }

    /**
     * Download every stem referenced by the score (segment stems,
     * variation pools, transition bridge clips) from the score's CDN
     * directory into the app sandbox, so libctune receives a local
     * absolute asset directory (SPEC 4.3). Already-present files are
     * kept, making repeat walks work offline.
     */
    suspend fun downloadScoreAssets(
        scoreJson: String,
        scoreUrl: String,
        assetDir: java.io.File,
    ) {
        val baseUrl = scoreUrl.substringBeforeLast('/', "")
        require(baseUrl.isNotBlank()) { "score_url has no directory: $scoreUrl" }
        assetDir.mkdirs()
        val stemNames = linkedSetOf<String>()
        val musicGraph = JSONObject(scoreJson).optJSONObject("music_graph")
        val segments = musicGraph?.optJSONObject("segments")
        if (segments != null) {
            val segmentIds = segments.keys()
            while (segmentIds.hasNext()) {
                val segment = segments.optJSONObject(segmentIds.next()) ?: continue
                for (field in listOf("stems", "pool")) {
                    val names = segment.optJSONArray(field) ?: continue
                    for (i in 0 until names.length()) {
                        names.optString(i).takeIf { it.isNotBlank() }
                            ?.let { stemNames += it }
                    }
                }
            }
        }
        val transitions = musicGraph?.optJSONArray("transitions")
        if (transitions != null) {
            for (i in 0 until transitions.length()) {
                transitions.optJSONObject(i)?.optString("bridge_clip")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { stemNames += it }
            }
        }
        for (stemName in stemNames) {
            val target = java.io.File(assetDir, stemName)
            if (target.isFile && target.length() > 0) continue
            target.parentFile?.mkdirs()
            val bytes = BackendHttp.getBytes("$baseUrl/$stemName")
            target.writeBytes(bytes)
        }
    }
}

internal object BackendHttp {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    suspend fun get(url: String): String = withContext(Dispatchers.IO) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Accept", "application/json")
            val status = connection.responseCode
            val stream = if (status in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                .orEmpty()
            if (status !in 200..299) {
                throw IOException("GET $url failed with HTTP $status: $body")
            }
            body
        } finally {
            connection.disconnect()
        }
    }

    suspend fun getBytes(url: String): ByteArray = withContext(Dispatchers.IO) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IOException("GET $url failed with HTTP $status")
            }
            connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    fun encodeQueryValue(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())
}
