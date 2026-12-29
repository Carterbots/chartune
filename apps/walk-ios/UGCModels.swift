import Foundation

// MARK: - Light UGC「把这条路写成歌」models
//
// docs/architecture.md §4.3: zero-threshold creation in four steps -- pick a
// template style, walk the route, drop marks along the way, and
// the app arranges a .ctune score draft. Templates reference stem
// files from the template asset pack in
// Documents/ctune/templates/<template id>/; the generated
// score.json follows the exact schema libctune parses
// (core/libctune/src/scheduler/scene.cpp): meta / route_graph /
// music_graph / triggers / echo_slots, WGS-84 lat/lng, meters.

struct SongTemplate: Identifiable, Equatable {
    var id: String
    var name: String
    var mood: String
    var bpm: Double
    var key: String
    var timeSignature: [Int]
    /// Stem file names inside the template asset directory.
    var introStems: [String]
    var mainPool: [String]
    var finaleStems: [String]
    var echoDSPPreset: String

    var assetDirectoryName: String { id }

    static let catalogue: [SongTemplate] = [
        SongTemplate(
            id: "tpl_morning_folk", name: "晨光民谣",
            mood: "木吉他与口琴 · 适合清晨的公园与河边",
            bpm: 92, key: "G_major", timeSignature: [4, 4],
            introStems: ["folk_guitar_intro.ogg"],
            mainPool: ["folk_guitar_a.ogg", "folk_guitar_b.ogg",
                       "folk_harmonica_a.ogg"],
            finaleStems: ["folk_guitar_finale.ogg",
                          "folk_strings_finale.ogg"],
            echoDSPPreset: "warm_memory_v1"),
        SongTemplate(
            id: "tpl_rainy_ambient", name: "雨夜氛围",
            mood: "钢琴与合成器垫 · 适合雨天与夜晚的街道",
            bpm: 72, key: "D_minor", timeSignature: [4, 4],
            introStems: ["rain_piano_intro.ogg"],
            mainPool: ["rain_piano_a.ogg", "rain_pad_a.ogg",
                       "rain_piano_b.ogg"],
            finaleStems: ["rain_piano_finale.ogg", "rain_pad_finale.ogg"],
            echoDSPPreset: "ethereal_memory_v1"),
        SongTemplate(
            id: "tpl_city_groove", name: "城市律动",
            mood: "贝斯与鼓机 · 适合热闹的街区与市集",
            bpm: 112, key: "A_minor", timeSignature: [4, 4],
            introStems: ["city_bass_intro.ogg"],
            mainPool: ["city_bass_a.ogg", "city_drums_a.ogg",
                       "city_keys_a.ogg"],
            finaleStems: ["city_bass_finale.ogg", "city_drums_finale.ogg",
                          "city_keys_finale.ogg"],
            echoDSPPreset: "street_memory_v1"),
        SongTemplate(
            id: "tpl_sunset_strings", name: "日落弦乐",
            mood: "弦乐四重奏 · 适合湖边、桥上与黄金时刻",
            bpm: 84, key: "D_major", timeSignature: [3, 4],
            introStems: ["strings_intro.ogg"],
            mainPool: ["strings_theme_a.ogg", "strings_theme_b.ogg",
                       "strings_cello_a.ogg"],
            finaleStems: ["strings_finale.ogg", "strings_cello_finale.ogg"],
            echoDSPPreset: "ethereal_memory_v1"),
    ]
}

// MARK: - Route draft

enum RouteMarkKind: String, Codable, CaseIterable {
    case emotion
    case voice
    case photo

    var displayName: String {
        switch self {
        case .emotion: return "情绪标记"
        case .voice: return "语音标记"
        case .photo: return "照片标记"
        }
    }

    var systemImage: String {
        switch self {
        case .emotion: return "heart.circle"
        case .voice: return "mic.circle"
        case .photo: return "photo.circle"
        }
    }
}

/// A mark dropped while walking the route. Voice/photo marks keep
/// their media file name inside the draft directory; the mark's
/// coordinate becomes a score node so the moment is musically
/// anchored to the spot.
struct RouteMark: Identifiable, Codable, Equatable {
    var id: String
    var kind: RouteMarkKind
    var note: String
    var lat: Double
    var lng: Double
    var distanceAlongM: Double
    var timestampMs: Int64
    var mediaFileName: String?

