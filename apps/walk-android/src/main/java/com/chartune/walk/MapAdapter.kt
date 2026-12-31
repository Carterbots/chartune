package com.chartune.walk

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.View
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory as AMapCameraUpdateFactory
import com.amap.api.maps.MapView as AMapView
import com.amap.api.maps.MapsInitializer
import com.amap.api.maps.model.BitmapDescriptorFactory
import com.amap.api.maps.model.LatLng as AMapLatLng
import com.amap.api.maps.model.Marker
import com.amap.api.maps.model.MarkerOptions
import com.amap.api.maps.model.Polyline
import com.amap.api.maps.model.PolylineOptions
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory as MapLibreCameraUpdateFactory
import org.maplibre.android.geometry.LatLng as MapLibreLatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView as MapLibreMapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource

/**
 * Unified map boundary (SPEC sections 2 and 4.1). Business code only
 * ever speaks WGS-84 through this interface. The AMap adapter converts
 * WGS-84 <-> GCJ-02 internally for rendering/picking in mainland
 * China; GCJ-02 coordinates never leave the adapter, are never
 * uploaded and never reach libctune. The MapLibre adapter renders
 * WGS-84 directly on OSM tiles.
 */
interface MapAdapter {
    fun createMapView(context: Context): View
    fun onCreate(savedInstanceState: Bundle?)
    fun onStart() = Unit
    fun onResume()
    fun onPause()
    fun onStop() = Unit
    fun onDestroy()
    fun onSaveInstanceState(outState: Bundle)
    fun moveCamera(centerWgs84: GeoPoint, zoom: Double)
    fun showRoute(routePointsWgs84: List<GeoPoint>, nodePointsWgs84: List<GeoPoint>) =
        showRouteEdges(listOf(routePointsWgs84), nodePointsWgs84)
    fun showRouteEdges(linesWgs84: List<List<GeoPoint>>, nodePointsWgs84: List<GeoPoint>)
    fun showUserLocation(pointWgs84: GeoPoint?)

    /** Echo markers (violet #B39DDB), WGS-84 in, converted inside
     * the adapter like every other point. Default: no markers. */
    fun showEchoes(echoPointsWgs84: List<GeoPoint>) = Unit
    /** Callback receives WGS-84, converted back inside the adapter. */
    fun setOnMapClickListener(listener: ((GeoPoint) -> Unit)?)
}

object MapAdapterFactory {
    /** Builds a handoff without creating a map view or initializing a map SDK. */
    fun walkingDirectionsUri(region: Region, destination: GeoPoint): Uri = when (region) {
        Region.CN -> {
            val gcj = Gcj02.wgs84ToGcj02(destination)
            Uri.parse("https://uri.amap.com/navigation").buildUpon()
                .appendQueryParameter("to", "${gcj.longitude},${gcj.latitude},起点")
                .appendQueryParameter("coordinate", "gaode")
                .appendQueryParameter("mode", "walk")
                .appendQueryParameter("src", "chartune")
                .appendQueryParameter("callnative", "1").build()
        }
        Region.GLOBAL -> Uri.parse("https://www.google.com/maps/dir/").buildUpon()
            .appendQueryParameter("api", "1")
            .appendQueryParameter("destination", "${destination.latWgs84},${destination.lngWgs84}")
            .appendQueryParameter("travelmode", "walking").build()
    }

    const val DEFAULT_MAPLIBRE_STYLE_URL = "https://demotiles.maplibre.org/style.json"

    /**
     * @param privacyConsented AMap requires the privacy show/agree calls
     * before the map renders; pass true only after the user has seen
     * and accepted the map privacy policy in the UI.
     */
    fun create(
        context: Context,
        region: Region,
        privacyConsented: Boolean,
        mapLibreStyleUrl: String = DEFAULT_MAPLIBRE_STYLE_URL,
    ): MapAdapter = when (region) {
        Region.CN -> AMapAdapter(context, privacyConsented)
        Region.GLOBAL -> MapLibreMapAdapter(context, mapLibreStyleUrl)
    }
}

/** Standard GCJ-02 obfuscation transform. Internal to this file. */
internal object Gcj02 {
    private const val SEMI_MAJOR_AXIS = 6378245.0
    private const val ECCENTRICITY_SQ = 0.00669342162296594323

    private data class GcjPoint(val lat: Double, val lng: Double)

