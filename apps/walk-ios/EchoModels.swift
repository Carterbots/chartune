import Foundation

// MARK: - Echo (时空回声) models
//
// Wire shapes mirror server/cmd/api/echo.go and
// server/internal/geo/echo.go exactly. Coordinates are WGS-84 with
// explicit lat/lng (SPEC iron rule 4.1); timestamps are UTC Unix
// milliseconds (_ms); distances are meters. The server has no
// heading field yet, so heading is kept in the local record only
// (see LocalEchoRecord) and never sent as an unknown JSON field --
// the API decoder rejects unknown fields.

enum EchoVisibility: String, Codable, CaseIterable {
    case `public`
    case `private`

    var displayName: String {
        switch self {
        case .public: return "公开 · 融入未来陌生人的演奏"
        case .private: return "私密 · 只有我重走时听见"
        }
    }
}

enum EchoModerationStatus: String, Codable {
    case pending
    case approved
    case rejected

    var displayName: String {
        switch self {
        case .pending: return "审核中"
        case .approved: return "已通过"
        case .rejected: return "未通过"
        }
    }
}

/// One Echo as returned by POST /api/v1/echoes and
/// GET /api/v1/scenes/{sceneID}/echoes.
struct EchoItem: Identifiable, Codable, Equatable {
    var id: String
    var sceneId: String
    var anchorId: String?
    var nodeId: String
    var userId: String
    var objectKey: String
    var downloadUrl: String?
    var durationMs: Int64
    var visibility: EchoVisibility
    var moderationStatus: EchoModerationStatus
    var moderationReason: String
    var transcript: String
    var featured: Bool
    var playCount: Int64
    var lat: Double?
    var lng: Double?
    var createdAtMs: Int64
    var expiresAtMs: Int64?
    var moderatedBy: String
    var moderatedAtMs: Int64?
    var lastPlayedAtMs: Int64?

    var coordinate: GeoCoordinate? {
        guard let lat, let lng else { return nil }
        return GeoCoordinate(lat: lat, lng: lng)
    }

    /// File extension of the stored audio ("wav" / "ogg").
    var fileExtension: String {
        (objectKey as NSString).pathExtension.lowercased()
    }

    enum CodingKeys: String, CodingKey {
        case id, lat, lng, transcript, featured
        case sceneId = "scene_id"
        case anchorId = "anchor_id"
        case nodeId = "node_id"
        case userId = "user_id"
        case objectKey = "object_key"
        case downloadUrl = "download_url"
        case durationMs = "duration_ms"
        case visibility
        case moderationStatus = "moderation_status"
        case moderationReason = "moderation_reason"
        case playCount = "play_count"
        case createdAtMs = "created_at_ms"
        case expiresAtMs = "expires_at_ms"
        case moderatedBy = "moderated_by"
        case moderatedAtMs = "moderated_at_ms"
        case lastPlayedAtMs = "last_played_at_ms"
    }
}

/// POST /api/v1/echoes/upload-url request. iOS records WAV natively
/// (AVAudioRecorder has no Vorbis/Opus encoder), which is one of the
/// two extensions the server accepts.
struct EchoUploadURLRequest: Encodable {
    var sceneId: String
    var extension_: String
    var contentType: String

    enum CodingKeys: String, CodingKey {
        case sceneId = "scene_id"
        case extension_ = "extension"
        case contentType = "content_type"
    }
}

struct EchoUploadURLResponse: Decodable {
    var sceneId: String
    var objectKey: String
    var uploadUrl: String
    var contentType: String
    var expiresAtMs: Int64

    enum CodingKeys: String, CodingKey {
        case sceneId = "scene_id"
        case objectKey = "object_key"
        case uploadUrl = "upload_url"
        case contentType = "content_type"
        case expiresAtMs = "expires_at_ms"
    }
}

/// POST /api/v1/echoes request: registers an object already PUT to
/// storage through the presigned URL. Optional fields are omitted
/// when nil (synthesized encodeIfPresent), matching the server's
/// strict JSON decoder.
struct CreateEchoRequest: Encodable {
    var sceneId: String
    var anchorId: String?
    var nodeId: String
    var objectKey: String
    var durationMs: Int64
    var visibility: EchoVisibility
    var transcript: String
    var lat: Double
    var lng: Double
    var expiresAtMs: Int64?

    enum CodingKeys: String, CodingKey {
        case lat, lng, transcript, visibility
        case sceneId = "scene_id"
        case anchorId = "anchor_id"
        case nodeId = "node_id"
        case objectKey = "object_key"
        case durationMs = "duration_ms"
        case expiresAtMs = "expires_at_ms"
    }
}

