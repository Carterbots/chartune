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
                val index = when {
                    file.extension == "json" -> file
                    file.name.endsWith(".local") -> File(file, "${file.nameWithoutExtension}.json")
                    else -> return@mapNotNull null
                }
                readIndex(index)
                    ?.takeIf { Files.isRegularFile(archive(it).toPath(), NOFOLLOW_LINKS) }
                    ?.copy(downloaded = true)
            }
        }
    }

    /** Validate an imported archive with the same native loader as downloads, then publish it to the private cache. */
    suspend fun importLocal(packageFile: File, work: File, engine: NativeEngine): SceneSummary =
        withContext(Dispatchers.IO) {
            val extracted = File(work, "extracted")
            val result = engine.loadPackage(packageFile.absolutePath, extracted.absolutePath)
            currentCoroutineContext().ensureActive()
            check(result == NativeEngine.CTUNE_OK) {
                when (result) {
                    NativeEngine.CTUNE_ERR_CHECKSUM_MISMATCH -> "离线包校验失败"
                    NativeEngine.CTUNE_ERR_UNSUPPORTED_PACKAGE -> "暂不支持此离线包格式"
                    NativeEngine.CTUNE_ERR_ASSET_NOT_FOUND -> "分轨音频无法解码"
                    NativeEngine.CTUNE_ERR_IO -> "离线包读写失败，请检查可用空间"
                    else -> "离线包无效（$result）"
                }
            }
            val manifest = JSONObject(File(extracted, "manifest.json").readText())
            val score = JSONObject(File(extracted, "score.json").readText())
            val meta = score.optJSONObject("meta") ?: JSONObject()
            // Use a fresh client-side identity. The package id is creator metadata,
            // not a server key, and must not collide with an online scene or a
            // previous import of the same archive.
            require(manifest.optString("id").isNotBlank()) { "manifest 缺少作品 id" }
            val id = UUID.randomUUID().toString()
            val title = manifest.optString("title").ifBlank {
                meta.optString("title").ifBlank { "未命名作品" }
            }
            val nodes = score.optJSONObject("route_graph")?.optJSONArray("nodes") ?: JSONArray()
            val nodeIds = HashSet<String>()
            val declaredRoute = List(nodes.length()) { index ->
                val node = nodes.getJSONObject(index)
                val nodeId = node.optString("id")
                val lat = node.getDouble("lat")
                val lng = node.getDouble("lng")
                val radius = node.optDouble("radius_m", 25.0)
                require(nodeId.isNotBlank() && nodeIds.add(nodeId)) { "路线节点 id 无效或重复" }
                require(lat.isFinite() && lat in -90.0..90.0 &&
                    lng.isFinite() && lng in -180.0..180.0 &&
                    radius.isFinite() && radius > 0.0) { "路线节点坐标或触发半径无效" }
                GeoPoint(lat, lng)
            }
            require(declaredRoute.isNotEmpty()) { "乐谱没有可用路线节点" }
            val arrivalRoute = ArrivalRoute.fromScore(score)
            val route = arrivalRoute?.orderedPoints ?: declaredRoute
            val navigationStart = navigationStart(score, manifest, arrivalRoute)
            val offlineRoute = OfflineRoute.fromScore(score, manifest)
            val local = SceneSummary(
                id = id, title = title,
                artist = manifest.optString("author").ifBlank { "本地作品" },
                lengthM = manifest.optDouble("total_distance_m", meta.optDouble("total_distance_m", 0.0))
                    .takeIf { it.isFinite() && it >= 0 } ?: 0.0,
                playersMin = 1,
                playersMax = 1,
                weatherTag = meta.optString("weather_tag"), mood = meta.optString("mood"),
                accessible = meta.optBoolean("accessible"), startPoint = route.first(), routePoints = route,
                packageObjectKey = "local:$id", updatedAtMs = manifest.optLong("created_at_ms", 0L), downloaded = true,
                navigationStart = navigationStart, checkedNavigationStart = true,
                offlineRoute = offlineRoute,
            )
            currentCoroutineContext().ensureActive()
            val destination = File(directory.canonicalFile, "$id.local")
            val staged = File(work, "publish")
            Files.createDirectory(staged.toPath())
            File(staged, "$id.json").writeText(catalogueEntry(local, manifest, score, arrivalRoute, offlineRoute).toString())
            Files.move(packageFile.toPath(), File(staged, "package.ctune").toPath())
            catalogueAccess.withLock {
                Files.createDirectories(directory.toPath())
                currentCoroutineContext().ensureActive()
                // A single rename publishes the archive and its index together.
                Files.move(staged.toPath(), destination.toPath(), ATOMIC_MOVE)
            }
            local
        }

    /** The caller owns a stopped, private engine until preparation completes.
     * libctune holds the decoded samples in memory, so only the archive needs
     * to survive the walk. Never publish partial or undecodable downloads. */
    internal suspend fun prepare(
        scene: SceneSummary, engine: NativeEngine, cachedOnly: Boolean = false,
    ): PreparedScene =
        withContext(Dispatchers.IO) {
            val id = UUID.fromString(scene.id).toString()
            val localIndex = File(directory.canonicalFile, "$id.local/$id.json")
            val index = if (scene.isLocalImport && localIndex.isFile) localIndex
                        else File(directory.canonicalFile, "$id.json")
            val preparation = synchronized(preparations) {
                preparations.getOrPut(index) { ScenePreparation() }.also { it.users++ }
            }
            try {
                preparation.lock.withLock { prepareLocked(scene, engine, index, cachedOnly) }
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
        cachedOnly: Boolean,
    ): PreparedScene {
        currentCoroutineContext().ensureActive()
        Files.createDirectories(directory.toPath())
        val indexed = readIndex(index)
        val oldScene = indexed?.takeIf { it.isLocalImport == requested.isLocalImport }
        if (requested.isLocalImport && oldScene == null) {
            throw IOException("本地离线包已丢失，请重新导入")
        }
        // A queued request may predate a revision that another request just saved.
        val scene = oldScene?.takeIf {
            cachedOnly || it.updatedAtMs > requested.updatedAtMs ||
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
                if (result == NativeEngine.CTUNE_OK) {
                    // Only the score just extracted by libctune can supply route geometry.
                    val score = decodePackageJSON(offline, "score.json")
                    val manifest = decodePackageJSON(offline, "manifest.json")
                    if (cachedOnly && (score == null || manifest == null)) {
                        throw IOException("无法读取包内路线，请检查离线包")
                    }
                    val arrivalRoute = score?.let { ArrivalRoute.fromScore(it) }
                    val ordered = arrivalRoute?.orderedPoints
                    val ready = oldScene.copy(
                        downloaded = true,
                        startPoint = ordered?.first() ?: oldScene.startPoint,
                        routePoints = ordered ?: oldScene.routePoints,
                        // Don't combine fresh geometry with a stale index or assume
                        // a fixed route when a conflicting manifest might be unreadable.
                        navigationStart = if (score != null && manifest != null) {
                            navigationStart(score, manifest, arrivalRoute)
                        } else null,
                        checkedNavigationStart = score != null && manifest != null,
                        offlineRoute = if (score != null && manifest != null) {
                            OfflineRoute.fromScore(score, manifest)
                        } else null,
                    )
                    if (score != null && manifest != null && ready.offlineRoute != null &&
                        (oldScene.offlineRoute == null || !oldScene.checkedNavigationStart)
                    ) {
                        // Backfill the index for the same archive; cache I/O failure must not block playback.
                        try {
                            val upgraded = JSONObject(index.readText())
                                .put("offline_route_v1", ready.offlineRoute.toIndex())
                                .put("navigation_start_checked", true)
                                .put("navigation_start", ready.navigationStart?.let {
                                    JSONObject().put("lat", it.latWgs84).put("lng", it.lngWgs84)
                                })
                            val stagedIndex = File(work, "upgraded.json").apply { writeText(upgraded.toString()) }
                            catalogueAccess.withLock {
                                currentCoroutineContext().ensureActive()
                                Files.move(stagedIndex.toPath(), index.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                            }
                        } catch (_: IOException) {
                            // The verified package and existing index remain usable.
                        } catch (_: JSONException) {
                            // Optional metadata must not prevent playback.
                        }
                    }
                    return PreparedScene(ready, arrivalRoute)
                }
                if (result == NativeEngine.CTUNE_ERR_IO) {
                    throw IOException("离线包读取失败，请检查可用空间")
                }
                offline.deleteRecursively()
            }

            if (requested.isLocalImport) {
                throw IOException("本地离线包已损坏，请重新导入")
            }
            if (cachedOnly) throw IOException("本机没有可读取的离线包，请重新下载")
            val incoming = File(work, "download.ctune")
            val extracted = File(work, "extracted")
            downloadAndLoad(scene, engine, incoming, extracted)
            val score = JSONObject(File(extracted, "score.json").readText())
            val manifest = JSONObject(File(extracted, "manifest.json").readText())
            val arrivalRoute = ArrivalRoute.fromScore(score)
            val summary = catalogueEntry(scene, manifest, score, arrivalRoute)
            val prepared = PreparedScene(parseScene(summary, fromIndex = true).copy(downloaded = true), arrivalRoute)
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
    ) {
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
    }

    private fun readIndex(file: File): SceneSummary? {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return null
        return decodeScene { parseScene(JSONObject(file.readText()), fromIndex = true) }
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
        if (scene.isLocalImport) {
            val entry = File(directory, "$id.local")
            return if (entry.isDirectory) File(entry, "package.ctune")
                   else File(directory, "$id-local.ctune")
        }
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

    private fun decodePackageJSON(directory: File, name: String): JSONObject? = try {
        JSONObject(File(directory, name).readText())
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    }

    private fun navigationStart(
        score: JSONObject, manifest: JSONObject?, route: ArrivalRoute?,
    ): GeoPoint? {
        val modes = listOfNotNull(
            score.optJSONObject("meta")?.opt("mode") as? String,
            manifest?.opt("mode") as? String,
        ).filter { it.isNotBlank() }
        if (modes.isEmpty() || modes.any { it != "site_specific" }) return null
        val nodes = score.optJSONObject("route_graph")?.optJSONArray("nodes") ?: return null
        var explicitStart: GeoPoint? = null
        val ids = HashSet<String>()
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: return null
            val id = (node.opt("id") as? String)?.takeIf { it.isNotBlank() } ?: return null
            if (!ids.add(id)) return null
            val lat = (node.opt("lat") as? Number)?.toDouble() ?: return null
            val lng = (node.opt("lng") as? Number)?.toDouble() ?: return null
            if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
            val role = node.optString("role")
            if (role != "start" && role != "entry") continue
            // A declared start must not contradict the start of the directed path.
            if (explicitStart != null || (route != null && route.startNodeId != id)) return null
            explicitStart = GeoPoint(lat, lng)
        }
        return explicitStart ?: route?.orderedPoints?.firstOrNull()
    }

    private fun catalogueEntry(
        scene: SceneSummary,
        manifest: JSONObject,
        score: JSONObject,
        arrivalRoute: ArrivalRoute?,
        offlineRoute: OfflineRoute = OfflineRoute.fromScore(score, manifest),
    ): JSONObject {
        // Store every ordered node, not the thinned verification checkpoints.
        // These are score coordinates, never the listener's GPS samples.
        val start = arrivalRoute?.orderedPoints?.first() ?: scene.startPoint
        val preview = arrivalRoute?.orderedPoints?.let { points ->
            JSONArray().apply {
                for (p in points) put(JSONObject().put("lat", p.latWgs84).put("lng", p.lngWgs84))
            }
        } ?: score.optJSONObject("route_graph")?.optJSONArray("nodes")
        val meta = score.optJSONObject("meta")
        val players = meta?.optJSONObject("players")
        val playersMin = if (scene.isLocalImport) 1
            else players?.optInt("min", scene.playersMin) ?: scene.playersMin
        val playersMax = if (scene.isLocalImport) 1
            else players?.optInt("max", scene.playersMax) ?: scene.playersMax
        val navigationStart = navigationStart(score, manifest, arrivalRoute)
        return JSONObject()
            .put("offline_route_v1", offlineRoute.toIndex())
            .put("navigation_start_checked", true)
            .put("navigation_start", navigationStart?.let {
                JSONObject().put("lat", it.latWgs84).put("lng", it.lngWgs84)
            })
            .put("id", scene.id)
            .put("title", scene.title)
            .put("creator_id", manifest.optString("author").ifBlank { scene.artist })
            .put("total_distance_m", if (scene.isLocalImport) scene.lengthM
                else meta?.optDouble("total_distance_m", scene.lengthM) ?: scene.lengthM)
            .put("lat", start.latWgs84)
            .put("lng", start.lngWgs84)
            .put("package_object_key", scene.packageObjectKey)
            .put("updated_at_ms", scene.updatedAtMs)
            .put("players_min", playersMin)
            .put("players_max", playersMax)
            .put("weather_tag", meta?.optString("weather_tag", scene.weatherTag) ?: scene.weatherTag)
            .put("mood", meta?.optString("mood", scene.mood) ?: scene.mood)
            .put("accessible", meta?.optBoolean("accessible", scene.accessible) ?: scene.accessible)
            .put("route", preview)
    }

    private fun parseScene(item: JSONObject, fromIndex: Boolean = false): SceneSummary {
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
            navigationStart = if (fromIndex) item.optJSONObject("navigation_start")?.let(::point) else null,
            checkedNavigationStart = fromIndex && item.optBoolean("navigation_start_checked"),
            offlineRoute = if (fromIndex) OfflineRoute.fromIndex(item.optJSONArray("offline_route_v1")) else null,
        )
    }

    internal data class PreparedScene(val summary: SceneSummary, val arrivalRoute: ArrivalRoute?)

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
