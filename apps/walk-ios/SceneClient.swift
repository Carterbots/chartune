import Foundation

/// Owns the app's offline catalogue and disk I/O. Network, unpacking and
/// stem decoding stay off the UI actor.
actor SceneClient {
    private enum CatalogueError: LocalizedError {
        case invalidURL
        case invalidResponse
        case httpStatus(Int)
        case missingPackage
        case invalidArchiveSize
        case invalidRoute

        var errorDescription: String? {
            switch self {
            case .invalidURL: return "作品服务地址无效"
            case .invalidResponse: return "作品服务返回的数据无效"
            case .httpStatus(let code): return "作品下载返回 HTTP \(code)"
            case .missingPackage: return "作品没有可下载的离线包"
            case .invalidArchiveSize: return "离线包为空或超过 1 GiB"
            case .invalidRoute: return "离线包的路线信息无效"
            }
        }
    }

    private struct NearbyResponse: Decodable {
        let scenes: [PublishedScene]
    }

    private struct PublishedScene: Decodable {
        let id: UUID
        let title: String
        let creatorId: String
        let mode: SceneMode
        let lat: Double
        let lng: Double
        let totalDistanceM: Double
        let packageObjectKey: String
        let updatedAtMs: Int64

        enum CodingKeys: String, CodingKey {
            case id, title, mode, lat, lng
            case creatorId = "creator_id"
            case totalDistanceM = "total_distance_m"
            case packageObjectKey = "package_object_key"
            case updatedAtMs = "updated_at_ms"
        }

        var summary: WalkScene? {
            guard !packageObjectKey.isEmpty,
                  (-90...90).contains(lat), (-180...180).contains(lng),
                  totalDistanceM.isFinite, totalDistanceM >= 0 else { return nil }
            return WalkScene(
                id: id.uuidString.lowercased(), title: title, subtitle: creatorId,
                mode: mode, totalDistanceM: totalDistanceM, minPlayers: 1,
                maxPlayers: 1, recommendedTime: "—",
                nodes: [SceneNode(id: "start", name: "起点", lat: lat, lng: lng,
                                  radiusM: 25, role: "")],
                scoreJSONString: "", packageRevision: .init(
                    objectKey: packageObjectKey, updatedAtMs: updatedAtMs))
        }
    }

    private struct DownloadResponse: Decodable {
        let objectKey: String
        let downloadURL: URL

        enum CodingKeys: String, CodingKey {
            case objectKey = "object_key"
            case downloadURL = "download_url"
        }
    }

    private struct SavedScene: Codable {
        let scene: WalkScene
        let archiveId: UUID
    }

    private struct Manifest: Decodable {
        let author: String?
    }

    private struct Score: Decodable {
        struct Meta: Decodable {
            struct Players: Decodable {
                let min: Int?
                let max: Int?
            }

            let players: Players?
            let recommendedTime: String?
            let totalDistanceM: Double?

            enum CodingKeys: String, CodingKey {
                case players
                case recommendedTime = "recommended_time"
                case totalDistanceM = "total_distance_m"
            }
        }

        struct RouteGraph: Decodable {
            struct Node: Decodable {
                let id: String
                let name: String?
                let lat: Double
                let lng: Double
                let radiusM: Double?
                let role: String?

                enum CodingKeys: String, CodingKey {
                    case id, name, lat, lng, role
                    case radiusM = "radius_m"
                }

                func summary() throws -> SceneNode {
                    let radius = radiusM ?? 25
                    guard !id.isEmpty, (-90...90).contains(lat),
                          (-180...180).contains(lng), radius.isFinite, radius > 0
                    else { throw CatalogueError.invalidRoute }
                    return SceneNode(id: id, name: name ?? id, lat: lat, lng: lng,
                                     radiusM: radius, role: role ?? "")
                }
            }

            let nodes: [Node]?
        }

        let meta: Meta?
        let routeGraph: RouteGraph?

        enum CodingKeys: String, CodingKey {
            case meta
            case routeGraph = "route_graph"
        }
    }

    private let baseURL: URL
    private let session: URLSession
    private let fileManager = FileManager.default
    private let decoder = JSONDecoder()

    init(baseURL: URL, session: URLSession = .shared) {
        self.baseURL = baseURL
        self.session = session
    }

    func nearby(at coordinate: GeoCoordinate) async throws -> [WalkScene] {
        let url = try endpoint("api/v1/scenes/nearby", query: [
            URLQueryItem(name: "lat", value: String(coordinate.lat)),
            URLQueryItem(name: "lng", value: String(coordinate.lng)),
            URLQueryItem(name: "radius_m", value: "20000"),
        ])
        let response = try await get(NearbyResponse.self, at: url)
        return response.scenes.compactMap(\.summary)
    }

    func downloadedScenes() throws -> [WalkScene] {
        let root = try offlineDirectory()
        return try fileManager.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)
            .compactMap { file in
                guard file.pathExtension == "json",
                      let id = UUID(uuidString: file.deletingPathExtension().lastPathComponent),
                      let saved = readSavedScene(id: id, in: root) else { return nil }
                return saved.scene
            }
    }

    /// A private, stopped bridge is handed over by the caller. Persist a
    /// revision only after libctune has verified and decoded it successfully.
    func prepare(_ scene: WalkScene, using bridge: EngineBridge) async throws -> WalkScene {
        guard let revision = scene.packageRevision, let id = UUID(uuidString: scene.id)
        else { throw CatalogueError.missingPackage }
        try Task.checkCancellation()
        let root = try offlineDirectory()
        let work = root.appendingPathComponent("prepare-\(UUID().uuidString)", isDirectory: true)
        try fileManager.createDirectory(at: work, withIntermediateDirectories: false)
        defer { try? fileManager.removeItem(at: work) }

        if let saved = readSavedScene(id: id, in: root),
           let savedRevision = saved.scene.packageRevision,
           savedRevision == revision || savedRevision.updatedAtMs > revision.updatedAtMs {
            do {
                try bridge.loadPackage(at: archiveURL(saved.archiveId, in: root),
                                       extractingTo: work.appendingPathComponent("offline", isDirectory: true))
                try Task.checkCancellation()
                return saved.scene
            } catch EngineBridge.EngineError.invalidPackage {
                // A damaged archive can be repaired from the CDN.
            } catch EngineBridge.EngineError.checksumMismatch {
                // Preserve the previous index until replacement succeeds.
            }
            guard savedRevision == revision else { throw CatalogueError.missingPackage }
        }

        let lookup = try endpoint("api/v1/storage/download-url", query: [
            URLQueryItem(name: "object_key", value: revision.objectKey),
        ])
        let download = try await get(DownloadResponse.self, at: lookup)
        guard download.objectKey == revision.objectKey,
              Self.isHTTP(download.downloadURL) else { throw CatalogueError.invalidResponse }
        let request = URLRequest(url: download.downloadURL,
                                 cachePolicy: .reloadIgnoringLocalCacheData,
                                 timeoutInterval: 60)
        let (temporaryFile, response) = try await session.download(for: request)
        defer { try? fileManager.removeItem(at: temporaryFile) }
        try Self.checkResponse(response)
        let size = try temporaryFile.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard size > 0, size <= (1 << 30) else { throw CatalogueError.invalidArchiveSize }
        try Task.checkCancellation()

        let incoming = work.appendingPathComponent("download.ctune")
        try fileManager.moveItem(at: temporaryFile, to: incoming)
        let extracted = work.appendingPathComponent("extracted", isDirectory: true)
        try bridge.loadPackage(at: incoming, extractingTo: extracted)
        let summary = try enriched(scene, in: extracted)
        try Task.checkCancellation()
        try save(summary, id: id, from: incoming, in: root)
        return summary
    }

    private func endpoint(_ path: String, query: [URLQueryItem]) throws -> URL {
        guard var components = URLComponents(url: baseURL.appendingPathComponent(path),
                                             resolvingAgainstBaseURL: false)
        else { throw CatalogueError.invalidURL }
        components.queryItems = query
        // Go's query parser treats a literal plus as a space.
        components.percentEncodedQuery = components.percentEncodedQuery?
            .replacingOccurrences(of: "+", with: "%2B")
        guard let url = components.url, Self.isHTTP(url) else { throw CatalogueError.invalidURL }
        return url
    }

    private func get<T: Decodable>(_ type: T.Type, at url: URL) async throws -> T {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData,
                                 timeoutInterval: 15)
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        let (data, response) = try await session.data(for: request)
        try Self.checkResponse(response)
        return try decoder.decode(type, from: data)
    }

    private static func isHTTP(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased(), url.host != nil,
              url.user == nil, url.password == nil else { return false }
        return scheme == "https" || scheme == "http"
    }

    private static func checkResponse(_ response: URLResponse) throws {
        guard let http = response as? HTTPURLResponse else { throw CatalogueError.invalidResponse }
        guard http.statusCode == 200 else { throw CatalogueError.httpStatus(http.statusCode) }
    }

    private func offlineDirectory() throws -> URL {
        let support = try fileManager.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                          appropriateFor: nil, create: true)
        var root = support.appendingPathComponent("OfflineScenes", isDirectory: true)
        try fileManager.createDirectory(at: root, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try root.setResourceValues(values)
        return root
    }

    private func indexURL(_ id: UUID, in root: URL) -> URL {
        root.appendingPathComponent("\(id.uuidString).json")
    }

    private func archiveURL(_ id: UUID, in root: URL) -> URL {
        root.appendingPathComponent("\(id.uuidString).ctune")
    }

    private func readSavedScene(id: UUID, in root: URL) -> SavedScene? {
        guard let data = try? Data(contentsOf: indexURL(id, in: root)),
              let saved = try? decoder.decode(SavedScene.self, from: data),
              saved.scene.id == id.uuidString.lowercased(), saved.scene.packageRevision != nil,
              fileManager.fileExists(atPath: archiveURL(saved.archiveId, in: root).path)
        else { return nil }
        return saved
    }

    private func save(_ scene: WalkScene, id: UUID, from incoming: URL, in root: URL) throws {
        let previous = readSavedScene(id: id, in: root)
        let saved = SavedScene(scene: scene, archiveId: UUID())
        let archive = archiveURL(saved.archiveId, in: root)
        let data = try JSONEncoder().encode(saved)
        try fileManager.moveItem(at: incoming, to: archive)
        do {
            try data.write(to: indexURL(id, in: root), options: .atomic)
        } catch {
            try? fileManager.removeItem(at: archive)
            throw error
        }
        if let previous {
            try? fileManager.removeItem(at: archiveURL(previous.archiveId, in: root))
        }
    }

    private func enriched(_ summary: WalkScene, in directory: URL) throws -> WalkScene {
        let manifest = try decoder.decode(Manifest.self, from: Data(
            contentsOf: directory.appendingPathComponent("manifest.json")))
        let score = try decoder.decode(Score.self, from: Data(
            contentsOf: directory.appendingPathComponent("score.json")))
        let nodes = try (score.routeGraph?.nodes ?? []).map { try $0.summary() }
        guard Set(nodes.map(\.id)).count == nodes.count else { throw CatalogueError.invalidRoute }
        var result = summary
        if let author = manifest.author, !author.isEmpty { result.subtitle = author }
        if !nodes.isEmpty { result.nodes = nodes }
        if let distance = score.meta?.totalDistanceM, distance.isFinite, distance >= 0 {
            result.totalDistanceM = distance
        }
        result.minPlayers = max(1, score.meta?.players?.min ?? 1)
        result.maxPlayers = max(result.minPlayers, score.meta?.players?.max ?? result.minPlayers)
        if let time = score.meta?.recommendedTime, !time.isEmpty { result.recommendedTime = time }
        return result
    }
}