    private fun outOfChina(lat: Double, lng: Double): Boolean =
        lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y +
            0.2 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * Math.PI) + 20.0 * sin(2.0 * x * Math.PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * Math.PI) + 40.0 * sin(y / 3.0 * Math.PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * Math.PI) + 320.0 * sin(y * Math.PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLng(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y +
            0.1 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * Math.PI) + 20.0 * sin(2.0 * x * Math.PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * Math.PI) + 40.0 * sin(x / 3.0 * Math.PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * Math.PI) + 300.0 * sin(x / 30.0 * Math.PI)) * 2.0 / 3.0
        return ret
    }

    private fun wgs84ToGcj02Raw(point: GeoPoint): GcjPoint {
        if (outOfChina(point.latWgs84, point.lngWgs84)) {
            return GcjPoint(point.latWgs84, point.lngWgs84)
        }
        var dLat = transformLat(point.lngWgs84 - 105.0, point.latWgs84 - 35.0)
        var dLng = transformLng(point.lngWgs84 - 105.0, point.latWgs84 - 35.0)
        val radLat = point.latWgs84 / 180.0 * Math.PI
        var magic = sin(radLat)
        magic = 1.0 - ECCENTRICITY_SQ * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = dLat * 180.0 /
            ((SEMI_MAJOR_AXIS * (1.0 - ECCENTRICITY_SQ)) / (magic * sqrtMagic) * Math.PI)
        dLng = dLng * 180.0 /
            (SEMI_MAJOR_AXIS / sqrtMagic * cos(radLat) * Math.PI)
        return GcjPoint(point.latWgs84 + dLat, point.lngWgs84 + dLng)
    }

    fun wgs84ToGcj02(point: GeoPoint): AMapLatLng {
        val gcj = wgs84ToGcj02Raw(point)
        return AMapLatLng(gcj.lat, gcj.lng)
    }

    /** Iterative inverse; converges to well under a meter. */
    fun gcj02ToWgs84(latGcj02: Double, lngGcj02: Double): GeoPoint {
        if (outOfChina(latGcj02, lngGcj02)) return GeoPoint(latGcj02, lngGcj02)
        var guess = GeoPoint(latGcj02, lngGcj02)
        repeat(5) {
            val converted = wgs84ToGcj02Raw(guess)
            guess = GeoPoint(
                guess.latWgs84 + (latGcj02 - converted.lat),
                guess.lngWgs84 + (lngGcj02 - converted.lng),
            )
        }
        return guess
    }
}

private const val ROUTE_COLOR = 0xFFF5B971.toInt() // morning amber
private const val USER_COLOR = 0xFF64E3D4.toInt() // aurora cyan
private const val ECHO_COLOR = 0xFFB39DDB.toInt() // echo violet

/** Mainland China adapter on the AMap 3D SDK. All GCJ-02 handling is
 * confined to this class. */
class AMapAdapter(
    private val context: Context,
    privacyConsented: Boolean,
) : MapAdapter {
    private var mapView: AMapView? = null
    private var aMap: AMap? = null
    private val routePolylines = mutableListOf<Polyline>()
    private val nodeMarkers = mutableListOf<Marker>()
    private val echoMarkers = mutableListOf<Marker>()
    private var userMarker: Marker? = null
    private var clickListener: ((GeoPoint) -> Unit)? = null

    init {
        if (privacyConsented) {
            MapsInitializer.updatePrivacyShow(context, true, true)
            MapsInitializer.updatePrivacyAgree(context, true)
        }
    }

    override fun createMapView(context: Context): View {
        val view = AMapView(context)
        mapView = view
        aMap = view.map.apply {
            uiSettings.isZoomControlsEnabled = false
            uiSettings.isCompassEnabled = false
            setOnMapClickListener { latLng ->
                // Picked point is GCJ-02; convert back before it leaves.
                clickListener?.invoke(
                    Gcj02.gcj02ToWgs84(latLng.latitude, latLng.longitude)
                )
            }
        }
        return view
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        mapView?.onCreate(savedInstanceState)
    }

    override fun onResume() {
        mapView?.onResume()
    }

    override fun onPause() {
        mapView?.onPause()
    }

    override fun onDestroy() {
        mapView?.onDestroy()
        mapView = null
        aMap = null
        routePolylines.clear()
        nodeMarkers.clear()
        echoMarkers.clear()
        userMarker = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        mapView?.onSaveInstanceState(outState)
    }

    override fun moveCamera(centerWgs84: GeoPoint, zoom: Double) {
        aMap?.animateCamera(
            AMapCameraUpdateFactory.newLatLngZoom(
                Gcj02.wgs84ToGcj02(centerWgs84),
                zoom.toFloat(),
            )
        )
    }

    override fun showRouteEdges(linesWgs84: List<List<GeoPoint>>, nodePointsWgs84: List<GeoPoint>) {
        val map = aMap ?: return
        routePolylines.forEach { it.remove() }
        routePolylines.clear()
        for (line in linesWgs84) {
            if (line.size < 2) continue
            map.addPolyline(
                PolylineOptions()
                    .addAll(line.map(Gcj02::wgs84ToGcj02))
                    .width(10f)
                    .color(ROUTE_COLOR)
                    .geodesic(true)
            )?.let { routePolylines += it }
        }
        nodeMarkers.forEach { it.remove() }
        nodeMarkers.clear()
        nodePointsWgs84.forEach { node ->
            map.addMarker(
                MarkerOptions()
                    .position(Gcj02.wgs84ToGcj02(node))
                    .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_ORANGE))
            )?.let { nodeMarkers += it }
        }
    }

    override fun showUserLocation(pointWgs84: GeoPoint?) {
        if (pointWgs84 == null) {
            userMarker?.remove()
            userMarker = null
            return
        }
        val map = aMap ?: return
        val position = Gcj02.wgs84ToGcj02(pointWgs84)
        val marker = userMarker
        if (marker == null) {
            userMarker = map.addMarker(
                MarkerOptions()
                    .position(position)
                    .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_CYAN))
                    .anchor(0.5f, 0.5f)
            )
        } else {
            marker.position = position
        }
    }

    override fun showEchoes(echoPointsWgs84: List<GeoPoint>) {
        val map = aMap ?: return
        echoMarkers.forEach { it.remove() }
        echoMarkers.clear()
        echoPointsWgs84.forEach { point ->
            map.addMarker(
                MarkerOptions()
                    .position(Gcj02.wgs84ToGcj02(point))
                    .icon(
                        BitmapDescriptorFactory.defaultMarker(
                            BitmapDescriptorFactory.HUE_VIOLET
                        )
                    )
                    .anchor(0.5f, 0.5f)
            )?.let { echoMarkers += it }
        }
    }

    override fun setOnMapClickListener(listener: ((GeoPoint) -> Unit)?) {
        clickListener = listener
    }
}

