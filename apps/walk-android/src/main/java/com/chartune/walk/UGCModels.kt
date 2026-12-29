package com.chartune.walk

import org.json.JSONArray
import org.json.JSONObject

/**
 * Light UGC「把这条路写成歌」models, mirroring iOS UGCModels.swift.
 *
 * docs/architecture.md §4.3: zero-threshold creation in four steps -- pick a
 * template style, walk the route, drop marks along the way, and
 * the app arranges a .ctune score draft. Templates reference stem
 * files from the template asset pack in
 * filesDir/ctune/templates/<template id>/; the generated
 * score.json follows the exact schema libctune parses
 * (core/libctune/src/scheduler/scene.cpp): meta / route_graph /
 * music_graph / triggers / echo_slots, WGS-84 lat/lng, meters.
 */

data class SongTemplate(
    val id: String,
    val name: String,
    val mood: String,
    val bpm: Double,
    val key: String,
    val timeSignature: List<Int>,
    /** Stem file names inside the template asset directory. */
    val introStems: List<String>,
    val mainPool: List<String>,
    val finaleStems: List<String>,
    val echoDspPreset: String,
) {
    val allStems: List<String> get() = introStems + mainPool + finaleStems

    companion object {
        val catalogue: List<SongTemplate> = listOf(
            SongTemplate(
                id = "tpl_morning_folk",
                name = "晨光民谣",
                mood = "木吉他与口琴 · 适合清晨的公园与河边",
                bpm = 92.0,
                key = "G_major",
                timeSignature = listOf(4, 4),
                introStems = listOf("folk_guitar_intro.ogg"),
                mainPool = listOf(
                    "folk_guitar_a.ogg",
                    "folk_guitar_b.ogg",
                    "folk_harmonica_a.ogg",
                ),
                finaleStems = listOf(
                    "folk_guitar_finale.ogg",
                    "folk_strings_finale.ogg",
                ),
                echoDspPreset = "warm_memory_v1",
            ),
            SongTemplate(
                id = "tpl_rainy_ambient",
                name = "雨夜氛围",
                mood = "钢琴与合成器垫 · 适合雨天与夜晚的街道",
                bpm = 72.0,
                key = "D_minor",
                timeSignature = listOf(4, 4),
                introStems = listOf("rain_piano_intro.ogg"),
                mainPool = listOf(
                    "rain_piano_a.ogg",
                    "rain_pad_a.ogg",
                    "rain_piano_b.ogg",
                ),
                finaleStems = listOf(
                    "rain_piano_finale.ogg",
                    "rain_pad_finale.ogg",
                ),
                echoDspPreset = "ethereal_memory_v1",
            ),
            SongTemplate(
                id = "tpl_city_groove",
                name = "城市律动",
                mood = "贝斯与鼓机 · 适合热闹的街区与市集",
                bpm = 112.0,
                key = "A_minor",
                timeSignature = listOf(4, 4),
                introStems = listOf("city_bass_intro.ogg"),
                mainPool = listOf(
                    "city_bass_a.ogg",
                    "city_drums_a.ogg",
                    "city_keys_a.ogg",
                ),
                finaleStems = listOf(
                    "city_bass_finale.ogg",
                    "city_drums_finale.ogg",
                    "city_keys_finale.ogg",
                ),
                echoDspPreset = "street_memory_v1",
            ),
            SongTemplate(
                id = "tpl_sunset_strings",
                name = "日落弦乐",
                mood = "弦乐四重奏 · 适合湖边、桥上与黄金时刻",
                bpm = 84.0,
                key = "D_major",
                timeSignature = listOf(3, 4),
                introStems = listOf("strings_intro.ogg"),
                mainPool = listOf(
                    "strings_theme_a.ogg",
                    "strings_theme_b.ogg",
                    "strings_cello_a.ogg",
                ),
                finaleStems = listOf(
                    "strings_finale.ogg",
                    "strings_cello_finale.ogg",
                ),
                echoDspPreset = "ethereal_memory_v1",
            ),
        )

        fun byId(id: String): SongTemplate =
            catalogue.firstOrNull { it.id == id } ?: catalogue[0]
    }
}

enum class RouteMarkKind(val apiValue: String, val displayName: String) {
    EMOTION("emotion", "情绪标记"),
    VOICE("voice", "语音标记"),
    PHOTO("photo", "照片标记"),
    ;

    companion object {
        fun fromApi(value: String): RouteMarkKind =
            entries.firstOrNull { it.apiValue == value } ?: EMOTION
    }
}

