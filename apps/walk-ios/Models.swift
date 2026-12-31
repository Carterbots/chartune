import Foundation

// MARK: - Coordinate contract
//
// Every coordinate in the app layer, the backend API, WebSocket sync and
// libctune is WGS-84, always with explicit `lat` / `lng` field names
// (SPEC iron rule 4.1). GCJ-02 exists only inside MapAdapter, at map
// rendering time in mainland China, and never leaves that layer.

struct GeoCoordinate: Codable, Equatable, Hashable, Sendable {
    var lat: Double
    var lng: Double

    /// Great-circle distance in meters.
    func distanceMeters(to other: GeoCoordinate) -> Double {
        let earthRadiusM = 6_371_008.8
        let rad = Double.pi / 180.0
        let dLat = (other.lat - lat) * rad
        let dLng = (other.lng - lng) * rad
        let a = sin(dLat / 2) * sin(dLat / 2)
            + cos(lat * rad) * cos(other.lat * rad) * sin(dLng / 2) * sin(dLng / 2)
        return 2 * earthRadiusM * asin(sqrt(a))
    }
}

/// Unified internal weather codes, mirroring ctune_weather_code_t.
/// The Go backend maps QWeather / OpenWeather codes onto these values;
/// the client never talks to a third-party weather API directly.
enum WeatherCode: Int32, Codable, CaseIterable {
    case unknown = 0
    case clear = 1
    case cloudy = 2
    case overcast = 3
    case rain = 4
    case snow = 5
    case fog = 6
    case thunderstorm = 7

    var displayName: String {
        switch self {
        case .unknown: return "未知"
        case .clear: return "晴"
        case .cloudy: return "多云"
        case .overcast: return "阴"
        case .rain: return "雨"
        case .snow: return "雪"
        case .fog: return "雾"
        case .thunderstorm: return "雷阵雨"
        }
    }
}

/// Which weather provider the backend should proxy for this client.
enum WeatherRegion: String, Codable {
    case china = "CN"
    case global = "GLOBAL"

    static var current: WeatherRegion {
        Locale.current.region?.identifier == "CN" ? .china : .global
    }
}

struct WeatherSnapshot: Equatable {
    var weatherCode: WeatherCode
    var temperatureC: Float
    var windSpeedMps: Float
    var timestampMs: Int64

    static let unknown = WeatherSnapshot(
        weatherCode: .unknown, temperatureC: 20, windSpeedMps: 0,
        timestampMs: 0)
}

// MARK: - Scenes (spatial scores)

enum SceneMode: String, Codable, Sendable {
    case siteSpecific = "site_specific"
    case relocatable = "relocatable"
    case distributed = "distributed"

    var displayName: String {
        switch self {
        case .siteSpecific: return "在地限定"
        case .relocatable: return "自由锚定"
        case .distributed: return "跨城共创"
        }
    }
}

struct SceneNode: Identifiable, Codable, Equatable, Hashable, Sendable {
    var id: String
    var name: String
    var lat: Double
    var lng: Double
    var radiusM: Double
    var role: String

    var coordinate: GeoCoordinate { GeoCoordinate(lat: lat, lng: lng) }

    enum CodingKeys: String, CodingKey {
        case id, name, lat, lng, role
        case radiusM = "radius_m"
    }
}

/// A discoverable work. Published works retain their server UUID for
/// Echo and sync. Imports get a separate local identity; the embedded
/// score is used only by the built-in demos.
struct WalkScene: Identifiable, Codable, Equatable, Sendable {
    static let localImportPrefix = "local-"

    struct PackageRevision: Codable, Equatable, Sendable {
        let objectKey: String
        let updatedAtMs: Int64

        enum CodingKeys: String, CodingKey {
            case objectKey = "package_object_key"
            case updatedAtMs = "updated_at_ms"
        }

        func isNewer(than saved: PackageRevision) -> Bool {
            updatedAtMs > saved.updatedAtMs
                || (updatedAtMs == saved.updatedAtMs && objectKey != saved.objectKey)
        }
    }

