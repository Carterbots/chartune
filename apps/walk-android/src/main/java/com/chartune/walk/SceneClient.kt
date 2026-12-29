package com.chartune.walk

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Keep the verified archive and its catalogue entry together across restarts.
 * All disk paths are local. Object keys only ever appear in API requests. */
class SceneClient(
    private val directory: File,
    private val apiBaseUrl: String = BuildConfig.API_BASE_URL,
) {
    suspend fun fetchNearbyScenes(center: GeoPoint, radiusM: Double = 20_000.0): List<SceneSummary> {
        val url = "$apiBaseUrl/api/v1/scenes/nearby" +
            "?lat=${center.latWgs84}&lng=${center.lngWgs84}&radius_m=$radiusM"
        val scenes = JSONObject(BackendHttp.get(url)).getJSONArray("scenes")
        return buildList {
            for (i in 0 until scenes.length()) {
                val item = scenes.optJSONObject(i) ?: continue
                decodeScene { parseScene(item) }?.let { add(it) }
            }
        }
    }

    suspend fun downloadedScenes(): List<SceneSummary> = withContext(Dispatchers.IO) {
        catalogueAccess.withLock {
            directory.listFiles().orEmpty().mapNotNull { file ->
                if (file.extension != "json") return@mapNotNull null
                readIndex(file)
                    ?.takeIf { Files.isRegularFile(archive(it).toPath(), NOFOLLOW_LINKS) }
                    ?.copy(downloaded = true)
            }
        }
    }

    /** The caller owns a stopped, private engine until preparation completes.
     * libctune holds the decoded samples in memory, so only the archive needs
     * to survive the walk. Never publish partial or undecodable downloads. */
    suspend fun prepare(scene: SceneSummary, engine: NativeEngine): SceneSummary =
        withContext(Dispatchers.IO) {
            val id = UUID.fromString(scene.id).toString()
            val index = File(directory.canonicalFile, "$id.json")
            val preparation = synchronized(preparations) {
                preparations.getOrPut(index) { ScenePreparation() }.also { it.users++ }
            }
            try {
                preparation.lock.withLock { prepareLocked(scene, engine, index) }
            } finally {
                synchronized<Unit>(preparations) {
                    if (--preparation.users == 0) preparations.remove(index)
                }
            }
        }

    private suspend fun prepareLocked(
        requested: SceneSummary,
        engine: NativeEngine,
        index: File,
    ): SceneSummary {
        currentCoroutineContext().ensureActive()
        Files.createDirectories(directory.toPath())
        val oldScene = readIndex(index)
        // A queued request may predate a revision that another request just saved.
        val scene = oldScene?.takeIf {
            it.updatedAtMs > requested.updatedAtMs ||
                (requested.downloaded && it.updatedAtMs == requested.updatedAtMs)
        } ?: requested
        val cached = archive(scene)
        val oldArchive = oldScene?.let(::archive)
        val work = Files.createTempDirectory(directory.toPath(), "prepare-").toFile()
        try {
            if (oldScene != null && oldScene.packageObjectKey == scene.packageObjectKey &&
                oldScene.updatedAtMs == scene.updatedAtMs &&
                Files.isRegularFile(cached.toPath(), NOFOLLOW_LINKS)
            ) {
                val offline = File(work, "offline")
                currentCoroutineContext().ensureActive()
                val result = engine.loadPackage(cached.absolutePath, offline.absolutePath)
                currentCoroutineContext().ensureActive()
                if (result == NativeEngine.CTUNE_OK) return oldScene.copy(downloaded = true)
                if (result == NativeEngine.CTUNE_ERR_IO) {
                    throw IOException("离线包读取失败，请检查可用空间")
                }
                offline.deleteRecursively()
            }

            val incoming = File(work, "download.ctune")
            val summary = downloadAndLoad(scene, engine, incoming, File(work, "extracted"))
            val prepared = parseScene(summary).copy(downloaded = true)
            val incomingIndex = File(work, "scene.json").apply { writeText(summary.toString()) }
            catalogueAccess.withLock<Unit> {
                // Once publication starts, finish both moves or roll back without suspending.
                currentCoroutineContext().ensureActive()
                Files.move(incoming.toPath(), cached.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                try {
                    Files.move(incomingIndex.toPath(), index.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (error: IOException) {
                    if (oldArchive != cached) cached.delete()
                    throw error
                }
                if (oldArchive != null && oldArchive != cached) oldArchive.delete()
            }
            return prepared
        } finally {
            work.deleteRecursively()
        }
    }

    private suspend fun downloadAndLoad(
        scene: SceneSummary,
        engine: NativeEngine,
        incoming: File,
        extracted: File,
    ): JSONObject {
        currentCoroutineContext().ensureActive()
        val key = BackendHttp.encodeQueryValue(scene.packageObjectKey)
        val response = JSONObject(BackendHttp.get("$apiBaseUrl/api/v1/storage/download-url?object_key=$key"))
        currentCoroutineContext().ensureActive()
        check(response.getString("object_key") == scene.packageObjectKey) { "下载地址与作品不匹配" }
        val url = URL(response.getString("download_url"))
        require(url.protocol in listOf("http", "https") && url.host.isNotBlank() && url.userInfo == null) {
            "离线包下载地址无效"
        }
        download(url, incoming)
        currentCoroutineContext().ensureActive()
        val result = engine.loadPackage(incoming.absolutePath, extracted.absolutePath)
        currentCoroutineContext().ensureActive()
        check(result == NativeEngine.CTUNE_OK) {
            when (result) {
                NativeEngine.CTUNE_ERR_CHECKSUM_MISMATCH -> "离线包校验失败，请重新下载"
                NativeEngine.CTUNE_ERR_UNSUPPORTED_PACKAGE -> "暂不支持此离线包格式"
                NativeEngine.CTUNE_ERR_ASSET_NOT_FOUND -> "分轨音频无法解码"
                NativeEngine.CTUNE_ERR_IO -> "离线包读写失败，请检查可用空间"
                else -> "离线包无效（$result）"
            }
        }
        val score = JSONObject(File(extracted, "score.json").readText())
        val manifest = JSONObject(File(extracted, "manifest.json").readText())
        return catalogueEntry(scene, manifest, score)
    }

    private fun readIndex(file: File): SceneSummary? {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return null
        return decodeScene { parseScene(JSONObject(file.readText())) }
            ?.takeIf { it.id == file.nameWithoutExtension }
    }

    private inline fun decodeScene(decode: () -> SceneSummary): SceneSummary? = try {
        decode()
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun archive(scene: SceneSummary): File {
        val id = UUID.fromString(scene.id)
        val revision = UUID.nameUUIDFromBytes(scene.packageObjectKey.toByteArray())
        return File(directory, "$id-${scene.updatedAtMs}-$revision.ctune")
    }

    private suspend fun download(url: URL, file: File) {
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Accept-Encoding", "identity")
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) throw IOException("离线包下载失败（HTTP $status）")
            val expected = connection.contentLengthLong
            val limit = 1L shl 30 // libctune's ZIP size limit
            check(expected <= limit) { "离线包超过 1 GiB" }
            var total = 0L
            connection.inputStream.use { source ->
                file.outputStream().use { target ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = source.read(buffer)
                        if (count < 0) break
                        total += count
                        check(total <= limit) { "离线包超过 1 GiB" }
                        target.write(buffer, 0, count)
                    }
                }
            }
            check(total > 0 && (expected < 0 || total == expected)) { "离线包下载不完整" }
        } finally {
            connection.disconnect()
        }
    }

    private fun catalogueEntry(scene: SceneSummary, manifest: JSONObject, score: JSONObject): JSONObject {
        val meta = score.optJSONObject("meta")
        val players = meta?.optJSONObject("players")
        return JSONObject()
            .put("id", scene.id)
            .put("title", scene.title)
            .put("creator_id", manifest.optString("author").ifBlank { scene.artist })
            .put("total_distance_m", meta?.optDouble("total_distance_m", scene.lengthM) ?: scene.lengthM)
            .put("lat", scene.startPoint.latWgs84)
            .put("lng", scene.startPoint.lngWgs84)
            .put("package_object_key", scene.packageObjectKey)
            .put("updated_at_ms", scene.updatedAtMs)
            .put("players_min", players?.optInt("min", scene.playersMin) ?: scene.playersMin)
            .put("players_max", players?.optInt("max", scene.playersMax) ?: scene.playersMax)
            .put("weather_tag", meta?.optString("weather_tag", scene.weatherTag) ?: scene.weatherTag)
            .put("mood", meta?.optString("mood", scene.mood) ?: scene.mood)
            .put("accessible", meta?.optBoolean("accessible", scene.accessible) ?: scene.accessible)
            .put("route", score.optJSONObject("route_graph")?.optJSONArray("nodes"))
    }

    private fun parseScene(item: JSONObject): SceneSummary {
        fun point(node: JSONObject): GeoPoint {
            val lat = node.getDouble("lat")
            val lng = node.getDouble("lng")
            require(lat in -90.0..90.0 && lng in -180.0..180.0) { "作品坐标无效" }
            return GeoPoint(lat, lng)
        }
        val nodes = item.optJSONArray("route") ?: JSONArray()
        val route = List(nodes.length()) { point(nodes.getJSONObject(it)) }
        val start = route.firstOrNull() ?: point(item)
        val minimum = item.optInt("players_min", 1).coerceAtLeast(1)
        val id = item.getString("id")
        val canonicalId = UUID.fromString(id).toString()
        require(id.equals(canonicalId, ignoreCase = true)) { "作品编号无效" }
        val packageKey = item.getString("package_object_key")
        require(packageKey.isNotBlank()) { "作品没有离线包" }
        return SceneSummary(
            id = canonicalId,
            title = item.getString("title"),
            artist = item.optString("creator_id"),
            lengthM = item.optDouble("total_distance_m", 0.0).takeIf { it.isFinite() && it >= 0 } ?: 0.0,
            playersMin = minimum,
            playersMax = item.optInt("players_max", minimum).coerceAtLeast(minimum),
            weatherTag = item.optString("weather_tag"),
            mood = item.optString("mood"),
            accessible = item.optBoolean("accessible"),
            startPoint = start,
            routePoints = route.ifEmpty { listOf(start) },
            packageObjectKey = packageKey,
            updatedAtMs = item.getLong("updated_at_ms"),
        )
    }

    private class ScenePreparation {
        val lock = Mutex()
        var users = 0 // Holders and waiters, guarded by preparations.
    }

    private companion object {
        // Activity recreation can briefly leave two clients using the same cache.
        val preparations = mutableMapOf<File, ScenePreparation>()
        val catalogueAccess = Mutex() // Only catalogue listing and publication.
    }
}
