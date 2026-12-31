import CoreLocation
import MapKit
import SwiftUI

// MARK: - MapAdapter contract
//
// Business code only ever sees WGS-84 coordinates and this protocol;
// concrete map SDK types stay inside the adapters (SPEC section 2).
// Mainland China renders through Apple MapKit, whose tiles are
// GCJ-02-shifted, so AppleMapAdapter converts WGS-84 -> GCJ-02 for
// display and GCJ-02 -> WGS-84 for picked points, entirely inside
// this file. A GCJ-02 coordinate is never uploaded to the server and
// never passed to libctune (SPEC iron rule 4.1). Overseas rendering
// targets MapLibre + OSM, which is natively WGS-84.

protocol MapAdapter: AnyObject {
    /// Convert a WGS-84 coordinate into the map's display space.
    func displayCoordinate(forWGS84 coordinate: GeoCoordinate) -> GeoCoordinate
    /// Convert a coordinate picked on the map back to WGS-84.
    func wgs84Coordinate(fromDisplay coordinate: GeoCoordinate) -> GeoCoordinate
    /// Map with WGS-84 pins and Echo markers. Only ordered authoring
    /// traces may ask to connect the pins directly.
    func mapView(nodes: [SceneNode],
                 echoes: [EchoItem],
                 userCoordinate: GeoCoordinate?,
                 peerCoordinate: GeoCoordinate?,
                 connectsNodes: Bool) -> AnyView
}

extension MapAdapter {
    func mapView(nodes: [SceneNode],
                 echoes: [EchoItem] = [],
                 userCoordinate: GeoCoordinate?,
                 peerCoordinate: GeoCoordinate?) -> AnyView {
        mapView(nodes: nodes, echoes: echoes, userCoordinate: userCoordinate,
                peerCoordinate: peerCoordinate, connectsNodes: false)
    }

    /// This mode never instantiates a tile renderer or applies a GCJ-02 shift.
    func offlineRouteView(route: OfflineRoute, userCoordinate: GeoCoordinate?) -> AnyView {
        let endpoints = route.lines.flatMap { [$0.points.first, $0.points.last].compactMap { $0 } }
        return AnyView(ProjectedRouteView(
            lines: route.lines, pins: Array(Set(endpoints)), echoes: [], userCoordinate: userCoordinate,
            peerCoordinate: nil, fitsMarkers: false))
    }
}

enum MapAdapterFactory {
    /// Apple Maps directions accept a WGS-84 destination. This is a handoff,
    /// not the coordinate passed to the in-app GCJ-02 tile overlay.
    static func walkingDirectionsURL(to destination: GeoCoordinate) -> URL? {
        var components = URLComponents()
        components.scheme = "https"
        components.host = "maps.apple.com"
        components.path = "/"
        components.queryItems = [
            URLQueryItem(name: "daddr", value: "\(destination.lat),\(destination.lng)"),
            URLQueryItem(name: "dirflg", value: "w"),
        ]
        return components.url
    }

    /// China-bounds scenes get the MapKit/GCJ-02 adapter; everywhere
    /// else gets the WGS-84 MapLibre/OSM adapter.
    static func make(for coordinate: GeoCoordinate?) -> any MapAdapter {
        if let coordinate, !GCJ02Converter.isOutsideChina(coordinate) {
            return AppleMapAdapter()
        }
        return MapLibreMapAdapter()
    }
}

// MARK: - GCJ-02 conversion (complete standard algorithm)

enum GCJ02Converter {
    private static let a = 6_378_245.0 // Krasovsky 1940 semi-major axis
    private static let ee = 0.00669342162296594323 // first eccentricity squared

    static func isOutsideChina(_ coordinate: GeoCoordinate) -> Bool {
        coordinate.lng < 72.004 || coordinate.lng > 137.8347
            || coordinate.lat < 0.8293 || coordinate.lat > 55.8271
    }

    static func wgs84ToGcj02(_ coordinate: GeoCoordinate) -> GeoCoordinate {
        if isOutsideChina(coordinate) { return coordinate }
        var dLat = transformLat(x: coordinate.lng - 105.0,
                                y: coordinate.lat - 35.0)
        var dLng = transformLng(x: coordinate.lng - 105.0,
                                y: coordinate.lat - 35.0)
        let radLat = coordinate.lat / 180.0 * Double.pi
        var magic = sin(radLat)
        magic = 1 - ee * magic * magic
        let sqrtMagic = sqrt(magic)
        dLat = (dLat * 180.0) / ((a * (1 - ee)) / (magic * sqrtMagic) * Double.pi)
        dLng = (dLng * 180.0) / (a / sqrtMagic * cos(radLat) * Double.pi)
        return GeoCoordinate(lat: coordinate.lat + dLat,
                             lng: coordinate.lng + dLng)
    }

