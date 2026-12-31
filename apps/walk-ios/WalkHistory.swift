import Foundation

/// A bounded prefix of accepted scheduler actions, independent of the replay inputs.
struct WalkTriggerHistory: Codable, Equatable, Sendable {
    static let capacity = 64

    enum Kind: Int32, Codable, Sendable {
        case enter = 1
        case exit = 2
        case routeProgress = 3
        case rendezvous = 4
    }

    struct Event: Codable, Equatable, Sendable {
        let barIndex: Int64
        let kind: Kind
        let flags: Int32
    }

    let total: Int64
    let events: [Event]

    /// Apply the same invariants to the engine snapshot and to local JSON.
    init?(total: Int64, events: [Event]) {
        guard total >= 0, Int64(events.count) == min(total, Int64(Self.capacity)) else { return nil }
        var previousBar: Int64 = 0
        for event in events {
            guard event.barIndex >= previousBar,
                  event.flags & ~0x3f == 0, event.flags & 0x07 != 0 else { return nil }
            previousBar = event.barIndex
        }
        self.total = total
        self.events = events
    }

    private enum CodingKeys: String, CodingKey { case total, events }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        let total = try values.decode(Int64.self, forKey: .total)
        var entries = try values.nestedUnkeyedContainer(forKey: .events)
        // Never decode an unbounded array and then truncate it. Throwing here
        // leaves the store read-only instead of rewriting a damaged record.
        var events: [Event] = []
        while !entries.isAtEnd {
            guard events.count < Self.capacity else {
                throw DecodingError.dataCorruptedError(in: entries, debugDescription: "Too many triggers")
            }
            events.append(try entries.decode(Event.self))
        }
        guard let history = Self(total: total, events: events) else {
            throw DecodingError.dataCorruptedError(forKey: .events, in: values,
                                                    debugDescription: "Invalid trigger history")
        }
        self = history
    }
}

/// A privacy-preserving summary only: never persist coordinates or location samples.
struct WalkHistoryRecord: Codable, Identifiable, Equatable, Sendable {
    enum ExportStatus: String, Codable, Sendable {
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
    let triggerHistory: WalkTriggerHistory?
    var exportFileName: String?
    var exportStatus: ExportStatus

    init(id: UUID = UUID(), startedAt: Date, endedAt: Date,
         sceneTitle: String, sceneId: String, distanceM: Double,
         outcome: String, eventCount: Int,
         triggerHistory: WalkTriggerHistory? = nil,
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
        self.triggerHistory = triggerHistory
        self.exportFileName = exportFileName
        self.exportStatus = exportStatus
    }

    private enum CodingKeys: String, CodingKey {
        case id, startedAt, endedAt, sceneTitle, sceneId, distanceM
        case outcome, eventCount, triggerHistory, exportFileName, exportStatus
    }

    /// Keep defaults for missing fields in older records, but reject malformed values.
    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        let id = try values.decodeIfPresent(UUID.self, forKey: .id)
        let startedAt = try values.decodeIfPresent(Date.self, forKey: .startedAt)
        let endedAt = try values.decodeIfPresent(Date.self, forKey: .endedAt)
        let sceneTitle = try values.decodeIfPresent(String.self, forKey: .sceneTitle)
        let sceneId = try values.decodeIfPresent(String.self, forKey: .sceneId)
        guard values.allKeys.contains(where: { $0 != .triggerHistory }) else {
            throw DecodingError.dataCorrupted(.init(
                codingPath: decoder.codingPath, debugDescription: "Empty walk record"))
        }
        let exportStatus = try values.decodeIfPresent(String.self, forKey: .exportStatus)
        self.init(
            id: id ?? UUID(), startedAt: startedAt ?? .distantPast,
            endedAt: endedAt ?? .distantPast, sceneTitle: sceneTitle ?? "未知作品",
            sceneId: sceneId ?? "",
            distanceM: try values.decodeIfPresent(Double.self, forKey: .distanceM) ?? 0,
            outcome: try values.decodeIfPresent(String.self, forKey: .outcome) ?? "unverified",
            eventCount: try values.decodeIfPresent(Int.self, forKey: .eventCount) ?? 0,
            triggerHistory: values.contains(.triggerHistory)
                ? try values.decode(WalkTriggerHistory.self, forKey: .triggerHistory) : nil,
            exportFileName: try values.decodeIfPresent(String.self, forKey: .exportFileName),
            exportStatus: exportStatus.flatMap { ExportStatus(rawValue: $0) } ?? .notRequested)
    }
}