/**
 * A mark dropped while walking the route. Voice/photo marks keep
 * their media file name inside the draft directory; the mark's
 * coordinate becomes a score node so the moment is musically
 * anchored to the spot.
 */
data class RouteMark(
    val id: String,
    val kind: RouteMarkKind,
    val note: String,
    val latWgs84: Double,
    val lngWgs84: Double,
    val distanceAlongM: Double,
    val timestampMs: Long,
    val mediaFileName: String?,
) {
    val point: GeoPoint get() = GeoPoint(latWgs84, lngWgs84)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("kind", kind.apiValue)
        .put("note", note)
        .put("lat", latWgs84)
        .put("lng", lngWgs84)
        .put("distance_along_m", distanceAlongM)
        .put("timestamp_ms", timestampMs)
        .apply {
            mediaFileName?.let { put("media_file_name", it) }
        }

    companion object {
        fun fromJson(json: JSONObject): RouteMark = RouteMark(
            id = json.getString("id"),
            kind = RouteMarkKind.fromApi(json.optString("kind")),
            note = json.optString("note"),
            latWgs84 = json.optDouble("lat", 0.0),
            lngWgs84 = json.optDouble("lng", 0.0),
            distanceAlongM = json.optDouble("distance_along_m", 0.0),
            timestampMs = json.optLong("timestamp_ms", 0L),
            mediaFileName = json.optString("media_file_name")
                .takeIf { it.isNotBlank() },
        )
    }
}

data class TrackPoint(
    val latWgs84: Double,
    val lngWgs84: Double,
    val timestampMs: Long,
) {
    val point: GeoPoint get() = GeoPoint(latWgs84, lngWgs84)

    fun toJson(): JSONObject = JSONObject()
        .put("lat", latWgs84)
        .put("lng", lngWgs84)
        .put("timestamp_ms", timestampMs)

    companion object {
        fun fromJson(json: JSONObject): TrackPoint = TrackPoint(
            latWgs84 = json.optDouble("lat", 0.0),
            lngWgs84 = json.optDouble("lng", 0.0),
            timestampMs = json.optLong("timestamp_ms", 0L),
        )
    }
}

/**
 * A locally saved UGC draft: the generated score plus everything
 * needed to re-open, audition and submit it later. Persisted as
 * draft.json next to score.json in filesDir/ugc/<draft id>/.
 */
data class UgcDraft(
    val id: String,
    val title: String,
    val templateId: String,
    val createdAtMs: Long,
    val totalDistanceM: Double,
    val nodeCount: Int,
    val marks: List<RouteMark>,
    val track: List<TrackPoint>,
    /** Object key once submitted; null while purely local. */
    val submittedObjectKey: String?,
    val submittedAtMs: Long?,
    /** CDN download URL returned by the presign call, for sharing. */
    val shareUrl: String?,
) {
    val template: SongTemplate get() = SongTemplate.byId(templateId)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("template_id", templateId)
        .put("created_at_ms", createdAtMs)
        .put("total_distance_m", totalDistanceM)
        .put("node_count", nodeCount)
        .put(
            "marks",
            JSONArray().apply { marks.forEach { put(it.toJson()) } },
        )
        .put(
            "track",
            JSONArray().apply { track.forEach { put(it.toJson()) } },
        )
        .apply {
            submittedObjectKey?.let { put("submitted_object_key", it) }
            submittedAtMs?.let { put("submitted_at_ms", it) }
            shareUrl?.let { put("share_url", it) }
        }

    companion object {
        fun fromJson(json: JSONObject): UgcDraft {
            val marksJson = json.optJSONArray("marks")
            val trackJson = json.optJSONArray("track")
            return UgcDraft(
                id = json.getString("id"),
                title = json.optString("title"),
                templateId = json.optString("template_id"),
                createdAtMs = json.optLong("created_at_ms", 0L),
                totalDistanceM = json.optDouble("total_distance_m", 0.0),
                nodeCount = json.optInt("node_count", 0),
                marks = buildList {
                    if (marksJson != null) {
                        for (i in 0 until marksJson.length()) {
                            add(RouteMark.fromJson(marksJson.getJSONObject(i)))
                        }
                    }
                },
                track = buildList {
                    if (trackJson != null) {
                        for (i in 0 until trackJson.length()) {
                            add(TrackPoint.fromJson(trackJson.getJSONObject(i)))
                        }
                    }
                },
                submittedObjectKey = json.optString("submitted_object_key")
                    .takeIf { it.isNotBlank() },
                submittedAtMs = json.optLongOrNull("submitted_at_ms"),
                shareUrl = json.optString("share_url")
                    .takeIf { it.isNotBlank() },
            )
        }
    }
}

