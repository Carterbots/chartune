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
    /// Dark glowing-route map for a scene.
    func mapView(nodes: [SceneNode],
                 userCoordinate: GeoCoordinate?,
                 peerCoordinate: GeoCoordinate?) -> AnyView
    /// Same map with Echo markers (violet) at their WGS-84 spots;
    /// display conversion stays inside the adapter.
    func mapView(nodes: [SceneNode],
                 echoes: [EchoItem],
                 userCoordinate: GeoCoordinate?,
                 peerCoordinate: GeoCoordinate?) -> AnyView
}

extension MapAdapter {
    func mapView(nodes: [SceneNode],
                 echoes: [EchoItem],
                 userCoordinate: GeoCoordinate?,
                 peerCoordinate: GeoCoordinate?) -> AnyView {
        mapView(nodes: nodes, userCoordinate: userCoordinate,
                peerCoordinate: peerCoordinate)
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
                 userCoordinate: GeoCoordinate?,
                 peerCoordinate: GeoCoordinate?) -> AnyView {
        mapView(nodes: nodes, echoes: [],
                userCoordinate: userCoordinate,
                peerCoordinate: peerCoordinate)
    }

    func mapView(nodes: [SceneNode],
                 echoes: [EchoItem],
                 userCoordinate: GeoCoordinate?,
                 peerCoordinate: GeoCoordinate?) -> AnyView {
        AnyView(MapKitRouteView(
            adapter: self,
            nodes: nodes,
            echoes: echoes,
            userCoordinate: userCoordinate,
            peerCoordinate: peerCoordinate))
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
        if displayPoints.count >= 2 {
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
                 userCoordinate: GeoCoordinate?,
                 peerCoordinate: GeoCoordinate?) -> AnyView {
        mapView(nodes: nodes, echoes: [],
                userCoordinate: userCoordinate,
                peerCoordinate: peerCoordinate)
    }

    func mapView(nodes: [SceneNode],
                 echoes: [EchoItem],
                 userCoordinate: GeoCoordinate?,
                 peerCoordinate: GeoCoordinate?) -> AnyView {
        AnyView(ProjectedRouteView(nodes: nodes,
                                   echoes: echoes,
                                   userCoordinate: userCoordinate,
                                   peerCoordinate: peerCoordinate))
    }
}

/// Equirectangular projection of the route onto a dark canvas with a
/// contour-like grid, amber route line and aurora position markers.
private struct ProjectedRouteView: View {
    let nodes: [SceneNode]
    let echoes: [EchoItem]
    let userCoordinate: GeoCoordinate?
    let peerCoordinate: GeoCoordinate?

    var body: some View {
        Canvas { context, size in
            context.fill(Path(CGRect(origin: .zero, size: size)),
                         with: .color(Color(red: 0.043, green: 0.051,
                                            blue: 0.071)))
            drawGrid(context: context, size: size)
            let points = projectedPoints(size: size)
            if points.count >= 2 {
                var route = Path()
                route.move(to: points[0])
                for point in points.dropFirst() { route.addLine(to: point) }
                context.stroke(
                    route,
                    with: .color(Color(red: 0.961, green: 0.725,
                                       blue: 0.443).opacity(0.35)),
                    style: StrokeStyle(lineWidth: 9, lineCap: .round,
                                       lineJoin: .round))
                context.stroke(
                    route,
                    with: .color(Color(red: 0.961, green: 0.725, blue: 0.443)),
                    style: StrokeStyle(lineWidth: 3.5, lineCap: .round,
                                       lineJoin: .round))
            }
            for point in points {
                let rect = CGRect(x: point.x - 5, y: point.y - 5,
                                  width: 10, height: 10)
                context.fill(Path(ellipseIn: rect), with: .color(.dawnAmber))
            }
            for echo in echoes {
                guard let point = project(echo.coordinate, size: size)
                else { continue }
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
            if let user = project(userCoordinate, size: size) {
                let rect = CGRect(x: user.x - 7, y: user.y - 7,
                                  width: 14, height: 14)
                let marker = Path(ellipseIn: rect)
                context.fill(marker, with: .color(.auroraTeal))
                context.stroke(marker, with: .color(.textPrimary), lineWidth: 2)
            }
            if let peer = project(peerCoordinate, size: size) {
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

    private var allCoordinates: [GeoCoordinate] {
        var coordinates = nodes.map(\.coordinate)
        coordinates += echoes.compactMap(\.coordinate)
        if let userCoordinate { coordinates.append(userCoordinate) }
        if let peerCoordinate { coordinates.append(peerCoordinate) }
        return coordinates
    }

    private func project(_ coordinate: GeoCoordinate?,
                         size: CGSize) -> CGPoint? {
        guard let coordinate else { return nil }
        let coordinates = allCoordinates
        guard let minLat = coordinates.map(\.lat).min(),
              let maxLat = coordinates.map(\.lat).max(),
              let minLng = coordinates.map(\.lng).min(),
              let maxLng = coordinates.map(\.lng).max()
        else { return nil }
        let padding: CGFloat = 28
        let latSpan = max(maxLat - minLat, 0.001)
        let lngSpan = max(maxLng - minLng, 0.001)
        let x = padding + CGFloat((coordinate.lng - minLng) / lngSpan)
            * (size.width - padding * 2)
        let y = size.height - padding
            - CGFloat((coordinate.lat - minLat) / latSpan)
            * (size.height - padding * 2)
        return CGPoint(x: x, y: y)
    }

    private func projectedPoints(size: CGSize) -> [CGPoint] {
        nodes.compactMap { project($0.coordinate, size: size) }
    }
}