struct EchoListResponse: Decodable {
    var echoes: [EchoItem]
    var timestampMs: Int64

    enum CodingKeys: String, CodingKey {
        case echoes
        case timestampMs = "timestamp_ms"
    }
}

struct EchoPlayResponse: Decodable {
    var echoId: String
    var playCount: Int64
    var lastPlayedAtMs: Int64?
    var timestampMs: Int64

    enum CodingKeys: String, CodingKey {
        case echoId = "echo_id"
        case playCount = "play_count"
        case lastPlayedAtMs = "last_played_at_ms"
        case timestampMs = "timestamp_ms"
    }
}

struct EchoDeleteResponse: Decodable {
    var deleted: Bool
    var echoId: String
    var objectKey: String
    var timestampMs: Int64

    enum CodingKeys: String, CodingKey {
        case deleted
        case echoId = "echo_id"
        case objectKey = "object_key"
        case timestampMs = "timestamp_ms"
    }
}

// MARK: - Local records
//
// GET /scenes/{id}/echoes returns approved public Echoes plus the
// viewer's own private ones; a public Echo still in moderation is
// not listed. The client therefore persists its own submissions
// locally so the moderation state from the create response stays
// visible, and flips a record to approved once it shows up in the
// nearby list.

struct LocalEchoRecord: Identifiable, Codable, Equatable {
    var id: String
    var sceneId: String
    var sceneTitle: String
    var nodeId: String
    var objectKey: String
    var durationMs: Int64
    var visibility: EchoVisibility
    var moderationStatus: EchoModerationStatus
    var moderationReason: String
    var transcript: String
    var lat: Double
    var lng: Double
    /// Compass heading at record time, degrees. Local only: the
    /// server schema has no heading column yet.
    var headingDeg: Double
    var recordedAtMs: Int64
    var createdAtMs: Int64

    var coordinate: GeoCoordinate { GeoCoordinate(lat: lat, lng: lng) }

    init(echo: EchoItem, sceneTitle: String,
         headingDeg: Double, recordedAtMs: Int64) {
        id = echo.id
        sceneId = echo.sceneId
        self.sceneTitle = sceneTitle
        nodeId = echo.nodeId
        objectKey = echo.objectKey
        durationMs = echo.durationMs
        visibility = echo.visibility
        moderationStatus = echo.moderationStatus
        moderationReason = echo.moderationReason
        transcript = echo.transcript
        lat = echo.lat ?? 0
        lng = echo.lng ?? 0
        self.headingDeg = headingDeg
        self.recordedAtMs = recordedAtMs
        createdAtMs = echo.createdAtMs
    }
}

/// A recording that exists on disk but has not been uploaded yet.
struct EchoDraft: Identifiable, Equatable {
    var id = UUID()
    var fileURL: URL
    var durationMs: Int64
    var sceneId: String
    var sceneTitle: String
    var nodeId: String
    var coordinate: GeoCoordinate
    var headingDeg: Double
    var recordedAtMs: Int64
}

// MARK: - Proximity playback tuning

enum EchoProximity {
    /// Start playing when the walker comes this close (meters).
    static let triggerRadiusM: Double = 40
    /// Requery the route corridor after moving this far, keeping nearby
    /// Echo discovery bounded without a request per GPS fix.
    static let refreshDistanceM: Double = 500
    /// Rate-limit retries while offline without tying requests to GPS cadence.
    static let retryIntervalSeconds: TimeInterval = 30
    /// Stop (fade out) beyond this distance; the gap between the
    /// two radii is hysteresis so GPS jitter cannot retrigger.
    static let exitRadiusM: Double = 70
    /// Full volume inside this distance.
    static let fullVolumeRadiusM: Double = 15
    /// Server-enforced recording window (geo.EchoMin/MaxDurationMs).
    static let minDurationMs: Int64 = 3_000
    static let maxDurationMs: Int64 = 10_000

    /// Exponential distance attenuation between the full-volume
    /// radius and the exit radius: 1.0 close up, ~0.05 at the edge,
    /// so an Echo swells as you approach its spot and dissolves as
    /// you leave, instead of switching on/off.
    static func gain(distanceM: Double) -> Float {
        if distanceM <= fullVolumeRadiusM { return 1 }
        if distanceM >= exitRadiusM { return 0 }
        let t = (distanceM - fullVolumeRadiusM)
            / (exitRadiusM - fullVolumeRadiusM)
        return Float(exp(-3.0 * t))
    }
}