/** Global adapter on MapLibre + OSM. WGS-84 end to end, no offset. */
class MapLibreMapAdapter(
    context: Context,
    private val styleUrl: String,
) : MapAdapter {
    private var mapView: MapLibreMapView? = null
    private var map: MapLibreMap? = null
    private var style: Style? = null
    private var pendingCamera: CameraPosition? = null
    private var pendingRoute: Pair<List<List<GeoPoint>>, List<GeoPoint>>? = null
    private var pendingUser: GeoPoint? = null
    private var pendingEchoes: List<GeoPoint> = emptyList()
    private var clickListener: ((GeoPoint) -> Unit)? = null

    init {
        MapLibre.getInstance(context)
    }

    override fun createMapView(context: Context): View {
        val view = MapLibreMapView(context)
        mapView = view
        view.getMapAsync { mapLibreMap ->
            if (mapView !== view) return@getMapAsync
            map = mapLibreMap
            mapLibreMap.uiSettings.isCompassEnabled = false
            mapLibreMap.addOnMapClickListener { latLng ->
                clickListener?.invoke(GeoPoint(latLng.latitude, latLng.longitude))
                true
            }
            pendingCamera?.let { position ->
                mapLibreMap.moveCamera(MapLibreCameraUpdateFactory.newCameraPosition(position))
                pendingCamera = null
            }
            mapLibreMap.setStyle(Style.Builder().fromUri(styleUrl)) { loadedStyle ->
                if (mapView !== view) return@setStyle
                style = loadedStyle
                loadedStyle.addSource(GeoJsonSource(ROUTE_SOURCE_ID, EMPTY_POINTS_GEOJSON))
                loadedStyle.addSource(GeoJsonSource(NODE_SOURCE_ID, EMPTY_POINTS_GEOJSON))
                loadedStyle.addSource(GeoJsonSource(USER_SOURCE_ID, EMPTY_POINTS_GEOJSON))
                loadedStyle.addSource(GeoJsonSource(ECHO_SOURCE_ID, EMPTY_POINTS_GEOJSON))
                loadedStyle.addLayer(
                    LineLayer(ROUTE_LAYER_ID, ROUTE_SOURCE_ID).withProperties(
                        PropertyFactory.lineColor(ROUTE_COLOR),
                        PropertyFactory.lineWidth(4f),
                    )
                )
                loadedStyle.addLayer(
                    CircleLayer(NODE_LAYER_ID, NODE_SOURCE_ID).withProperties(
                        PropertyFactory.circleColor(ROUTE_COLOR),
                        PropertyFactory.circleRadius(6f),
                        PropertyFactory.circleStrokeColor(Color.WHITE),
                        PropertyFactory.circleStrokeWidth(2f),
                    )
                )
                loadedStyle.addLayer(
                    CircleLayer(USER_LAYER_ID, USER_SOURCE_ID).withProperties(
                        PropertyFactory.circleColor(USER_COLOR),
                        PropertyFactory.circleRadius(7f),
                        PropertyFactory.circleStrokeColor(Color.WHITE),
                        PropertyFactory.circleStrokeWidth(2f),
                    )
                )
                loadedStyle.addLayer(
                    CircleLayer(ECHO_LAYER_ID, ECHO_SOURCE_ID).withProperties(
                        PropertyFactory.circleColor(ECHO_COLOR),
                        PropertyFactory.circleRadius(6f),
                        PropertyFactory.circleStrokeColor(Color.WHITE),
                        PropertyFactory.circleStrokeWidth(2f),
                    )
                )
                pendingRoute?.let { (route, nodes) -> applyRoute(route, nodes) }
                pendingUser?.let { applyUser(it) }
                applyEchoes(pendingEchoes)
            }
        }
        return view
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        mapView?.onCreate(savedInstanceState)
    }

    override fun onResume() {
        mapView?.onResume()
    }

    override fun onPause() {
        mapView?.onPause()
    }

    override fun onStart() {
        mapView?.onStart()
    }

    override fun onStop() {
        mapView?.onStop()
    }

    override fun onDestroy() {
        val view = mapView
        mapView = null
        map = null
        style = null
        pendingCamera = null
        view?.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        mapView?.onSaveInstanceState(outState)
    }

    override fun moveCamera(centerWgs84: GeoPoint, zoom: Double) {
        val position = CameraPosition.Builder()
            .target(MapLibreLatLng(centerWgs84.latWgs84, centerWgs84.lngWgs84))
            .zoom(zoom)
            .build()
        val readyMap = map
        if (readyMap == null) {
            pendingCamera = position
        } else {
            readyMap.animateCamera(MapLibreCameraUpdateFactory.newCameraPosition(position))
        }
    }

    override fun showRouteEdges(linesWgs84: List<List<GeoPoint>>, nodePointsWgs84: List<GeoPoint>) {
        pendingRoute = linesWgs84 to nodePointsWgs84
        if (style != null) applyRoute(linesWgs84, nodePointsWgs84)
    }

    override fun showUserLocation(pointWgs84: GeoPoint?) {
        pendingUser = pointWgs84
        if (style != null) applyUser(pointWgs84)
    }

    override fun showEchoes(echoPointsWgs84: List<GeoPoint>) {
        pendingEchoes = echoPointsWgs84
        if (style != null) applyEchoes(echoPointsWgs84)
    }

    override fun setOnMapClickListener(listener: ((GeoPoint) -> Unit)?) {
        clickListener = listener
    }

    private fun applyEchoes(points: List<GeoPoint>) {
        val loadedStyle = style ?: return
        (loadedStyle.getSource(ECHO_SOURCE_ID) as? GeoJsonSource)
            ?.setGeoJson(pointsGeoJson(points))
    }

    private fun applyRoute(route: List<List<GeoPoint>>, nodes: List<GeoPoint>) {
        val loadedStyle = style ?: return
        (loadedStyle.getSource(ROUTE_SOURCE_ID) as? GeoJsonSource)
            ?.setGeoJson(lineGeoJson(route))
        (loadedStyle.getSource(NODE_SOURCE_ID) as? GeoJsonSource)
            ?.setGeoJson(pointsGeoJson(nodes))
    }

    private fun applyUser(point: GeoPoint?) {
        val loadedStyle = style ?: return
        (loadedStyle.getSource(USER_SOURCE_ID) as? GeoJsonSource)
            ?.setGeoJson(pointsGeoJson(listOfNotNull(point)))
    }

    // GeoJSON coordinate order is [lng, lat] per RFC 7946; this is the
    // one place that order appears, built from explicitly named fields.
    private fun lineGeoJson(lines: List<List<GeoPoint>>): String {
        val features = lines.filter { it.size >= 2 }.joinToString(",") { line ->
            val coords = line.joinToString(",") { "[${it.lngWgs84},${it.latWgs84}]" }
            """{"type":"Feature","geometry":{"type":"LineString","coordinates":[$coords]},"properties":{}}"""
        }
        return """{"type":"FeatureCollection","features":[$features]}"""
    }

    private fun pointsGeoJson(points: List<GeoPoint>): String {
        val features = points.joinToString(",") {
            """{"type":"Feature","geometry":{"type":"Point","coordinates":[${it.lngWgs84},${it.latWgs84}]},"properties":{}}"""
        }
        return """{"type":"FeatureCollection","features":[$features]}"""
    }

    private companion object {
        const val ROUTE_SOURCE_ID = "chartune-route-source"
        const val NODE_SOURCE_ID = "chartune-node-source"
        const val USER_SOURCE_ID = "chartune-user-source"
        const val ROUTE_LAYER_ID = "chartune-route-layer"
        const val NODE_LAYER_ID = "chartune-node-layer"
        const val USER_LAYER_ID = "chartune-user-layer"
        const val ECHO_SOURCE_ID = "chartune-echo-source"
        const val ECHO_LAYER_ID = "chartune-echo-layer"
        const val EMPTY_POINTS_GEOJSON =
            """{"type":"FeatureCollection","features":[]}"""
    }
}