    /// Iterative inverse: refine a WGS-84 guess until its GCJ-02 image
    /// matches the input to sub-millimeter precision.
    static func gcj02ToWgs84(_ coordinate: GeoCoordinate) -> GeoCoordinate {
        if isOutsideChina(coordinate) { return coordinate }
        var guess = coordinate
        for _ in 0..<10 {
            let projected = wgs84ToGcj02(guess)
            let dLat = coordinate.lat - projected.lat
            let dLng = coordinate.lng - projected.lng
            guess.lat += dLat
            guess.lng += dLng
            if abs(dLat) < 1e-9, abs(dLng) < 1e-9 { break }
        }
        return guess
    }

    private static func transformLat(x: Double, y: Double) -> Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y
            + 0.2 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * Double.pi)
            + 20.0 * sin(2.0 * x * Double.pi)) * 2.0 / 3.0
        ret += (20.0 * sin(y * Double.pi)
            + 40.0 * sin(y / 3.0 * Double.pi)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * Double.pi)
            + 320.0 * sin(y * Double.pi / 30.0)) * 2.0 / 3.0
        return ret
    }

    private static func transformLng(x: Double, y: Double) -> Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y
            + 0.1 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * Double.pi)
            + 20.0 * sin(2.0 * x * Double.pi)) * 2.0 / 3.0
        ret += (20.0 * sin(x * Double.pi)
            + 40.0 * sin(x / 3.0 * Double.pi)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * Double.pi)
            + 300.0 * sin(x / 30.0 * Double.pi)) * 2.0 / 3.0
        return ret
    }
}

// MARK: - Apple MapKit adapter (mainland China, GCJ-02 display)

final class AppleMapAdapter: MapAdapter {
    func displayCoordinate(forWGS84 coordinate: GeoCoordinate) -> GeoCoordinate {
        GCJ02Converter.wgs84ToGcj02(coordinate)
    }

    func wgs84Coordinate(fromDisplay coordinate: GeoCoordinate) -> GeoCoordinate {
        GCJ02Converter.gcj02ToWgs84(coordinate)
    }

    func mapView(nodes: [SceneNode],
                 echoes: [EchoItem],
                 userCoordinate: GeoCoordinate?,
                 peerCoordinate: GeoCoordinate?,
                 connectsNodes: Bool) -> AnyView {
        AnyView(MapKitRouteView(
            adapter: self,
            nodes: nodes,
            echoes: echoes,
            userCoordinate: userCoordinate,
            peerCoordinate: peerCoordinate,
            connectsNodes: connectsNodes))
    }
}

/// UIKit appears only inside this map encapsulation, as SPEC allows.
private struct MapKitRouteView: UIViewRepresentable {
    private final class RouteAnnotation: MKPointAnnotation {
        enum Kind {
            case node, echo, user, peer

            var tint: Color {
                switch self {
                case .node: return .dawnAmber
                case .echo: return .echoViolet
                case .user, .peer: return .auroraTeal
                }
            }
        }

        let kind: Kind

        init(kind: Kind) {
            self.kind = kind
            super.init()
        }
    }

    let adapter: AppleMapAdapter
    let nodes: [SceneNode]
    let echoes: [EchoItem]
    let userCoordinate: GeoCoordinate?
    let peerCoordinate: GeoCoordinate?
    let connectsNodes: Bool

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> MKMapView {
        let mapView = MKMapView()
        mapView.delegate = context.coordinator
        mapView.mapType = .standard
        mapView.overrideUserInterfaceStyle = .dark
        mapView.showsCompass = false
        mapView.showsScale = false
        return mapView
    }