    var id: String
    var title: String
    var subtitle: String
    var mode: SceneMode
    var totalDistanceM: Double
    var minPlayers: Int
    var maxPlayers: Int
    var recommendedTime: String
    var nodes: [SceneNode]
    var scoreJSONString: String
    var packageRevision: PackageRevision? = nil
    // Filled from the loaded score; older cache indexes need no migration.
    var verifiedEndNodeId: String? = nil

    var isLocalImport: Bool { id.hasPrefix(Self.localImportPrefix) }
    var hasPackage: Bool { isLocalImport || packageRevision != nil }
    var startNode: SceneNode? { nodes.first }
    struct RouteEdge: Decodable {
        let from: String
        let to: String
    }

    var endNode: SceneNode? {
        struct Score: Decodable {
            struct Graph: Decodable { let edges: [RouteEdge] }
            let route_graph: Graph
        }
        let id: String?
        if hasPackage {
            id = verifiedEndNodeId
        } else if let score = try? JSONDecoder().decode(Score.self, from: Data(scoreJSONString.utf8)) {
            id = Self.linearEndNodeId(edges: score.route_graph.edges, nodes: nodes)
        } else {
            id = nil
        }
        guard let id else { return nil }
        return nodes.first { $0.id == id }
    }

    /// Only a single connected directed chain has a verified endpoint.
    static func linearEndNodeId(edges: [RouteEdge], nodes: [SceneNode]) -> String? {
        guard nodes.count > 1 else { return nil }
        let ids = Set(nodes.map(\.id))
        guard ids.count == nodes.count, edges.count == ids.count - 1 else { return nil }
        var next: [String: String] = [:]
        var incoming: Set<String> = []
        for edge in edges {
            guard edge.from != edge.to, ids.contains(edge.from), ids.contains(edge.to),
                  next[edge.from] == nil, incoming.insert(edge.to).inserted
            else { return nil }
            next[edge.from] = edge.to
        }
        let starts = ids.subtracting(incoming)
        guard starts.count == 1, var node = starts.first else { return nil }
        for _ in edges {
            guard let successor = next[node] else { return nil }
            node = successor
        }
        return next[node] == nil ? node : nil
    }

    var isDuo: Bool { maxPlayers >= 2 }

    func distanceMeters(from coordinate: GeoCoordinate?) -> Double? {
        guard let coordinate, let startNode else { return nil }
        return coordinate.distanceMeters(to: startNode.coordinate)
    }
}

// MARK: - Multiplayer sync

/// Wire format of SPEC 5.2. Coordinates are WGS-84, timestamp is UTC
/// Unix milliseconds.
struct PeerState: Codable, Equatable {
    var type: String = "peer_state"
    var userId: String
    var lat: Double
    var lng: Double
    var heading: Double
    var timestampMs: Int64

    var coordinate: GeoCoordinate { GeoCoordinate(lat: lat, lng: lng) }

    enum CodingKeys: String, CodingKey {
        case type, lat, lng, heading
        case userId = "user_id"
        case timestampMs = "timestamp_ms"
    }
}

// MARK: - Engine snapshots

struct PlaybackSnapshot: Equatable {
    var segmentId: String = ""
    var nearestNodeId: String = ""
    var distanceToNearestNodeM: Double = 0
    var peerDistanceM: Double = -1
    var barIndex: Int64 = 0
    var beatInBar: Int32 = 0
    var reverbWet: Float = 0
    var sunPhase: Int32 = 0

    var sunPhaseName: String {
        switch sunPhase {
        case 1: return "晨昏 · 黎明"
        case 2: return "白昼"
        case 3: return "晨昏 · 黄昏"
        default: return "夜晚"
        }
    }
}

struct SunSnapshot: Equatable {
    var altitudeDeg: Double = 0
    var azimuthDeg: Double = 0
    var phase: Int32 = 0
    var sunriseUtcMs: Int64 = 0
    var sunsetUtcMs: Int64 = 0
}