    var coordinate: GeoCoordinate { GeoCoordinate(lat: lat, lng: lng) }
}

struct TrackPoint: Codable, Equatable {
    var lat: Double
    var lng: Double
    var timestampMs: Int64

    var coordinate: GeoCoordinate { GeoCoordinate(lat: lat, lng: lng) }
}

/// A locally saved UGC draft: the generated score plus everything
/// needed to re-open, audition and submit it later.
struct UGCDraft: Identifiable, Codable, Equatable {
    var id: String
    var title: String
    var templateId: String
    var createdAtMs: Int64
    var totalDistanceM: Double
    var nodeCount: Int
    var marks: [RouteMark]
    var track: [TrackPoint]
    /// Object key once submitted; nil while purely local.
    var submittedObjectKey: String?
    var submittedAtMs: Int64?
    /// CDN download URL returned by the presign call, for sharing.
    var shareURL: String?

    var template: SongTemplate {
        SongTemplate.catalogue.first { $0.id == templateId }
            ?? SongTemplate.catalogue[0]
    }
}

// MARK: - score.json generation

/// Codable mirror of the score document libctune parses. Field
/// names are the wire names from docs/ctune-format.md §3.3 / scene.cpp.
struct ScoreDocument: Codable {
    struct Meta: Codable {
        var id: String
        var title: String
        var mode: String
        var coordSystem: String
        var players: Players
        var totalDistanceM: Double
        var bpm: Double
        var timeSignature: [Int]
        var key: String

        struct Players: Codable {
            var min: Int
            var max: Int
            var roles: [String]
        }

        enum CodingKeys: String, CodingKey {
            case id, title, mode, players, bpm, key
            case coordSystem = "coord_system"
            case totalDistanceM = "total_distance_m"
            case timeSignature = "time_signature"
        }
    }

    struct RouteGraph: Codable {
        var nodes: [Node]
        var edges: [Edge]

        struct Node: Codable {
            var id: String
            var name: String
            var lat: Double
            var lng: Double
            var radiusM: Double
            var role: String

            enum CodingKeys: String, CodingKey {
                case id, name, lat, lng, role
                case radiusM = "radius_m"
            }
        }

        struct Edge: Codable {
            var from: String
            var to: String
            var distanceM: Double

            enum CodingKeys: String, CodingKey {
                case from, to
                case distanceM = "distance_m"
            }
        }
    }

    struct MusicGraph: Codable {
        var segments: [String: Segment]
        var transitions: [Transition]

        struct Segment: Codable {
            var bars: Int
            var loopMode: String
            var stems: [String]?
            var pool: [String]?
            var tailMs: Int

            enum CodingKeys: String, CodingKey {
                case bars, stems, pool
                case loopMode = "loop_mode"
                case tailMs = "tail_ms"
            }
        }

        struct Transition: Codable {
            var from: String
            var to: String
            var quantize: String
            var crossfadeMs: Int

            enum CodingKeys: String, CodingKey {
                case from, to, quantize
                case crossfadeMs = "crossfade_ms"
            }
        }
    }

    struct Trigger: Codable {
        struct Action: Codable {
            var cmd: String
            var segment: String
        }

        var id: String
        var type: String
        var targetNode: String
        var hysteresisM: Double
        var actions: [Action]

        enum CodingKeys: String, CodingKey {
            case id, type, actions
            case targetNode = "target_node"
            case hysteresisM = "hysteresis_m"
        }
    }

    struct EchoSlot: Codable {
        var nodeId: String
        var maxDurationS: Int
        var dspPreset: String
        var probability: Double
        var maxConcurrent: Int
        var keyLock: String

        enum CodingKeys: String, CodingKey {
            case probability
            case nodeId = "node_id"
            case maxDurationS = "max_duration_s"
            case dspPreset = "dsp_preset"
            case maxConcurrent = "max_concurrent"
            case keyLock = "key_lock"
        }
    }