    func updateUIView(_ mapView: MKMapView, context: Context) {
        mapView.removeAnnotations(mapView.annotations)
        mapView.removeOverlays(mapView.overlays)

        var displayPoints: [CLLocationCoordinate2D] = []
        for node in nodes {
            let display = adapter.displayCoordinate(forWGS84: node.coordinate)
            let point = CLLocationCoordinate2D(latitude: display.lat,
                                               longitude: display.lng)
            displayPoints.append(point)
            let annotation = RouteAnnotation(kind: .node)
            annotation.coordinate = point
            annotation.title = node.name
            mapView.addAnnotation(annotation)
        }
        if connectsNodes, displayPoints.count >= 2 {
            let polyline = MKPolyline(coordinates: displayPoints,
                                      count: displayPoints.count)
            mapView.addOverlay(polyline, level: .aboveRoads)
        }
        for echo in echoes {
            guard let coordinate = echo.coordinate else { continue }
            let display = adapter.displayCoordinate(forWGS84: coordinate)
            let annotation = RouteAnnotation(kind: .echo)
            annotation.coordinate = CLLocationCoordinate2D(
                latitude: display.lat, longitude: display.lng)
            annotation.title = echo.featured ? "精选回声" : "回声"
            annotation.subtitle = echo.transcript
            mapView.addAnnotation(annotation)
        }
        if let userCoordinate {
            let display = adapter.displayCoordinate(forWGS84: userCoordinate)
            let annotation = RouteAnnotation(kind: .user)
            annotation.coordinate = CLLocationCoordinate2D(
                latitude: display.lat, longitude: display.lng)
            annotation.title = "你"
            mapView.addAnnotation(annotation)
        }
        if let peerCoordinate {
            let display = adapter.displayCoordinate(forWGS84: peerCoordinate)
            let annotation = RouteAnnotation(kind: .peer)
            annotation.coordinate = CLLocationCoordinate2D(
                latitude: display.lat, longitude: display.lng)
            annotation.title = "同伴"
            mapView.addAnnotation(annotation)
        }
        if let first = displayPoints.first {
            let span = MKCoordinateSpan(latitudeDelta: 0.012,
                                        longitudeDelta: 0.012)
            let center = displayPoints.reduce(
                CLLocationCoordinate2D(latitude: 0, longitude: 0)
            ) { partial, point in
                CLLocationCoordinate2D(
                    latitude: partial.latitude + point.latitude
                        / Double(displayPoints.count),
                    longitude: partial.longitude + point.longitude
                        / Double(displayPoints.count))
            }
            mapView.setRegion(
                MKCoordinateRegion(center: displayPoints.count > 1 ? center : first,
                                   span: span),
                animated: false)
        }
    }

    final class Coordinator: NSObject, MKMapViewDelegate {
        func mapView(_ mapView: MKMapView,
                     rendererFor overlay: MKOverlay) -> MKOverlayRenderer {
            guard let polyline = overlay as? MKPolyline else {
                return MKOverlayRenderer(overlay: overlay)
            }
            let renderer = MKPolylineRenderer(polyline: polyline)
            // 晨曦琥珀 glowing route (docs/architecture.md §5.1).
            renderer.strokeColor = UIColor(red: 0.961, green: 0.725,
                                           blue: 0.443, alpha: 1.0)
            renderer.lineWidth = 4
            renderer.lineCap = .round
            renderer.lineJoin = .round
            return renderer
        }

        func mapView(_ mapView: MKMapView,
                     viewFor annotation: MKAnnotation) -> MKAnnotationView? {
            if annotation is MKUserLocation { return nil }
            let identifier = "chartune-node"
            let view = mapView.dequeueReusableAnnotationView(
                withIdentifier: identifier) as? MKMarkerAnnotationView
                ?? MKMarkerAnnotationView(annotation: annotation,
                                          reuseIdentifier: identifier)
            view.annotation = annotation
            let tint = (annotation as? RouteAnnotation)?.kind.tint ?? .dawnAmber
            view.markerTintColor = UIColor(tint)
            view.glyphImage = nil
            view.displayPriority = .required
            return view
        }
    }
}

// MARK: - MapLibre / OSM adapter (overseas, native WGS-84)
//
// OSM data is WGS-84, so display conversion is the identity. The
// route is rendered with the same dark glowing-trail style as the
// MapKit adapter through a projected canvas; linking the MapLibre
// Native SDK replaces only this renderer, behind the same protocol,
// without touching business code or coordinate semantics.

final class MapLibreMapAdapter: MapAdapter {
    func displayCoordinate(forWGS84 coordinate: GeoCoordinate) -> GeoCoordinate {
        coordinate
    }

    func wgs84Coordinate(fromDisplay coordinate: GeoCoordinate) -> GeoCoordinate {
        coordinate
    }