/** One generated score node, for map display and audition. */
data class DraftNode(
    val id: String,
    val name: String,
    val point: GeoPoint,
    val radiusM: Double,
)

/**
 * Arranges a walked track + marks into a score draft, identical to
 * iOS ScoreDraftGenerator: start node -> spaced waypoints (marks
 * become named nodes) -> end node; intro segment at the start,
 * variation pool along the way, finale on entering the end zone;
 * an Echo slot at the first mark (or middle node).
 */
object ScoreDraftGenerator {
    /** Node spacing along the walked track, meters. Closer spacing
     * gives finer musical geography; 150 m keeps a 1.6 km route at
     * about eleven nodes. */
    const val NODE_SPACING_M = 150.0
    const val MAX_NODES = 24
    const val NODE_RADIUS_M = 30.0
    const val MIN_ROUTE_M = 50.0

    data class Generated(
        val scoreJson: JSONObject,
        val nodes: List<DraftNode>,
        val totalDistanceM: Double,
    )

    fun generate(
        draftId: String,
        title: String,
        template: SongTemplate,
        track: List<TrackPoint>,
        marks: List<RouteMark>,
    ): Generated? {
        if (track.size < 2) return null
        val totalDistanceM = trackDistance(track)
        if (totalDistanceM < MIN_ROUTE_M) return null
        val waypoints = simplify(track, marks)
        if (waypoints.size < 2) return null

        val nodes = waypoints.mapIndexed { index, waypoint ->
            val mark = waypoint.mark
            val name = when {
                index == 0 -> "起点"
                index == waypoints.lastIndex -> "终点"
                mark != null -> mark.note
                    .ifBlank { mark.kind.displayName }
                else -> "途经点 $index"
            }
            DraftNode(
                id = "n_$index",
                name = name,
                point = waypoint.point,
                radiusM = NODE_RADIUS_M,
            )
        }

        val scoreNodes = JSONArray()
        nodes.forEach { node ->
            scoreNodes.put(
                JSONObject()
                    .put("id", node.id)
                    .put("name", node.name)
                    .put("lat", node.point.latWgs84)
                    .put("lng", node.point.lngWgs84)
                    .put("radius_m", node.radiusM)
                    .put("role", "solo")
            )
        }
        val edges = JSONArray()
        for (index in 0 until waypoints.lastIndex) {
            edges.put(
                JSONObject()
                    .put("from", "n_$index")
                    .put("to", "n_${index + 1}")
                    .put(
                        "distance_m",
                        GeoMath.haversineMeters(
                            waypoints[index].point,
                            waypoints[index + 1].point,
                        ),
                    )
            )
        }

        val segments = JSONObject()
            .put(
                "seg_intro",
                segmentJson(
                    bars = 8,
                    loopMode = "loop",
                    stems = template.introStems,
                    pool = null,
                    tailMs = 2000,
                ),
            )
            .put(
                "seg_main",
                segmentJson(
                    bars = 8,
                    loopMode = "random_variation",
                    stems = null,
                    pool = template.mainPool,
                    tailMs = 2000,
                ),
            )
            .put(
                "seg_finale",
                segmentJson(
                    bars = 8,
                    loopMode = "play_once_then_outro",
                    stems = template.finaleStems,
                    pool = null,
                    tailMs = 3000,
                ),
            )
        val transitions = JSONArray()
            .put(transitionJson("seg_intro", "seg_main"))
            .put(transitionJson("seg_main", "seg_finale"))

        val triggers = JSONArray()
        if (waypoints.size > 2) {
            triggers.put(triggerJson("trg_main", "n_1", "seg_main"))
        }
        triggers.put(
            triggerJson(
                "trg_finale",
                "n_${waypoints.lastIndex}",
                "seg_finale",
            )
        )

        val echoNodeIndex = waypoints.indexOfFirst { it.mark != null }
            .takeIf { it >= 0 } ?: (waypoints.size / 2)
        val echoSlots = JSONArray().put(
            JSONObject()
                .put("node_id", "n_$echoNodeIndex")
                .put("max_duration_s", 8)
                .put("dsp_preset", template.echoDspPreset)
                .put("probability", 0.6)
                .put("max_concurrent", 1)
                .put("key_lock", template.key)
        )

        val document = JSONObject()
            .put("schema_version", "1.0.0")
            .put(
                "meta",
                JSONObject()
                    .put("id", draftId)
                    .put("title", title)
                    .put("mode", "site_specific")
                    .put("coord_system", "WGS84")
                    .put(
                        "players",
                        JSONObject()
                            .put("min", 1)
                            .put("max", 1)
                            .put("roles", JSONArray().put("solo")),
                    )
                    .put("total_distance_m", totalDistanceM)
                    .put("bpm", template.bpm)
                    .put(
                        "time_signature",
                        JSONArray().apply {
                            template.timeSignature.forEach { put(it) }
                        },
                    )
                    .put("key", template.key),
            )
            .put(
                "route_graph",
                JSONObject()
                    .put("nodes", scoreNodes)
                    .put("edges", edges),
            )
            .put(
                "music_graph",
                JSONObject()
                    .put("segments", segments)
                    .put("transitions", transitions),
            )
            .put("triggers", triggers)
            .put("echo_slots", echoSlots)

        return Generated(document, nodes, totalDistanceM)
    }

