package com.chartune.walk

import org.json.JSONObject

/** Finishing is supported only for a single directed path with an unambiguous start and end. */
internal class ArrivalRoute private constructor(
    val startNodeId: String,
    val orderedPoints: List<GeoPoint>,
    val checkpoints: List<GeoPoint>,
    val distanceM: Double,
) {
    val endPoint: GeoPoint get() = checkpoints.last()

    companion object {
        fun fromScore(score: JSONObject): ArrivalRoute? {
            val graph = score.optJSONObject("route_graph") ?: return null
            val nodes = graph.optJSONArray("nodes") ?: return null
            val edges = graph.optJSONArray("edges") ?: return null
            if (nodes.length() < 2 || edges.length() != nodes.length() - 1) return null

            val points = mutableMapOf<String, GeoPoint>()
            for (index in 0 until nodes.length()) {
                val node = nodes.optJSONObject(index) ?: return null
                val id = (node.opt("id") as? String)?.takeIf { it.isNotBlank() } ?: return null
                val point = GeoPoint(
                    (node.opt("lat") as? Number)?.toDouble() ?: return null,
                    (node.opt("lng") as? Number)?.toDouble() ?: return null,
                )
                if (!point.isValid() || points.put(id, point) != null) return null
            }

            val next = mutableMapOf<String, String>()
            val incoming = mutableSetOf<String>()
            var distanceM = 0.0
            var chordSumM = 0.0
            for (index in 0 until edges.length()) {
                val edge = edges.optJSONObject(index) ?: return null
                val from = edge.opt("from") as? String ?: return null
                val to = edge.opt("to") as? String ?: return null
                val a = points[from] ?: return null
                val b = points[to] ?: return null
                if (from == to || next.put(from, to) != null || !incoming.add(to)) return null
                val chordM = a.distanceTo(b)
                val declaredM = if (edge.has("distance_m")) {
                    (edge.opt("distance_m") as? Number)?.toDouble() ?: return null
                } else chordM
                if (!declaredM.isFinite() || declaredM < 0.0) return null
                chordSumM += chordM
                distanceM += maxOf(chordM, declaredM)
            }

            val start = points.keys.singleOrNull { it !in incoming } ?: return null
            val ordered = generateSequence(start) { next[it] }.take(points.size).toList()
            if (ordered.size != points.size || next[ordered.last()] != null ||
                !distanceM.isFinite() || chordSumM < 30.0
            ) return null

            // Retain the actual start/end. Thin closely spaced intermediate nodes so
            // dense authoring samples do not each require a separate GPS update.
            val checkpoints = mutableListOf(points.getValue(start))
            for (index in 1 until ordered.lastIndex) {
                val point = points.getValue(ordered[index])
                if (point.distanceTo(checkpoints.last()) >= 20.0) checkpoints.add(point)
            }
            checkpoints.add(points.getValue(ordered.last()))
            return ArrivalRoute(start, ordered.map { points.getValue(it) }, checkpoints, distanceM)
        }
    }
}