    func mapView(nodes: [SceneNode],
                 echoes: [EchoItem],
                 userCoordinate: GeoCoordinate?,
                 peerCoordinate: GeoCoordinate?,
                 connectsNodes: Bool) -> AnyView {
        let pins = nodes.map(\.coordinate).filter(\.isValidWGS84)
        let lines: [OfflineRoute.Line] = connectsNodes && pins.count >= 2 ? [.init(points: pins)] : []
        return AnyView(ProjectedRouteView(lines: lines, pins: pins, echoes: echoes,
                                          userCoordinate: userCoordinate, peerCoordinate: peerCoordinate,
                                          fitsMarkers: true))
    }
}

/// WGS-84 route or pins on a dark, tile-free canvas.
private struct ProjectedRouteView: View {
    let lines: [OfflineRoute.Line]
    let pins: [GeoCoordinate]
    let echoes: [EchoItem]
    let userCoordinate: GeoCoordinate?
    let peerCoordinate: GeoCoordinate?
    let fitsMarkers: Bool

    var body: some View {
        Canvas { context, size in
            context.fill(Path(CGRect(origin: .zero, size: size)), with: .color(.abyssBlack))
            drawGrid(context: context, size: size)
            let markers = echoes.compactMap(\.coordinate) + [userCoordinate, peerCoordinate].compactMap { $0 }
            let fittingPins = fitsMarkers ? pins + markers : pins
            guard let projection = RouteProjection(lines: lines, pins: fittingPins, size: size) else { return }
            var shaped = Path()
            var chords = Path()
            for line in lines {
                if line.isChord {
                    projection.append(line.points, to: &chords)
                } else {
                    projection.append(line.points, to: &shaped)
                }
            }
            context.stroke(chords, with: .color(.dawnAmber.opacity(0.8)),
                           style: StrokeStyle(lineWidth: 2, lineCap: .round, dash: [4, 5]))
            context.stroke(shaped, with: .color(.dawnAmber.opacity(0.35)),
                           style: StrokeStyle(lineWidth: 9, lineCap: .round, lineJoin: .round))
            context.stroke(shaped, with: .color(.dawnAmber),
                           style: StrokeStyle(lineWidth: 3.5, lineCap: .round, lineJoin: .round))
            for point in pins.compactMap({ projection.visiblePoint($0) }) {
                let rect = CGRect(x: point.x - 5, y: point.y - 5,
                                  width: 10, height: 10)
                context.fill(Path(ellipseIn: rect), with: .color(.dawnAmber))
            }
            for echo in echoes {
                guard let point = projection.visiblePoint(echo.coordinate) else { continue }
                // 回声紫 #B39DDB ring with a bright core.
                let ring = CGRect(x: point.x - 8, y: point.y - 8,
                                  width: 16, height: 16)
                context.stroke(
                    Path(ellipseIn: ring),
                    with: .color(Color(red: 0.702, green: 0.616,
                                       blue: 0.859).opacity(0.8)),
                    lineWidth: 2)
                let core = CGRect(x: point.x - 3, y: point.y - 3,
                                  width: 6, height: 6)
                context.fill(
                    Path(ellipseIn: core),
                    with: .color(Color(red: 0.702, green: 0.616,
                                       blue: 0.859)))
            }
            if let user = projection.visiblePoint(userCoordinate) {
                let rect = CGRect(x: user.x - 7, y: user.y - 7,
                                  width: 14, height: 14)
                let marker = Path(ellipseIn: rect)
                context.fill(marker, with: .color(.auroraTeal))
                context.stroke(marker, with: .color(.textPrimary), lineWidth: 2)
            } else if !fitsMarkers, userCoordinate != nil {
                context.draw(Text("当前位置在图外").font(.caption).foregroundColor(.auroraTeal),
                             at: CGPoint(x: size.width / 2, y: size.height - 14))
            }
            if let peer = projection.visiblePoint(peerCoordinate) {
                let rect = CGRect(x: peer.x - 7, y: peer.y - 7,
                                  width: 14, height: 14)
                context.fill(Path(ellipseIn: rect), with: .color(.auroraTeal))
            }
        }
    }

    private func drawGrid(context: GraphicsContext, size: CGSize) {
        let gridColor = Color(red: 0.137, green: 0.165, blue: 0.220)
        var path = Path()
        let step: CGFloat = 36
        var x: CGFloat = 0
        while x <= size.width {
            path.move(to: CGPoint(x: x, y: 0))
            path.addLine(to: CGPoint(x: x, y: size.height))
            x += step
        }
        var y: CGFloat = 0
        while y <= size.height {
            path.move(to: CGPoint(x: 0, y: y))
            path.addLine(to: CGPoint(x: size.width, y: y))
            y += step
        }
        context.stroke(path, with: .color(gridColor), lineWidth: 0.6)
    }
}

