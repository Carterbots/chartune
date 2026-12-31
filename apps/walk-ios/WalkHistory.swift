import Foundation

/// A privacy-preserving summary only: never persist coordinates or location samples.
struct WalkHistoryRecord: Codable, Identifiable, Equatable {
    enum ExportStatus: String, Codable {
        case notRequested
        case rendering
        case ready
        case unavailable
        case failed
        case expired
    }

    let id: UUID
    let startedAt: Date
    var endedAt: Date
    let sceneTitle: String
    let sceneId: String
    var distanceM: Double
    let outcome: String
    let eventCount: Int
    var exportFileName: String?
    var exportStatus: ExportStatus

    init(id: UUID = UUID(), startedAt: Date, endedAt: Date,
         sceneTitle: String, sceneId: String, distanceM: Double,
         outcome: String, eventCount: Int,
         exportFileName: String? = nil,
         exportStatus: ExportStatus = .notRequested) {
        self.id = id
        self.startedAt = startedAt
        self.endedAt = endedAt
        self.sceneTitle = sceneTitle
        self.sceneId = sceneId
        self.distanceM = distanceM.isFinite ? max(0, distanceM) : 0
        self.outcome = outcome
        self.eventCount = max(0, eventCount)
        self.exportFileName = exportFileName
        self.exportStatus = exportStatus
    }

    private enum CodingKeys: String, CodingKey {
        case id, startedAt, endedAt, sceneTitle, sceneId, distanceM
        case outcome, eventCount, exportFileName, exportStatus
    }

    /// Missing fields in older/future partial records use safe defaults.
    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        self.init(
            id: (try? values.decode(UUID.self, forKey: .id)) ?? UUID(),
            startedAt: (try? values.decode(Date.self, forKey: .startedAt)) ?? .distantPast,
            endedAt: (try? values.decode(Date.self, forKey: .endedAt)) ?? .distantPast,
            sceneTitle: (try? values.decode(String.self, forKey: .sceneTitle)) ?? "未知作品",
            sceneId: (try? values.decode(String.self, forKey: .sceneId)) ?? "",
            distanceM: (try? values.decode(Double.self, forKey: .distanceM)) ?? 0,
            outcome: (try? values.decode(String.self, forKey: .outcome)) ?? "unverified",
            eventCount: (try? values.decode(Int.self, forKey: .eventCount)) ?? 0,
            exportFileName: try? values.decode(String.self, forKey: .exportFileName),
            exportStatus: (try? values.decode(ExportStatus.self, forKey: .exportStatus)) ?? .notRequested)
    }
}

/// Atomic, bounded JSON persistence in the app-private Application Support directory.
struct WalkHistoryStore {
    static let capacity = 100
    private let fileURL: URL

    init(fileManager: FileManager = .default) throws {
        let directory = try fileManager.url(
            for: .applicationSupportDirectory, in: .userDomainMask,
            appropriateFor: nil, create: true)
            .appendingPathComponent("ChartuneWalk", isDirectory: true)
        try fileManager.createDirectory(at: directory, withIntermediateDirectories: true)
        fileURL = directory.appendingPathComponent("walk-history.json")
    }

    func load() -> [WalkHistoryRecord] {
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .millisecondsSince1970
        guard let data = try? Data(contentsOf: fileURL),
              let decoded = try? decoder.decode([WalkHistoryRecord].self, from: data)
        else { return [] }
        let records = decoded.map { record -> WalkHistoryRecord in
            var recovered = record
            if recovered.exportStatus == .rendering {
                recovered.exportStatus = .failed
            } else if recovered.exportStatus == .ready {
                // WAVs live in the temporary directory, so a prior export is not durable.
                recovered.exportStatus = .expired
            }
            return recovered
        }
        return Array(records.sorted { $0.endedAt > $1.endedAt }.prefix(Self.capacity))
    }

    func save(_ records: [WalkHistoryRecord]) throws {
        let bounded = Array(records.sorted { $0.endedAt > $1.endedAt }.prefix(Self.capacity))
        let encoder = JSONEncoder()
        encoder.dateEncodingStrategy = .millisecondsSince1970
        encoder.outputFormatting = [.sortedKeys]
        try encoder.encode(bounded).write(to: fileURL, options: .atomic)
    }
}
