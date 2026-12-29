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