    fun trackDistance(track: List<TrackPoint>): Double {
        var total = 0.0
        for (index in 1 until track.size) {
            total += GeoMath.haversineMeters(
                track[index - 1].point,
                track[index].point,
            )
        }
        return total
    }

    private fun segmentJson(
        bars: Int,
        loopMode: String,
        stems: List<String>?,
        pool: List<String>?,
        tailMs: Int,
    ): JSONObject = JSONObject()
        .put("bars", bars)
        .put("loop_mode", loopMode)
        .apply {
            stems?.let {
                put("stems", JSONArray().apply { it.forEach { name -> put(name) } })
            }
            pool?.let {
                put("pool", JSONArray().apply { it.forEach { name -> put(name) } })
            }
        }
        .put("tail_ms", tailMs)

    private fun transitionJson(from: String, to: String): JSONObject =
        JSONObject()
            .put("from", from)
            .put("to", to)
            .put("quantize", "next_bar")
            .put("crossfade_ms", 200)

    private fun triggerJson(
        id: String,
        targetNode: String,
        segment: String,
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("type", "zone_enter")
        .put("target_node", targetNode)
        .put("hysteresis_m", 10.0)
        .put(
            "actions",
            JSONArray().put(
                JSONObject()
                    .put("cmd", "goto_segment")
                    .put("segment", segment)
            ),
        )

    private data class Waypoint(
        val point: GeoPoint,
        val distanceAlongM: Double,
        var mark: RouteMark?,
    )

    /**
     * Pick start, then a waypoint every [NODE_SPACING_M], forcing a
     * waypoint at each mark, then the end. Marks closer than 30 m
     * to an existing waypoint merge into it.
     */
    private fun simplify(
        track: List<TrackPoint>,
        marks: List<RouteMark>,
    ): List<Waypoint> {
        val cumulative = DoubleArray(track.size)
        for (index in 1 until track.size) {
            cumulative[index] = cumulative[index - 1] +
                GeoMath.haversineMeters(
                    track[index - 1].point,
                    track[index].point,
                )
        }
        val total = cumulative.last()

        val waypoints = mutableListOf(
            Waypoint(track.first().point, 0.0, null)
        )
        var nextAt = NODE_SPACING_M
        for (index in 1 until track.lastIndex) {
            if (cumulative[index] >= nextAt) {
                waypoints += Waypoint(
                    track[index].point,
                    cumulative[index],
                    null,
                )
                nextAt = cumulative[index] + NODE_SPACING_M
            }
        }
        for (mark in marks.sortedBy { it.distanceAlongM }) {
            val existing = waypoints.firstOrNull {
                kotlin.math.abs(it.distanceAlongM - mark.distanceAlongM) < 30.0
            }
            when {
                existing != null -> {
                    if (existing.mark == null) existing.mark = mark
                }
                mark.distanceAlongM > 0.0 && mark.distanceAlongM < total ->
                    waypoints += Waypoint(
                        mark.point,
                        mark.distanceAlongM,
                        mark,
                    )
            }
        }
        waypoints.sortBy { it.distanceAlongM }
        waypoints += Waypoint(track.last().point, total, null)

        if (waypoints.size <= MAX_NODES) return waypoints
        // Keep start, end and every mark; thin the rest evenly.
        val marked = waypoints.filter { it.mark != null }
        val plain = waypoints.filter { it.mark == null }
        val keepPlain = maxOf(2, MAX_NODES - marked.size)
        val stride = plain.size.toDouble() / keepPlain
        val thinned = mutableListOf<Waypoint>()
        var cursor = 0.0
        while (cursor.toInt() < plain.size) {
            thinned += plain[cursor.toInt()]
            cursor += stride
        }
        if (thinned.lastOrNull()?.distanceAlongM != total) {
            thinned += waypoints.last()
        }
        return (thinned + marked).sortedBy { it.distanceAlongM }
    }
}