// MARK: - Configuration

/// Backend endpoints come from Info.plist (CHARTUNE_API_BASE_URL /
/// CHARTUNE_SYNC_BASE_URL / CHARTUNE_USER_ID) so no environment-specific
/// host or credential is baked into source. The auth token is injected
/// by the login flow at runtime and kept in memory only.
struct AppConfig {
    var apiBaseURL: URL
    var syncBaseURL: URL
    var userId: String
    var authToken: String

    static func fromBundle(authToken: String = "") -> AppConfig {
        let info = Bundle.main.infoDictionary ?? [:]
        let api = (info["CHARTUNE_API_BASE_URL"] as? String)
            .flatMap(URL.init(string:)) ?? URL(string: "https://api.chartune.app")!
        let sync = (info["CHARTUNE_SYNC_BASE_URL"] as? String)
            .flatMap(URL.init(string:)) ?? URL(string: "wss://api.chartune.app")!
        let userId = info["CHARTUNE_USER_ID"] as? String ?? "anonymous"
        return AppConfig(apiBaseURL: api, syncBaseURL: sync,
                         userId: userId, authToken: authToken)
    }
}

extension Int64 {
    /// Current UTC Unix time in milliseconds.
    static var nowUtcMs: Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }
}

// MARK: - Bundled discovery catalogue
//
// Local demo scores fall back to preinstalled stems in Documents.