    var schemaVersion: String
    var meta: Meta
    var routeGraph: RouteGraph
    var musicGraph: MusicGraph
    var triggers: [Trigger]
    var echoSlots: [EchoSlot]

    enum CodingKeys: String, CodingKey {
        case meta, triggers
        case schemaVersion = "schema_version"
        case routeGraph = "route_graph"
        case musicGraph = "music_graph"
        case echoSlots = "echo_slots"
    }
}

enum ScoreDraftGenerator {
    /// Node spacing along the walked track, meters. Closer spacing
    /// gives finer musical geography; 150 m keeps a 1.6 km route at
    /// about eleven nodes.
    static let nodeSpacingM: Double = 150
    static let maxNodes = 24
    static let nodeRadiusM: Double = 30

    struct Generated {
        var document: ScoreDocument
        var nodes: [SceneNode]
        var totalDistanceM: Double
    }

    /// Arrange a walked track + marks into a score draft:
    /// start node -> spaced waypoints (marks become named nodes) ->
    /// end node; intro segment at the start, variation pool along
    /// the way, finale on entering the end zone; an Echo slot at
    /// the middle mark (or middle node).
    static func generate(draftId: String, title: String,
                         template: SongTemplate,
                         track: [TrackPoint],
                         marks: [RouteMark]) -> Generated? {
        guard track.count >= 2 else { return nil }
        let totalDistance = trackDistance(track)
        guard totalDistance >= 50 else { return nil }

        let waypoints = simplify(track: track, marks: marks)
        guard waypoints.count >= 2 else { return nil }

        var scoreNodes: [ScoreDocument.RouteGraph.Node] = []
        var sceneNodes: [SceneNode] = []
        for (index, waypoint) in waypoints.enumerated() {
            let nodeId = "n_\(index)"
            let name: String
            if index == 0 {
                name = "起点"
            } else if index == waypoints.count - 1 {
                name = "终点"
            } else if let mark = waypoint.mark {
                name = mark.note.isEmpty
                    ? mark.kind.displayName : mark.note
            } else {
                name = "途经点 \(index)"
            }
            scoreNodes.append(.init(
                id: nodeId, name: name,
                lat: waypoint.coordinate.lat,
                lng: waypoint.coordinate.lng,
                radiusM: nodeRadiusM, role: "solo"))
            sceneNodes.append(SceneNode(
                id: nodeId, name: name,
                lat: waypoint.coordinate.lat,
                lng: waypoint.coordinate.lng,
                radiusM: nodeRadiusM, role: "solo"))
        }

        var edges: [ScoreDocument.RouteGraph.Edge] = []
        for index in 0..<(waypoints.count - 1) {
            edges.append(.init(
                from: "n_\(index)", to: "n_\(index + 1)",
                distanceM: waypoints[index].coordinate.distanceMeters(
                    to: waypoints[index + 1].coordinate)))
        }

        let segments: [String: ScoreDocument.MusicGraph.Segment] = [
            "seg_intro": .init(bars: 8, loopMode: "loop",
                               stems: template.introStems, pool: nil,
                               tailMs: 2000),
            "seg_main": .init(bars: 8, loopMode: "random_variation",
                              stems: nil, pool: template.mainPool,
                              tailMs: 2000),
            "seg_finale": .init(bars: 8,
                                loopMode: "play_once_then_outro",
                                stems: template.finaleStems, pool: nil,
                                tailMs: 3000),
        ]
        let transitions = [
            ScoreDocument.MusicGraph.Transition(
                from: "seg_intro", to: "seg_main",
                quantize: "next_bar", crossfadeMs: 200),
            ScoreDocument.MusicGraph.Transition(
                from: "seg_main", to: "seg_finale",
                quantize: "next_bar", crossfadeMs: 200),
        ]

        var triggers: [ScoreDocument.Trigger] = []
        if waypoints.count > 2 {
            triggers.append(.init(
                id: "trg_main", type: "zone_enter",
                targetNode: "n_1", hysteresisM: 10,
                actions: [.init(cmd: "goto_segment",
                                segment: "seg_main")]))
        }
        triggers.append(.init(
            id: "trg_finale", type: "zone_enter",
            targetNode: "n_\(waypoints.count - 1)", hysteresisM: 10,
            actions: [.init(cmd: "goto_segment",
                            segment: "seg_finale")]))

        let echoNodeIndex = waypoints.firstIndex { $0.mark != nil }
            ?? waypoints.count / 2
        let echoSlots = [ScoreDocument.EchoSlot(
            nodeId: "n_\(echoNodeIndex)", maxDurationS: 8,
            dspPreset: template.echoDSPPreset, probability: 0.6,
            maxConcurrent: 1, keyLock: template.key)]

        let document = ScoreDocument(
            schemaVersion: "1.0.0",
            meta: .init(
                id: draftId, title: title, mode: "site_specific",
                coordSystem: "WGS84",
                players: .init(min: 1, max: 1, roles: ["solo"]),
                totalDistanceM: totalDistance, bpm: template.bpm,
                timeSignature: template.timeSignature,
                key: template.key),
            routeGraph: .init(nodes: scoreNodes, edges: edges),
            musicGraph: .init(segments: segments,
                              transitions: transitions),
            triggers: triggers,
            echoSlots: echoSlots)
        return Generated(document: document, nodes: sceneNodes,
                         totalDistanceM: totalDistance)
    }