/// Owns the canonical records and all history I/O on one serial background queue.
final class WalkHistoryStore: @unchecked Sendable {
    static let shared = WalkHistoryStore()
    private static let capacity = 100

    enum Status: Equatable, Sendable {
        case loading
        case available
        case partialRead
        case readFailed
        case saveFailed
    }

    struct Snapshot: Sendable {
        var records: [WalkHistoryRecord] = []
        var status: Status = .loading
    }

    enum DeletionResult: Sendable {
        case success
        case readFailed
        case saveFailed
    }

    typealias Completion = @MainActor @Sendable (Snapshot) -> Void

    private let queue = DispatchQueue(label: "chartune.walk.history", qos: .utility)
    // Queue-confined. A partial or failed read never grants write access.
    private var snapshot = Snapshot()
    private var writableURL: URL?

    private init() {}

    func load(completion: @escaping Completion) {
        enqueue(completion: completion)
    }

    func insert(_ record: WalkHistoryRecord, completion: @escaping Completion) {
        enqueue({ records in
            records.insert(record, at: 0)
            return true
        }, completion: completion)
    }

    func delete(id: UUID, completion: @escaping @MainActor @Sendable (Snapshot, DeletionResult) -> Void) {
        queue.async {
            self.loadIfNeeded()
            let result = self.deleteLoadedRecord(id: id)
            let snapshot = self.snapshot
            DispatchQueue.main.async { completion(snapshot, result) }
        }
    }

    func updateExport(id: UUID, fileName: String?, status: WalkHistoryRecord.ExportStatus,
                      completion: @escaping Completion) {
        enqueue({ records in
            // Export callbacks update existing records only; never reinsert a deleted one.
            guard let index = records.firstIndex(where: { $0.id == id }) else { return false }
            records[index].exportFileName = fileName
            records[index].exportStatus = status
            return true
        }, completion: completion)
    }

    func discardReadyExport(at url: URL, id: UUID?, completion: @escaping Completion) {
        enqueue({ records in
            let removed = Self.removeTemporaryFile(at: url)
            guard let id, let index = records.firstIndex(where: { $0.id == id }) else { return false }
            records[index].exportStatus = removed ? .expired : .failed
            return true
        }, completion: completion)
    }

    func removeTemporaryExport(at url: URL) {
        queue.async { _ = Self.removeTemporaryFile(at: url) }
    }

    // Submit mutations, not UI snapshots. Both disk writes and main-queue
    // deliveries follow submission order, even while the initial read is pending.
    private func enqueue(_ change: (@Sendable (inout [WalkHistoryRecord]) -> Bool)? = nil,
                         completion: @escaping Completion) {
        queue.async {
            self.loadIfNeeded()
            if let change, change(&self.snapshot.records) {
                self.snapshot.records = Self.bounded(self.snapshot.records)
                if let url = self.writableURL {
                    do {
                        try self.save(self.snapshot.records, to: url)
                        self.snapshot.status = .available
                    } catch {
                        // Retain every in-memory update for the next save attempt.
                        self.snapshot.status = .saveFailed
                    }
                }
            }
            let result = self.snapshot
            DispatchQueue.main.async { completion(result) }
        }
    }