extension WalkScene {
    static let catalogue: [WalkScene] = [
        WalkScene(
            id: "ct_meet_me_halfway",
            title: "在中间见",
            subtitle: "双人曲 · 西门钢琴与东门大提琴，在湖心亭相遇",
            mode: .siteSpecific,
            totalDistanceM: 1600,
            minPlayers: 2,
            maxPlayers: 2,
            recommendedTime: "日落",
            nodes: [
                SceneNode(id: "n_west_gate", name: "公园西门", lat: 30.2431,
                          lng: 120.1412, radiusM: 25, role: "west_piano"),
                SceneNode(id: "n_forest", name: "水杉林", lat: 30.2445,
                          lng: 120.1440, radiusM: 35, role: "west_piano"),
                SceneNode(id: "n_bridge", name: "木桥", lat: 30.2452,
                          lng: 120.1465, radiusM: 20, role: "west_piano"),
                SceneNode(id: "n_pavilion", name: "湖心亭", lat: 30.2460,
                          lng: 120.1490, radiusM: 30, role: "shared"),
            ],
            scoreJSONString: """
            {
              "schema_version": "1.0.0",
              "meta": {"id": "ct_meet_me_halfway", "title": "在中间见",
                       "mode": "site_specific", "coord_system": "WGS84",
                       "total_distance_m": 1600, "bpm": 108,
                       "time_signature": [4, 4], "key": "D_major"},
              "route_graph": {"nodes": [
                {"id": "n_west_gate", "name": "公园西门", "lat": 30.2431, "lng": 120.1412, "radius_m": 25, "role": "west_piano"},
                {"id": "n_forest", "name": "水杉林", "lat": 30.2445, "lng": 120.1440, "radius_m": 35, "role": "west_piano"},
                {"id": "n_bridge", "name": "木桥", "lat": 30.2452, "lng": 120.1465, "radius_m": 20, "role": "west_piano"},
                {"id": "n_pavilion", "name": "湖心亭", "lat": 30.2460, "lng": 120.1490, "radius_m": 30, "role": "shared"}
              ], "edges": [
                {"from": "n_west_gate", "to": "n_forest", "distance_m": 320},
                {"from": "n_forest", "to": "n_bridge", "distance_m": 260},
                {"from": "n_bridge", "to": "n_pavilion", "distance_m": 220}
              ]},
              "music_graph": {"segments": {
                "seg_intro_piano": {"bars": 8, "loop_mode": "random_variation",
                  "pool": ["piano_theme_a.ogg", "piano_var_a1.ogg", "piano_var_a2.ogg"],
                  "tail_ms": 2400},
                "seg_chorus_reunion": {"bars": 16, "loop_mode": "play_once_then_outro",
                  "stems": ["piano_chorus.ogg", "cello_chorus.ogg", "drums_chorus.ogg", "vocal_chorus.ogg"]}
              }, "transitions": [
                {"from": "seg_intro_piano", "to": "seg_chorus_reunion",
                 "quantize": "next_bar", "crossfade_ms": 150}
              ]},
              "triggers": [
                {"id": "trg_proximity_blend", "type": "rtpc_continuous",
                 "source": "peer_distance_m", "range": [300, 30],
                 "mapping": "curve_exp",
                 "action": {"cmd": "set_stem_gain", "stem": "cello_chorus.ogg",
                            "target_db": [-60, -6]}},
                {"id": "trg_reunion_chorus", "type": "multiplayer_rendezvous",
                 "target_node": "n_pavilion", "max_peer_distance_m": 25,
                 "sync_mode": "global_bar_align",
                 "actions": [{"cmd": "goto_segment", "segment": "seg_chorus_reunion"}]}
              ],
              "echo_slots": [
                {"node_id": "n_bridge", "max_duration_s": 8,
                 "dsp_preset": "ethereal_memory_v1", "probability": 0.6,
                 "max_concurrent": 1, "key_lock": "D_major"}
              ]
            }
            """),
        WalkScene(
            id: "ct_sunset_stroll",
            title: "1.6 公里日落漫步",
            subtitle: "自由锚定 · 贴合到你家附近的任意公园",
            mode: .relocatable,
            totalDistanceM: 1600,
            minPlayers: 1,
            maxPlayers: 1,
            recommendedTime: "黄金时刻",
            nodes: [
                SceneNode(id: "n_start", name: "起点", lat: 30.2431,
                          lng: 120.1412, radiusM: 30, role: "solo"),
                SceneNode(id: "n_mid", name: "中点", lat: 30.2452,
                          lng: 120.1465, radiusM: 30, role: "solo"),
                SceneNode(id: "n_end", name: "终点", lat: 30.2460,
                          lng: 120.1490, radiusM: 30, role: "solo"),
            ],
            scoreJSONString: """
            {
              "schema_version": "1.0.0",
              "meta": {"id": "ct_sunset_stroll", "title": "1.6 公里日落漫步",
                       "mode": "relocatable", "coord_system": "WGS84",
                       "total_distance_m": 1600, "bpm": 92,
                       "time_signature": [4, 4], "key": "G_major"},
              "route_graph": {"nodes": [
                {"id": "n_start", "name": "起点", "lat": 30.2431, "lng": 120.1412, "radius_m": 30, "role": "solo"},
                {"id": "n_mid", "name": "中点", "lat": 30.2452, "lng": 120.1465, "radius_m": 30, "role": "solo"},
                {"id": "n_end", "name": "终点", "lat": 30.2460, "lng": 120.1490, "radius_m": 30, "role": "solo"}
              ], "edges": [
                {"from": "n_start", "to": "n_mid", "distance_m": 800},
                {"from": "n_mid", "to": "n_end", "distance_m": 800}
              ]},
              "music_graph": {"segments": {
                "seg_stroll": {"bars": 8, "loop_mode": "random_variation",
                  "pool": ["guitar_theme_a.ogg", "guitar_var_a1.ogg"], "tail_ms": 2000},
                "seg_finale": {"bars": 8, "loop_mode": "play_once_then_outro",
                  "stems": ["guitar_finale.ogg", "strings_finale.ogg"]}
              }, "transitions": [
                {"from": "seg_stroll", "to": "seg_finale",
                 "quantize": "next_bar", "crossfade_ms": 200}
              ]},
              "triggers": [
                {"id": "trg_finale", "type": "zone_enter", "target_node": "n_end",
                 "hysteresis_m": 10,
                 "actions": [{"cmd": "goto_segment", "segment": "seg_finale"}]}
              ],
              "echo_slots": []
            }
            """),
    ]
}
