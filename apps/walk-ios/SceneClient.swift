import Foundation

/// Owns the app's offline catalogue and disk I/O. Network, unpacking and
/// stem decoding stay off the UI actor.
actor SceneClient {
    struct PreparedScene: Sendable {
        let scene: WalkScene
        let arrivalRoute: ArrivalRoute?
    }

    private enum CatalogueError: LocalizedError {
        case invalidURL
        case invalidResponse
        case httpStatus(Int)
        case missingPackage
        case missingLocalPackage
        case missingCachedPackage
        case invalidLocalFile
        case invalidArchiveSize
        case invalidRoute

        var errorDescription: String? {
            switch self {
            case .invalidURL: return "作品服务地址无效"
            case .invalidResponse: return "作品服务返回的数据无效"
            case .httpStatus(let code): return "作品下载返回 HTTP \(code)"
            case .missingPackage: return "作品没有可下载的离线包"
            case .missingLocalPackage: return "本地离线包已丢失，请从文件重新导入"
            case .missingCachedPackage: return "本机没有可读取的离线包，请重新下载"
            case .invalidLocalFile: return "请选择一个 .ctune 文件"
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
        let mode: String?
    }

    private struct LocalMetadata: Decodable {
        let title: String?
        let mode: String?
    }

    private struct Score: Decodable {
        struct Meta: Decodable {
            struct Players: Decodable {
                let min: Int?
                let max: Int?
            }

            let players: Players?
            let mode: String?
            let recommendedTime: String?
            let totalDistanceM: Double?

            enum CodingKeys: String, CodingKey {
                case players, mode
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

            let nodes: [SceneNode]
            let preview: OfflineRoutePreview
            // An unsupported topology is not a package load failure.
            let edges: [ArrivalRoute.Edge]?
            private enum CodingKeys: String, CodingKey { case nodes, edges }

            init(from decoder: Decoder) throws {
                let container = try decoder.container(keyedBy: CodingKeys.self)
                nodes = try (container.decodeIfPresent([Node].self, forKey: .nodes) ?? []).map { try $0.summary() }
                edges = try? container.decode([ArrivalRoute.Edge].self, forKey: .edges)
                // Branches, loops and disconnected edges can be drawn even when
                // they cannot establish a walk's start or prove completion.
                let edgeSource = container.contains(.edges) ? try container.superDecoder(forKey: .edges) : nil
                preview = OfflineRoute.read(nodes: nodes, edges: edgeSource)
            }
        }

        let meta: Meta?
        let routeGraph: RouteGraph?

        func route() -> (nodes: [SceneNode], arrival: ArrivalRoute?) {
            let nodes = routeGraph?.nodes ?? []
            let arrival = (routeGraph?.edges).flatMap { ArrivalRoute(nodes: nodes, edges: $0) }
            return (arrival?.orderedNodes ?? nodes, arrival)
        }

        func preview(manifestMode: String?) -> OfflineRoutePreview {
            if meta?.mode == SceneMode.relocatable.rawValue || manifestMode == SceneMode.relocatable.rawValue {
                return .unavailable(.needsPlacement)
            }
            return routeGraph?.preview ?? .unavailable(.noEdges)
        }

        func navigationStart(nodes: [SceneNode], arrival: ArrivalRoute?, manifestMode: String?) -> GeoCoordinate? {
            let modes = [meta?.mode, manifestMode].compactMap { $0 }.filter {
                !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            }
            guard !modes.isEmpty, modes.allSatisfy({ $0 == SceneMode.siteSpecific.rawValue }),
                  nodes.allSatisfy({ !$0.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }),
                  Set(nodes.map(\.id)).count == nodes.count else { return nil }
            let declared = nodes.filter { $0.role == "start" || $0.role == "entry" }
            guard declared.count <= 1 else { return nil }
            let pathStart = arrival?.orderedNodes.first
            if let explicit = declared.first, let pathStart, explicit.id != pathStart.id { return nil }
            return (declared.first ?? pathStart)?.coordinate
        }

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

    static func embeddedArrivalRoute(scoreJSON: String) -> ArrivalRoute? {
        guard let score = try? JSONDecoder().decode(Score.self, from: Data(scoreJSON.utf8))
        else { return nil }
        return score.route().arrival
    }

    static func embeddedPreview(scoreJSON: String) -> (start: GeoCoordinate?, route: OfflineRoutePreview) {
        guard let score = try? JSONDecoder().decode(Score.self, from: Data(scoreJSON.utf8))
        else { return (nil, .unavailable(.invalidGraph)) }
        let route = score.route()
        let start = score.navigationStart(nodes: route.nodes, arrival: route.arrival, manifestMode: nil)
        return (start, score.preview(manifestMode: nil))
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
                guard file.pathExtension == "json" else { return nil }
                let key = file.deletingPathExtension().lastPathComponent
                let local = key.hasPrefix(WalkScene.localImportPrefix)
                let rawId = local ? String(key.dropFirst(WalkScene.localImportPrefix.count)) : key
                guard let id = UUID(uuidString: rawId),
                      let saved = readSavedScene(id: id, in: root, local: local) else { return nil }
                return saved.scene
            }
    }

    /// Keep a private copy; the selected URL is needed only during this import.
    func importPackage(at source: URL) throws -> WalkScene {
        guard source.isFileURL, source.pathExtension.lowercased() == "ctune"
        else { throw CatalogueError.invalidLocalFile }
        try Task.checkCancellation()
        let root = try offlineDirectory()
        let work = try makeWorkDirectory(in: root)
        defer { try? fileManager.removeItem(at: work) }
        let incoming = work.appendingPathComponent("import.ctune")
        try Self.copySelectedFile(from: source, to: incoming)
        try Self.checkArchiveFile(incoming)
        try Task.checkCancellation()

        let bridge = try EngineBridge()
        let extracted = work.appendingPathComponent("extracted", isDirectory: true)
        try bridge.loadPackage(at: incoming, extractingTo: extracted)
        try Task.checkCancellation()
        let metadata = try decoder.decode(LocalMetadata.self, from: Data(
            contentsOf: extracted.appendingPathComponent("manifest.json")))
        let title = metadata.title?.trimmingCharacters(in: .whitespacesAndNewlines)
        // Never use a package-supplied ID as a catalogue key or server scene ID.
        let id = UUID()
        let summary = WalkScene(
            id: Self.sceneID(id, local: true),
            title: title.flatMap { $0.isEmpty ? nil : $0 }
                ?? source.deletingPathExtension().lastPathComponent,
            subtitle: "本地导入", mode: metadata.mode.flatMap { SceneMode(rawValue: $0) } ?? .siteSpecific,
            totalDistanceM: 0, minPlayers: 1, maxPlayers: 1, recommendedTime: "—",
            nodes: [], scoreJSONString: "")
        let prepared = try enriched(summary, in: extracted)
        try Task.checkCancellation()
        try save(prepared.scene, id: id, from: incoming, in: root)
        return prepared.scene
    }

    private static func copySelectedFile(from source: URL, to destination: URL) throws {
        let scoped = source.startAccessingSecurityScopedResource()
        defer { if scoped { source.stopAccessingSecurityScopedResource() } }
        // Coordinate the read so a Files provider can materialize the document.
        var coordinationError: NSError?
        var copyError: Error?
        NSFileCoordinator().coordinate(readingItemAt: source, options: [],
                                       error: &coordinationError) { readable in
            do {
                try Self.checkArchiveFile(readable)
                try Task.checkCancellation()
                try FileManager.default.copyItem(at: readable, to: destination)
            } catch {
                copyError = error
            }
        }
        if let coordinationError { throw coordinationError }
        if let copyError { throw copyError }
    }

    private static func checkArchiveFile(_ file: URL) throws {
        let values = try file.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
        guard values.isRegularFile == true else { throw CatalogueError.invalidLocalFile }
        let size = values.fileSize ?? 0
        guard size > 0, size <= (1 << 30) else { throw CatalogueError.invalidArchiveSize }
    }

    /// A private, stopped bridge is handed over by the caller. Persist a
    /// revision only after libctune has verified and decoded it successfully.
    func prepare(_ scene: WalkScene, using bridge: EngineBridge,
                 cachedOnly: Bool = false) async throws -> PreparedScene {
        try Task.checkCancellation()
        let root = try offlineDirectory()
        let work = try makeWorkDirectory(in: root)
        defer { try? fileManager.removeItem(at: work) }
        let extracted = work.appendingPathComponent("extracted", isDirectory: true)

        if scene.isLocalImport {
            let rawId = String(scene.id.dropFirst(WalkScene.localImportPrefix.count))
            guard let id = UUID(uuidString: rawId),
                  let saved = readSavedScene(id: id, in: root, local: true)
            else { throw CatalogueError.missingLocalPackage }
            return try loadSaved(saved, id: id, in: root, using: bridge, extractingTo: extracted)
        }

        guard let revision = scene.packageRevision, let id = UUID(uuidString: scene.id)
        else { throw CatalogueError.missingPackage }
        if let saved = readSavedScene(id: id, in: root),
           let savedRevision = saved.scene.packageRevision,
           cachedOnly || savedRevision == revision || savedRevision.updatedAtMs > revision.updatedAtMs {
            do {
                return try loadSaved(saved, id: id, in: root, using: bridge, extractingTo: extracted)
            } catch EngineBridge.EngineError.invalidPackage where !cachedOnly {
                // A damaged archive can be repaired from the CDN.
            } catch EngineBridge.EngineError.checksumMismatch where !cachedOnly {
                // Preserve the previous index until replacement succeeds.
            }
            guard savedRevision == revision else { throw CatalogueError.missingPackage }
        }

        guard !cachedOnly else { throw CatalogueError.missingCachedPackage }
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
        try bridge.loadPackage(at: incoming, extractingTo: extracted)
        let prepared = try enriched(scene, in: extracted)
        try Task.checkCancellation()
        try save(prepared.scene, id: id, from: incoming, in: root)
        return prepared
    }

    private func loadSaved(_ saved: SavedScene, id: UUID, in root: URL, using bridge: EngineBridge,
                           extractingTo directory: URL) throws -> PreparedScene {
        try bridge.loadPackage(at: archiveURL(saved.archiveId, in: root), extractingTo: directory)
        try Task.checkCancellation()
        let prepared = try enriched(saved.scene, in: directory)
        try Task.checkCancellation()
        if saved.scene.offlineRoute == nil || saved.scene.checkedNavigationStart != true {
            // Backfill only the index for this archive. Cache write failure must
            // not prevent playback of a verified package.
            let updated = SavedScene(scene: prepared.scene, archiveId: saved.archiveId)
            let url = indexURL(id, in: root, local: saved.scene.isLocalImport)
            try? JSONEncoder().encode(updated).write(to: url, options: .atomic)
        }
        return prepared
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

    private func makeWorkDirectory(in root: URL) throws -> URL {
        let work = root.appendingPathComponent("prepare-\(UUID().uuidString)", isDirectory: true)
        try fileManager.createDirectory(at: work, withIntermediateDirectories: false)
        return work
    }

    private static func sceneID(_ id: UUID, local: Bool) -> String {
        (local ? WalkScene.localImportPrefix : "") + id.uuidString.lowercased()
    }

    private func indexURL(_ id: UUID, in root: URL, local: Bool) -> URL {
        // Keep existing server index filenames; imports have their own namespace.
        let key = (local ? WalkScene.localImportPrefix : "") + id.uuidString
        return root.appendingPathComponent("\(key).json")
    }

    private func archiveURL(_ id: UUID, in root: URL) -> URL {
        root.appendingPathComponent("\(id.uuidString).ctune")
    }

    private func readSavedScene(id: UUID, in root: URL, local: Bool = false) -> SavedScene? {
        guard let data = try? Data(contentsOf: indexURL(id, in: root, local: local)),
              let saved = try? decoder.decode(SavedScene.self, from: data),
              saved.scene.id == Self.sceneID(id, local: local), saved.scene.hasPackage,
              fileManager.fileExists(atPath: archiveURL(saved.archiveId, in: root).path)
        else { return nil }
        return saved
    }

    private func save(_ scene: WalkScene, id: UUID, from incoming: URL, in root: URL) throws {
        let local = scene.isLocalImport
        let previous = readSavedScene(id: id, in: root, local: local)
        let saved = SavedScene(scene: scene, archiveId: UUID())
        let archive = archiveURL(saved.archiveId, in: root)
        let data = try JSONEncoder().encode(saved)
        try fileManager.moveItem(at: incoming, to: archive)
        do {
            try data.write(to: indexURL(id, in: root, local: local), options: .atomic)
        } catch {
            try? fileManager.removeItem(at: archive)
            throw error
        }
        if let previous {
            try? fileManager.removeItem(at: archiveURL(previous.archiveId, in: root))
        }
    }

    private func enriched(_ summary: WalkScene, in directory: URL) throws -> PreparedScene {
        let manifest = try decoder.decode(Manifest.self, from: Data(
            contentsOf: directory.appendingPathComponent("manifest.json")))
        let score = try decoder.decode(Score.self, from: Data(
            contentsOf: directory.appendingPathComponent("score.json")))
        // Preview/cache nodes never establish arrival. Use only this extracted score.
        let (nodes, arrivalRoute) = score.route()
        if nodes.isEmpty {
            if summary.isLocalImport { throw CatalogueError.invalidRoute }
        } else {
            guard Set(nodes.map(\.id)).count == nodes.count else {
                throw CatalogueError.invalidRoute
            }
        }
        var result = summary
        result.offlineRoute = score.preview(manifestMode: manifest.mode)
        result.checkedNavigationStart = true
        result.navigationStart = score.navigationStart(nodes: nodes, arrival: arrivalRoute, manifestMode: manifest.mode)
        if let author = manifest.author, !author.isEmpty { result.subtitle = author }
        if !nodes.isEmpty { result.nodes = nodes }
        if let distance = score.meta?.totalDistanceM, distance.isFinite, distance >= 0 {
            result.totalDistanceM = distance
        }
        if summary.isLocalImport {
            // A locally imported package has no room/sync lifecycle in Walk.
            result.minPlayers = 1
            result.maxPlayers = 1
        } else {
            result.minPlayers = max(1, score.meta?.players?.min ?? 1)
            result.maxPlayers = max(result.minPlayers, score.meta?.players?.max ?? result.minPlayers)
        }
        if let time = score.meta?.recommendedTime, !time.isEmpty { result.recommendedTime = time }
        return PreparedScene(scene: result, arrivalRoute: arrivalRoute)
    }
}
