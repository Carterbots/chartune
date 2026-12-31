import Foundation

/// Nil in the scene index means the package's route has not been read yet.
/// A checked but unavailable route is distinct from an old index.
enum OfflineRoutePreview: Codable, Equatable, Sendable {
    enum Unavailable: String, Codable, Sendable {
        case noEdges, invalidGraph, tooLarge, needsPlacement
    }

    case available(OfflineRoute)
    case unavailable(Unavailable)
}

/// One WGS-84 polyline per declared edge. No ordering or connectivity is
/// inferred between edges, and no position fix is part of this cache.
struct OfflineRoute: Codable, Equatable, Sendable {
    private static let maxNodes = 2_048
    private static let maxEdges = 1_024
    private static let maxPoints = 8_192

    struct Line: Codable, Equatable, Sendable {
        let points: [GeoCoordinate]
        let isChord: Bool

        init(points: [GeoCoordinate], isChord: Bool = false) {
            self.points = points
            self.isChord = isChord
        }

        private enum CodingKeys: String, CodingKey { case points, isChord }

        init(from decoder: Decoder) throws {
            let fields = try decoder.container(keyedBy: CodingKeys.self)
            isChord = try fields.decode(Bool.self, forKey: .isChord)
            var source = try fields.nestedUnkeyedContainer(forKey: .points)
            var points: [GeoCoordinate] = []
            while !source.isAtEnd {
                guard points.count < OfflineRoute.maxPoints else { throw ReadError.tooLarge }
                let point = try source.decode(GeoCoordinate.self)
                guard point.isValidWGS84 else { throw ReadError.invalidGraph }
                points.append(point)
            }
            guard points.count >= 2, !isChord || points.count == 2 else { throw ReadError.invalidGraph }
            self.points = points
        }
    }

    let lines: [Line]

    private enum ReadError: Error { case invalidGraph, tooLarge }
    private enum CodingKeys: String, CodingKey { case lines }
    private enum EdgeKeys: String, CodingKey { case from, to, polyline }

    private init(lines: [Line]) { self.lines = lines }

    init(from decoder: Decoder) throws {
        let fields = try decoder.container(keyedBy: CodingKeys.self)
        var source = try fields.nestedUnkeyedContainer(forKey: .lines)
        var lines: [Line] = []
        var pointBudget = Self.maxPoints
        while !source.isAtEnd {
            guard lines.count < Self.maxEdges else { throw ReadError.tooLarge }
            let line = try source.decode(Line.self)
            try Self.consume(line.points.count, from: &pointBudget)
            lines.append(line)
        }
        guard Self.hasVisibleSegment(lines) else { throw ReadError.invalidGraph }
        self.lines = lines
    }

    /// Only call with nodes and edges from the same score. Bounds apply to both
    /// source shapes and stored vertices; never silently truncate a graph.
    static func read(nodes: [SceneNode], edges decoder: Decoder?) -> OfflineRoutePreview {
        guard let decoder else { return .unavailable(.noEdges) }
        do {
            var edges = try decoder.unkeyedContainer()
            guard !edges.isAtEnd else { return .unavailable(.noEdges) }
            guard nodes.count <= maxNodes, (edges.count ?? 0) <= maxEdges else {
                throw ReadError.tooLarge
            }
            var byID: [String: GeoCoordinate] = [:]
            for node in nodes {
                guard !node.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, node.coordinate.isValidWGS84,
                      byID.updateValue(node.coordinate, forKey: node.id) == nil else {
                    throw ReadError.invalidGraph
                }
            }
            var lines: [Line] = []
            var shapeBudget = maxPoints
            var pointBudget = maxPoints
            while !edges.isAtEnd {
                guard lines.count < maxEdges else { throw ReadError.tooLarge }
                let fields = try edges.nestedContainer(keyedBy: EdgeKeys.self)
                let from = try fields.decode(String.self, forKey: .from)
                let to = try fields.decode(String.self, forKey: .to)
                guard let first = byID[from], let last = byID[to] else { throw ReadError.invalidGraph }
                let line = try buildLine(first: first, last: last, fields: fields, budget: &shapeBudget)
                try consume(line.points.count, from: &pointBudget)
                lines.append(line)
            }
            guard hasVisibleSegment(lines) else { return .unavailable(.noEdges) }
            return .available(OfflineRoute(lines: lines))
        } catch ReadError.tooLarge {
            return .unavailable(.tooLarge)
        } catch {
            return .unavailable(.invalidGraph)
        }
    }

