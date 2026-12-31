package com.chartune.walk

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Persisted summary only; environment samples and coordinates are deliberately excluded. */
data class WalkHistoryEntry(
    val id: String,
    val startedAtUtcMs: Long,
    val finishedAtUtcMs: Long,
    val sceneTitle: String,
    val sceneId: String,
    val distanceM: Double,
    val result: WalkFinishResult,
    val eventCount: Int,
    /** Present on new records; old records count environment submissions only. */
    val replayEventCount: Int? = null,
    val exportedWavUri: String? = null,
    /** Monotonic duration for new walks; older records only have UTC labels. */
    val durationMs: Long? = null,
) {
    val displayDurationMs: Long get() = durationMs ?: (finishedAtUtcMs - startedAtUtcMs).coerceAtLeast(0L)
}

/** All I/O is called off the main thread. The lock also covers overlapping ViewModels. */
internal class WalkHistory(private val file: File) {
    fun read(): List<WalkHistoryEntry> = synchronized(fileLock) { readFile() }

    fun save(entry: WalkHistoryEntry): List<WalkHistoryEntry> = synchronized(fileLock) {
        val records = readFile()
        val normalized = entry.copy(
            sceneTitle = entry.sceneTitle.take(MAX_TEXT_LENGTH),
            sceneId = entry.sceneId.take(MAX_TEXT_LENGTH),
            exportedWavUri = entry.exportedWavUri?.let(::safeWavUri),
        )
        val updated = if (records.any { it.id == entry.id }) {
            records.map { if (it.id == entry.id) normalized else it }
        } else {
            (listOf(normalized) + records).take(MAX_RECORDS)
        }
        writeFile(updated)
    }

    private fun readFile(): List<WalkHistoryEntry> {
        if (!file.exists()) return emptyList()
        if (file.length() > MAX_FILE_BYTES) throw IOException("Walk history exceeds size limit")
        val root = try {
            JSONObject(file.readText(Charsets.UTF_8))
        } catch (error: JSONException) {
            // Preserve corrupt bytes: returning an empty snapshot here would let
            // the next save silently replace the user's only history copy.
            throw IOException("Walk history JSON is corrupt", error)
        }
        // Accept unversioned legacy data; do not overwrite a file from a newer app.
        val version = if (root.isNull("version")) null else root.opt("version")?.toString()
        if (version != null && version != "0" && version != VERSION.toString()) {
            throw IOException("Unsupported walk history version")
        }
        val rows = root.optJSONArray("records")
            ?: throw IOException("Walk history records are missing or malformed")
        val decoded = buildList {
            val seen = mutableSetOf<String>()
            for (index in 0 until rows.length()) {
                val entry = rows.optJSONObject(index)?.let { decode(it, index) } ?: continue
                if (seen.add(entry.id)) add(entry)
                if (size == MAX_RECORDS) break
            }
        }
        if (rows.length() > 0 && decoded.isEmpty()) {
            throw IOException("Walk history contains no readable records")
        }
        return decoded
    }

    private fun writeFile(records: List<WalkHistoryEntry>): List<WalkHistoryEntry> {
        val rows = JSONArray().apply { records.forEach { put(it.toJson()) } }
        val bytes = JSONObject().put("version", VERSION).put("records", rows)
            .toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FILE_BYTES) throw IOException("Walk history exceeds size limit")
        val temp = File(file.parentFile, "${file.name}.tmp")
        try {
            temp.outputStream().use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            // No non-atomic fallback: on failure keep the previous snapshot.
            Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
        return records
    }

    private fun decode(value: JSONObject, index: Int): WalkHistoryEntry? {
        val started = value.optLong("started_at_utc_ms", 0L)
        val finished = value.optLong("finished_at_utc_ms", 0L)
        if (started <= 0L || finished <= 0L) return null
        return WalkHistoryEntry(
            id = (value.opt("id") as? String)?.take(64)?.takeIf { it.isNotBlank() }
                ?: "legacy-$started-$finished-$index",
            startedAtUtcMs = started,
            finishedAtUtcMs = finished,
            sceneTitle = (value.opt("scene_title") as? String).orEmpty().take(MAX_TEXT_LENGTH),
            sceneId = (value.opt("scene_id") as? String).orEmpty().take(MAX_TEXT_LENGTH),
            distanceM = value.optDouble("distance_m", 0.0).takeIf { it.isFinite() && it >= 0 } ?: 0.0,
            result = WalkFinishResult.entries.firstOrNull { it.name == value.optString("result") }
                ?: WalkFinishResult.UNVERIFIED,
            eventCount = value.optLong("event_count", 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            replayEventCount = value.optLong("replay_event_count", -1L)
                .takeIf { it >= 0L }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt(),
            exportedWavUri = (value.opt("exported_wav_uri") as? String)?.let(::safeWavUri),
            durationMs = value.opt("duration_ms")?.toString()?.toLongOrNull()?.takeIf { it >= 0L },
        )
    }

    private fun WalkHistoryEntry.toJson() = JSONObject()
        .put("id", id)
        .put("started_at_utc_ms", startedAtUtcMs)
        .put("finished_at_utc_ms", finishedAtUtcMs)
        .put("scene_title", sceneTitle)
        .put("scene_id", sceneId)
        .put("distance_m", distanceM)
        .put("result", result.name)
        .put("event_count", eventCount)
        .also { json ->
            replayEventCount?.let { json.put("replay_event_count", it) }
            durationMs?.let { json.put("duration_ms", it) }
            exportedWavUri?.let(::safeWavUri)?.let { json.put("exported_wav_uri", it) }
        }

    private fun safeWavUri(uri: String): String? =
        uri.takeIf { it.length <= 96 && mediaAudioItem.matches(it) }

    private companion object {
        const val VERSION = 1
        const val MAX_RECORDS = 50
        const val MAX_TEXT_LENGTH = 512
        const val MAX_FILE_BYTES = 512 * 1024L
        val fileLock = Any()
        // Only a local MediaStore audio item, not a file path, foreign provider, or URI with tokens.
        val mediaAudioItem = Regex("content://media/(external|external_primary|[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4})/audio/media/[0-9]{1,19}")
    }
}