/** Per-walk evidence only. Once confirmed, arrival stays true until manual finish. */
internal class WalkArrival(
    private val route: ArrivalRoute,
    private val startedAtElapsedMs: Long,
) {
    private data class Sample(val point: GeoPoint, val accuracyM: Double, val elapsedMs: Long)

    // Fixed-radius zones would cover most of a short route, even before moving.
    private val startRadiusM = minOf(CHECKPOINT_RADIUS_M, route.distanceM / 3)
    private val endRadiusM = minOf(END_RADIUS_M, route.distanceM / 3)
    private var previous: Sample? = null
    private var movementAnchor: Sample? = null
    private var verifiedDistanceM = 0.0
    private var nextCheckpoint = 0
    private var firstEndFixMs: Long? = null
    private var seenOutsideEnd = false
    private var arrived = false

    private var awaitingResumeFix = false

    /** Keep the last fix only to check that a short pause ended at the same spot. */
    fun resetAfterPause() {
        awaitingResumeFix = true
        firstEndFixMs = null
    }

    fun onFix(fix: LocationFix, nowElapsedMs: Long): Boolean {
        if (arrived) return true
        val sampledAt = fix.elapsedRealtimeMs ?: return false
        val last = previous
        if (sampledAt <= (last?.elapsedMs ?: startedAtElapsedMs)) {
            return false
        }
        if (nowElapsedMs - sampledAt !in 0L..MAX_FIX_AGE_MS ||
            !fix.point.isValid() || !fix.accuracyM.isFinite() || fix.accuracyM <= 0f ||
            fix.accuracyM > MAX_ACCURACY_M
        ) {
            firstEndFixMs = null
            return false
        }
        val sample = Sample(fix.point, fix.accuracyM.toDouble(), sampledAt)
        if (last != null) {
            val gapMs = sampledAt - last.elapsedMs
            val stepM = sample.point.distanceTo(last.point)
            if (gapMs > MAX_GAP_MS || stepM > MAX_WALK_SPEED_MPS * gapMs / 1000 + STEP_MARGIN_M) {
                // Don't bridge missing fixes or jumps with apparent route progress.
                resetProgress()
            } else if (awaitingResumeFix && movementAnchor != null) {
                // A move while paused cannot carry a walker past a checkpoint.
                if (stepM > last.accuracyM + sample.accuracyM) resetProgress()
                else movementAnchor = sample
            }
        }
        awaitingResumeFix = false
        previous = sample

        val distanceToEndM = sample.point.distanceTo(route.endPoint)
        val outsideEnd = distanceToEndM - sample.accuracyM >= endRadiusM
        val anchor = movementAnchor
        if (anchor == null) {
            if (sample.isWithin(route.checkpoints.first(), startRadiusM)) {
                movementAnchor = sample
                seenOutsideEnd = outsideEnd
                nextCheckpoint++
            }
            return false
        }

        val uncertaintyM = anchor.accuracyM + sample.accuracyM
        val displacementM = sample.point.distanceTo(anchor.point)
        val newDistanceM = (displacementM - uncertaintyM).coerceAtLeast(0.0)
        val anchorGapMs = sampledAt - anchor.elapsedMs
        if (newDistanceM > MAX_WALK_SPEED_MPS * anchorGapMs / 1000) {
            resetProgress()
            return false
        }
        val progressM = verifiedDistanceM + newDistanceM
        seenOutsideEnd = seenOutsideEnd || outsideEnd
        if (displacementM >= maxOf(12.0, 2 * uncertaintyM)) {
            verifiedDistanceM = progressM
            movementAnchor = sample
        }
        if (nextCheckpoint < route.checkpoints.lastIndex) {
            if (sample.isWithin(route.checkpoints[nextCheckpoint], CHECKPOINT_RADIUS_M)) nextCheckpoint++
            return false
        }

        // A single near-end fix is not arrival. Require ordered checkpoints,
        // substantial movement, and another fresh sample in the end zone.
        val withinEnd = distanceToEndM + sample.accuracyM <= endRadiusM
        if (!seenOutsideEnd || !withinEnd || progressM < maxOf(15.0, route.distanceM * 0.5)) {
            firstEndFixMs = null
            return false
        }
        val first = firstEndFixMs
        if (first == null || sampledAt - first > MAX_END_CONFIRM_MS) {
            firstEndFixMs = sampledAt
        } else if (sampledAt - first >= MIN_END_CONFIRM_MS) {
            arrived = true
        }
        return arrived
    }

    private fun Sample.isWithin(checkpoint: GeoPoint, radiusM: Double): Boolean =
        point.distanceTo(checkpoint) + accuracyM <= radiusM

    private fun resetProgress() {
        movementAnchor = null
        verifiedDistanceM = 0.0
        nextCheckpoint = 0
        firstEndFixMs = null
        seenOutsideEnd = false
    }

    private companion object {
        const val MAX_FIX_AGE_MS = 10_000L
        const val MAX_GAP_MS = 30_000L
        const val MAX_ACCURACY_M = 15f
        const val MAX_WALK_SPEED_MPS = 4.0
        const val STEP_MARGIN_M = 12.0
        const val CHECKPOINT_RADIUS_M = 30.0
        const val END_RADIUS_M = 25.0
        const val MIN_END_CONFIRM_MS = 1_500L
        const val MAX_END_CONFIRM_MS = 10_000L
    }
}

private fun GeoPoint.isValid(): Boolean = latWgs84 in -90.0..90.0 && lngWgs84 in -180.0..180.0

// A non-finite result must never count as proximity or as plausible movement.
private fun GeoPoint.distanceTo(other: GeoPoint): Double =
    GeoMath.haversineMeters(this, other).takeIf { it.isFinite() } ?: Double.POSITIVE_INFINITY