    private static func hasVisibleSegment(_ lines: [Line]) -> Bool {
        lines.contains { line in
            guard let first = line.points.first else { return false }
            return line.points.dropFirst().contains { first.distanceMeters(to: $0) > 0.01 }
        }
    }

    private static func consume(_ count: Int, from budget: inout Int) throws {
        guard count <= budget else { throw ReadError.tooLarge }
        budget -= count
    }

    // Match route_geometry.h: E5 must already run from -> to; snap its ends
    // within 25 m. Explicit arrays can start/end anywhere (including interior).
    private static func buildLine(first: GeoCoordinate, last: GeoCoordinate,
                                  fields: KeyedDecodingContainer<EdgeKeys>,
                                  budget: inout Int) throws -> Line {
        let chord = Line(points: [first, last], isChord: true)
        if let encoded = try? fields.decode(String.self, forKey: .polyline) {
            guard var points = try decodeE5(encoded, budget: &budget), points.count >= 2,
                  first.distanceMeters(to: points[0]) <= 25,
                  last.distanceMeters(to: points[points.count - 1]) <= 25 else { return chord }
            points[0] = first
            points[points.count - 1] = last
            return Line(points: points)
        }
        guard var source = try? fields.nestedUnkeyedContainer(forKey: .polyline) else { return chord }
        var points = [first]
        while !source.isAtEnd {
            try consume(1, from: &budget)
            let item = try source.superDecoder()
            // Accept [lat, lng, ...] or {lat, lng}; skip invalid points.
            let point: GeoCoordinate?
            if var pair = try? item.unkeyedContainer(),
               let lat = try? pair.decode(Double.self), let lng = try? pair.decode(Double.self) {
                point = GeoCoordinate(lat: lat, lng: lng)
            } else {
                point = try? GeoCoordinate(from: item)
            }
            if let point, point.isValidWGS84, points[points.count - 1].distanceMeters(to: point) > 0.01 {
                points.append(point)
            }
        }
        guard points.count > 1 else { return chord }
        points.append(last)
        return Line(points: points)
    }

    private static func decodeE5(_ text: String, budget: inout Int) throws -> [GeoCoordinate]? {
        guard text.utf8.count <= budget * 14 else { throw ReadError.tooLarge }
        var bytes = text.utf8.makeIterator()
        func delta(startingWith first: UInt8) -> Int64? {
            var byte = first
            var bits: Int64 = 0
            for shift in stride(from: 0, through: 30, by: 5) {
                guard (63...126).contains(byte) else { return nil }
                let value = Int64(byte - 63)
                bits |= (value & 31) << shift
                if value < 32 {
                    return bits & 1 == 0 ? bits >> 1 : -(bits >> 1) - 1
                }
                guard shift < 30, let next = bytes.next() else { return nil }
                byte = next
            }
            return nil
        }
        var lat: Int64 = 0
        var lng: Int64 = 0
        var points: [GeoCoordinate] = []
        while let first = bytes.next() {
            try consume(1, from: &budget)
            guard let dLat = delta(startingWith: first), let next = bytes.next(),
                  let dLng = delta(startingWith: next) else { return nil }
            lat += dLat
            lng += dLng
            let point = GeoCoordinate(lat: Double(lat) / 100_000, lng: Double(lng) / 100_000)
            guard point.isValidWGS84 else { return nil }
            points.append(point)
        }
        return points
    }
}