    private func deleteLoadedRecord(id: UUID) -> DeletionResult {
        guard let url = writableURL else { return .readFailed }
        var records = snapshot.records
        records.removeAll { $0.id == id }
        // After a failed save, even an ID evicted from memory may still be on disk.
        if records.count == snapshot.records.count && snapshot.status == .available {
            return .success
        }
        do {
            try save(records, to: url)
        } catch {
            // Unlike ordinary updates, a failed deletion must not be retried by a later save.
            return .saveFailed
        }
        snapshot = Snapshot(records: records, status: .available)
        return .success
    }

    private func loadIfNeeded() {
        guard case .loading = snapshot.status else { return }
        do {
            guard let support = FileManager.default.urls(
                for: .applicationSupportDirectory, in: .userDomainMask).first
            else { throw CocoaError(.fileReadUnknown) }
            let url = support.appendingPathComponent("ChartuneWalk", isDirectory: true)
                .appendingPathComponent("walk-history.json")
            let loaded = try Self.read(from: url)
            snapshot.records = loaded.records
            if loaded.complete {
                writableURL = url
                snapshot.status = .available
            } else {
                snapshot.status = .partialRead
            }
        } catch {
            // Never replace an unreadable history with an empty list or session-only records.
            snapshot.status = .readFailed
        }
    }

    private struct LossyRecords: Decodable {
        let records: [WalkHistoryRecord]
        let complete: Bool

        init(from decoder: Decoder) throws {
            var entries = try decoder.unkeyedContainer()
            let isEmpty = entries.isAtEnd
            var valid: [WalkHistoryRecord] = []
            var seen: Set<UUID> = []
            var skipped = false
            // The writer stores newest first. Bound the number of attempted
            // records too, including malformed ones and their trigger lists.
            while !entries.isAtEnd && entries.currentIndex < WalkHistoryStore.capacity {
                if try entries.decodeNil() {
                    skipped = true
                    continue
                }
                // Consume exactly one entry before decoding its fields.
                let entry = try entries.superDecoder()
                if let record = try? WalkHistoryRecord(from: entry), seen.insert(record.id).inserted {
                    valid.append(record)
                } else {
                    skipped = true
                }
            }
            guard isEmpty || !valid.isEmpty else { throw CocoaError(.fileReadCorruptFile) }
            records = valid
            complete = !skipped && entries.isAtEnd
        }
    }

    private static func read(from url: URL) throws -> (records: [WalkHistoryRecord], complete: Bool) {
        let data: Data
        do {
            data = try Data(contentsOf: url)
        } catch let error as CocoaError where isMissingFile(error) {
            return ([], true)
        }
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .millisecondsSince1970
        let decoded = try decoder.decode(LossyRecords.self, from: data)
        let records = decoded.records.map { entry -> WalkHistoryRecord in
            var record = entry
            if record.exportStatus == .rendering {
                record.exportStatus = .failed
            } else if record.exportStatus == .ready {
                // WAVs are temporary, not a durable part of history across launches.
                record.exportStatus = .expired
            }
            return record
        }
        return (bounded(records), decoded.complete)
    }

    private func save(_ records: [WalkHistoryRecord], to url: URL) throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(),
                                                withIntermediateDirectories: true)
        let encoder = JSONEncoder()
        encoder.dateEncodingStrategy = .millisecondsSince1970
        encoder.outputFormatting = [.sortedKeys]
        try encoder.encode(records).write(to: url, options: .atomic)
    }

    private static func bounded(_ records: [WalkHistoryRecord]) -> [WalkHistoryRecord] {
        Array(records.sorted { $0.endedAt > $1.endedAt }.prefix(capacity))
    }

    private static func removeTemporaryFile(at url: URL) -> Bool {
        do {
            try FileManager.default.removeItem(at: url)
            return true
        } catch let error as CocoaError where isMissingFile(error) {
            return true
        } catch {
            return false
        }
    }

    private static func isMissingFile(_ error: CocoaError) -> Bool {
        error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile
    }
}