/// Fit once per drawing, not once per vertex. Put the longitude seam in
/// the largest gap between samples so local date-line routes stay small.
private struct RouteProjection {
    let size: CGSize
    let seam: Double
    let centerLng: Double
    let centerLat: Double
    let latitudeScale: Double
    let pointsPerDegree: CGFloat

    init?(lines: [OfflineRoute.Line], pins: [GeoCoordinate], size: CGSize) {
        let points = lines.flatMap(\.points) + pins.filter(\.isValidWGS84)
        guard let minLat = points.map(\.lat).min(), let maxLat = points.map(\.lat).max(),
              let minLng = points.map(\.lng).min(), let maxLng = points.map(\.lng).max() else { return nil }
        let seam: Double
        if maxLng - minLng < 180 {
            seam = (minLng + maxLng) / 2 - 180
        } else {
            let sorted = points.map(\.lng).sorted()
            var gapStart = maxLng
            var gap = minLng + 360 - maxLng
            for (a, b) in zip(sorted, sorted.dropFirst()) where b - a > gap {
                gap = b - a
                gapStart = a
            }
            seam = gapStart + gap / 2
        }
        let longitude = points.map { Self.wrap($0.lng - seam) }
        guard var west = longitude.min(), var east = longitude.max() else { return nil }
        // If a line crosses even the best seam (e.g. a world-spanning ring),
        // keep both sides of the wrap in frame rather than draw a long chord.
        if lines.contains(where: { line in
            zip(line.points, line.points.dropFirst()).contains { pair in
                abs(Self.wrap(pair.0.lng - seam) - Self.wrap(pair.1.lng - seam)) > 180
            }
        }) {
            west = 0
            east = 360
        }
        let latitude = (minLat + maxLat) / 2
        let longitudeScale = max(0.01, cos(latitude * .pi / 180))
        self.size = size
        self.seam = seam
        centerLng = (west + east) / 2
        centerLat = latitude
        latitudeScale = longitudeScale
        pointsPerDegree = min(max(1, size.width - 56) / CGFloat(max(0.001, (east - west) * longitudeScale)),
                              max(1, size.height - 56) / CGFloat(max(0.001, maxLat - minLat)))
    }

    func visiblePoint(_ coordinate: GeoCoordinate?) -> CGPoint? {
        guard let coordinate, coordinate.isValidWGS84 else { return nil }
        // Use the nearest copy to center, so fixes close to a seam aren't lost.
        let lng = centerLng + Self.wrap(coordinate.lng - seam - centerLng + 180) - 180
        let point = project(lng: lng, lat: coordinate.lat)
        let bounds = CGRect(origin: .zero, size: size).insetBy(dx: 8, dy: 8)
        return bounds.contains(point) ? point : nil
    }

    func append(_ points: [GeoCoordinate], to path: inout Path) {
        guard let first = points.first else { return }
        var a = Self.wrap(first.lng - seam)
        var lat = first.lat
        path.move(to: project(lng: a, lat: lat))
        for point in points.dropFirst() {
            let b = Self.wrap(point.lng - seam)
            if abs(b - a) > 180 {
                let eastbound = b < a
                let boundary = eastbound ? 360.0 : 0.0
                let shiftedB = b + (eastbound ? 360 : -360)
                let crossingLat = lat + (point.lat - lat) * (boundary - a) / (shiftedB - a)
                path.addLine(to: project(lng: boundary, lat: crossingLat))
                path.move(to: project(lng: 360 - boundary, lat: crossingLat))
            }
            path.addLine(to: project(lng: b, lat: point.lat))
            a = b
            lat = point.lat
        }
    }

    private func project(lng: Double, lat: Double) -> CGPoint {
        CGPoint(x: size.width / 2 + CGFloat((lng - centerLng) * latitudeScale) * pointsPerDegree,
                y: size.height / 2 - CGFloat(lat - centerLat) * pointsPerDegree)
    }

    private static func wrap(_ lng: Double) -> Double {
        let remainder = lng.truncatingRemainder(dividingBy: 360)
        let normalized = remainder < 0 ? remainder + 360 : remainder
        return normalized == 360 ? 0 : normalized
    }
}
