package com.chartune.walk

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.round

/** A local map renderer: no tile requests, SDK initialization or coordinate obfuscation. */
internal object OfflineRouteMapAdapter {
    @Composable
    fun Map(
        route: OfflineRoute,
        start: GeoPoint?,
        location: GeoPoint?,
        modifier: Modifier = Modifier,
    ) {
        val projection = remember(route) { Projection(route) }
        val padding = with(LocalDensity.current) { 20.dp.toPx() }
        Canvas(
            modifier.clip(WALK_MAP_SHAPE).background(AbyssBlack)
                .border(WALK_BORDER_WIDTH, ContourLine, WALK_MAP_SHAPE)
                .semantics {
                    contentDescription = "离线路线示意：橙色为乐谱路线，青色为图内当前位置。无街道底图。"
                },
        ) {
            val scale = minOf(
                (size.width - 2 * padding).coerceAtLeast(1f) / projection.width,
                (size.height - 2 * padding).coerceAtLeast(1f) / projection.height,
            )
            fun offset(point: ProjectedPoint) = Offset(
                (size.width / 2 + (point.x - projection.midX) * scale).toFloat(),
                (size.height / 2 - (point.y - projection.midY) * scale).toFloat(),
            )
            val shaped = Path()
            val chords = Path()
            for (line in projection.lines) {
                val path = if (line.isChord) chords else shaped
                var previous: ProjectedPoint? = null
                for (point in line.points) {
                    val pixel = offset(point)
                    if (previous == null || kotlin.math.abs(previous.x - point.x) > projection.halfWorld) {
                        path.moveTo(pixel.x, pixel.y)
                    } else {
                        path.lineTo(pixel.x, pixel.y)
                    }
                    previous = point
                }
            }
            drawPath(shaped, MorningAmber.copy(alpha = 0.24f),
                style = Stroke(7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawPath(shaped, MorningAmber,
                style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            val dash = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx()))
            drawPath(chords, MorningAmber, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, pathEffect = dash))
            for (node in projection.nodes) drawCircle(MorningAmber, 2.8.dp.toPx(), offset(node))

            start?.let(projection::project)?.let(::offset)?.let { point ->
                drawCircle(AbyssBlack, 7.dp.toPx(), point)
                drawCircle(MorningAmber, 5.dp.toPx(), point, style = Stroke(2.dp.toPx()))
            }
            location?.let(projection::project)?.let(::offset)?.let { point ->
                if (point.x in padding / 2..size.width - padding / 2 &&
                    point.y in padding / 2..size.height - padding / 2
                ) {
                    drawCircle(AbyssBlack, 7.dp.toPx(), point)
                    drawCircle(AuroraCyan, 5.dp.toPx(), point)
                }
            }
        }
    }

    private data class ProjectedPoint(val x: Double, val y: Double)
    private data class ProjectedLine(val points: List<ProjectedPoint>, val isChord: Boolean)

    private class Projection(route: OfflineRoute) {
        private val vertices = route.lines.flatMap { it.points }
        private val lons = vertices.map { it.lngWgs84 }.sorted()
        private val minLat = vertices.minOf { it.latWgs84 }
        private val maxLat = vertices.maxOf { it.latWgs84 }
        private val longitudeScale = cos(Math.toRadians((minLat + maxLat) / 2)).coerceAtLeast(0.001)
        private val reference = longitudeReference()
        val halfWorld = 180.0 * longitudeScale
        val lines = route.lines.map { line -> ProjectedLine(line.points.map(::project), line.isChord) }
        val nodes = lines.flatMap { listOf(it.points.first(), it.points.last()) }.distinct()
        private val minX = lines.minOf { line -> line.points.minOf { it.x } }
        private val maxX = lines.maxOf { line -> line.points.maxOf { it.x } }
        val width = (maxX - minX).coerceAtLeast(0.0001)
        val height = (maxLat - minLat).coerceAtLeast(0.0001)
        val midX = (maxX + minX) / 2
        val midY = (maxLat + minLat) / 2

        fun project(point: GeoPoint): ProjectedPoint {
            val delta = point.lngWgs84 - reference
            return ProjectedPoint((delta - 360 * round(delta / 360)) * longitudeScale, point.latWgs84)
        }

        // Center the smallest containing longitude arc, including local routes across ±180°.
        private fun longitudeReference(): Double {
            var cut = lons.first()
            var gap = cut + 360 - lons.last()
            for (i in 1 until lons.size) {
                val candidate = lons[i] - lons[i - 1]
                if (candidate > gap) {
                    gap = candidate
                    cut = lons[i]
                }
            }
            return cut + (360 - gap) / 2
        }
    }
}
