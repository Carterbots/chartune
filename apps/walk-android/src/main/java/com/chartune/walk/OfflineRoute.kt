package com.chartune.walk

import org.json.JSONArray
import org.json.JSONObject

/** WGS-84 score geometry only. Each line is one declared edge, never an inferred connection. */
data class OfflineRoute private constructor(val lines: List<Line>) {
    data class Line(val points: List<GeoPoint>, val isChord: Boolean)

    internal fun toIndex(): JSONArray = JSONArray().apply {
        for (line in lines) {
            val points = JSONArray()
            for (point in line.points) points.put(JSONArray().put(point.latWgs84).put(point.lngWgs84))
            put(JSONObject().put("points", points).put("chord", line.isChord))
        }
    }

    internal companion object {
        val Unavailable = OfflineRoute(emptyList())
        private const val MAX_NODES = 2_048
        private const val MAX_EDGES = 1_024
        private const val MAX_POINTS = 8_192
        private const val ENDPOINT_TOLERANCE_M = 25.0

        fun fromScore(score: JSONObject, manifest: JSONObject?): OfflineRoute {
            if (score.optJSONObject("meta")?.optString("mode") == "relocatable" ||
                manifest?.optString("mode") == "relocatable"
            ) return Unavailable
            val graph = score.optJSONObject("route_graph") ?: return Unavailable
            val nodes = graph.optJSONArray("nodes") ?: return Unavailable
            val edges = graph.optJSONArray("edges") ?: return Unavailable
            if (nodes.length() !in 1..MAX_NODES || edges.length() !in 1..MAX_EDGES) return Unavailable
            val points = HashMap<String, GeoPoint>()
            for (i in 0 until nodes.length()) {
                val node = nodes.optJSONObject(i) ?: return Unavailable
                val id = (node.opt("id") as? String)?.takeIf { it.isNotBlank() } ?: return Unavailable
                val point = readPoint(node) ?: return Unavailable
                if (points.put(id, point) != null) return Unavailable
            }

            var remaining = MAX_POINTS
            var shapeBudget = MAX_POINTS
            val lines = ArrayList<Line>(edges.length())
            for (i in 0 until edges.length()) {
                val edge = edges.optJSONObject(i) ?: return Unavailable
                val from = points[edge.opt("from") as? String ?: return Unavailable] ?: return Unavailable
                val to = points[edge.opt("to") as? String ?: return Unavailable] ?: return Unavailable
                if (remaining < 2) return Unavailable
                val shape = edge.opt("polyline")
                val chord = Line(listOf(from, to), isChord = true)
                val line = when (shape) {
                    is String -> {
                        val decoded = decodeE5(shape, shapeBudget) ?: return Unavailable
                        shapeBudget -= decoded.attempts
                        buildEncodedLine(from, to, decoded.points) ?: chord
                    }
                    is JSONArray -> {
                        if (shape.length() > shapeBudget) return Unavailable
                        shapeBudget -= shape.length()
                        val points = buildArrayLine(from, to, shape, remaining) ?: return Unavailable
                        if (points.size > 2) Line(points, isChord = false) else chord
                    }
                    else -> chord
                }
                if (line.points.size > remaining) return Unavailable
                remaining -= line.points.size
                lines += line
            }
            return if (lines.any { line ->
                line.points.asSequence().drop(1).any { GeoMath.haversineMeters(line.points.first(), it) > 0.01 }
            }) {
                OfflineRoute(lines)
            } else Unavailable
        }

        /** Unknown cache metadata can be reconstructed; it does not invalidate the playable package. */
        fun fromIndex(value: JSONArray?): OfflineRoute? {
            value ?: return null
            if (value.length() > MAX_EDGES) return null
            var remaining = MAX_POINTS
            val lines = ArrayList<Line>(value.length())
            for (i in 0 until value.length()) {
                val item = value.optJSONObject(i) ?: return null
                val points = item.optJSONArray("points") ?: return null
                val chord = item.opt("chord") as? Boolean ?: return null
                if (points.length() !in 2..remaining || (chord && points.length() != 2)) return null
                remaining -= points.length()
                val line = ArrayList<GeoPoint>(points.length())
                for (j in 0 until points.length()) line.add(readPoint(points.optJSONArray(j)) ?: return null)
                lines += Line(line, chord)
            }
            return OfflineRoute(lines)
        }

        private fun readPoint(value: Any?): GeoPoint? {
            val (lat, lng) = when (value) {
                is JSONObject -> value.opt("lat") to value.opt("lng")
                is JSONArray -> value.opt(0) to value.opt(1)
                else -> return null
            }
            return coordinate((lat as? Number)?.toDouble() ?: return null, (lng as? Number)?.toDouble() ?: return null)
        }

        private fun coordinate(lat: Double, lng: Double): GeoPoint? =
            if (lat in -90.0..90.0 && lng in -180.0..180.0) GeoPoint(lat, lng) else null

        private fun buildEncodedLine(from: GeoPoint, to: GeoPoint, decoded: MutableList<GeoPoint>): Line? {
            if (decoded.size < 2 ||
                GeoMath.haversineMeters(from, decoded.first()) > ENDPOINT_TOLERANCE_M ||
                GeoMath.haversineMeters(to, decoded.last()) > ENDPOINT_TOLERANCE_M
            ) return null
            decoded[0] = from
            decoded[decoded.lastIndex] = to
            return Line(decoded, isChord = false)
        }

        private fun buildArrayLine(from: GeoPoint, to: GeoPoint, geometry: JSONArray, limit: Int): List<GeoPoint>? {
            val line = arrayListOf(from)
            for (i in 0 until geometry.length()) {
                val point = readPoint(geometry.opt(i)) ?: continue
                if (GeoMath.haversineMeters(line.last(), point) > 0.01) {
                    if (line.size >= limit - 1) return null
                    line += point
                }
            }
            line += to
            return line
        }

        private data class DecodedShape(val points: MutableList<GeoPoint>, val attempts: Int)

        // Malformed encodings yield no points (use endpoint chord), but still consume the budget.
        private fun decodeE5(text: String, limit: Int): DecodedShape? {
            if (text.length > limit * 14) return null
            var offset = 0
            fun delta(): Long? {
                var bits = 0L
                for (shift in 0..30 step 5) {
                    if (offset == text.length) return null
                    val code = text[offset++].code - 63
                    if (code !in 0..63) return null
                    bits = bits or ((code and 31).toLong() shl shift)
                    if (code < 32) return if ((bits and 1L) != 0L) -(bits shr 1) - 1 else bits shr 1
                }
                return null
            }
            var lat = 0L
            var lng = 0L
            val points = ArrayList<GeoPoint>()
            fun malformed() = DecodedShape(mutableListOf(), points.size + 1)
            while (offset < text.length) {
                if (points.size == limit) return null
                lat += delta() ?: return malformed()
                lng += delta() ?: return malformed()
                val point = coordinate(lat / 100_000.0, lng / 100_000.0) ?: return malformed()
                points += point
            }
            return DecodedShape(points, points.size)
        }
    }
}