    static func trackDistance(_ track: [TrackPoint]) -> Double {
        zip(track, track.dropFirst()).reduce(0) { partial, pair in
            partial + pair.0.coordinate.distanceMeters(
                to: pair.1.coordinate)
        }
    }

    private struct Waypoint {
        var coordinate: GeoCoordinate
        var distanceAlongM: Double
        var mark: RouteMark?
    }

    /// Pick start, then a waypoint every nodeSpacingM, forcing a
    /// waypoint at each mark, then the end. Marks closer than 30 m
    /// to an existing waypoint merge into it.
    private static func simplify(track: [TrackPoint],
                                 marks: [RouteMark]) -> [Waypoint] {
        var cumulative: [Double] = [0]
        for index in 1..<track.count {
            cumulative.append(cumulative[index - 1]
                + track[index - 1].coordinate.distanceMeters(
                    to: track[index].coordinate))
        }
        let total = cumulative.last ?? 0

        var waypoints: [Waypoint] = [
            Waypoint(coordinate: track[0].coordinate,
                     distanceAlongM: 0, mark: nil),
        ]
        var nextAt = nodeSpacingM
        for index in 1..<(track.count - 1) {
            if cumulative[index] >= nextAt {
                waypoints.append(Waypoint(
                    coordinate: track[index].coordinate,
                    distanceAlongM: cumulative[index], mark: nil))
                nextAt = cumulative[index] + nodeSpacingM
            }
        }
        for mark in marks.sorted(by: {
            $0.distanceAlongM < $1.distanceAlongM
        }) {
            if let existing = waypoints.firstIndex(where: {
                abs($0.distanceAlongM - mark.distanceAlongM) < 30
            }) {
                if waypoints[existing].mark == nil {
                    waypoints[existing].mark = mark
                }
            } else if mark.distanceAlongM > 0,
                      mark.distanceAlongM < total {
                waypoints.append(Waypoint(
                    coordinate: mark.coordinate,
                    distanceAlongM: mark.distanceAlongM, mark: mark))
            }
        }
        waypoints.sort { $0.distanceAlongM < $1.distanceAlongM }
        waypoints.append(Waypoint(
            coordinate: track[track.count - 1].coordinate,
            distanceAlongM: total, mark: nil))
        if waypoints.count > maxNodes {
            // Keep start, end and every mark; thin the rest evenly.
            let marked = waypoints.filter { $0.mark != nil }
            let plain = waypoints.filter { $0.mark == nil }
            let keepPlain = max(2, maxNodes - marked.count)
            let stride = Double(plain.count) / Double(keepPlain)
            var thinned: [Waypoint] = []
            var cursor = 0.0
            while Int(cursor) < plain.count {
                thinned.append(plain[Int(cursor)])
                cursor += stride
            }
            if thinned.last?.distanceAlongM != total {
                thinned.append(waypoints[waypoints.count - 1])
            }
            waypoints = (thinned + marked)
                .sorted { $0.distanceAlongM < $1.distanceAlongM }
        }
        return waypoints
    }
}
