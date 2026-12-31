import Combine
import Foundation

/// Light UGC flow state: template -> route (walked track or
/// start/end points) -> marks -> generated score draft -> local
/// audition with a virtual walker -> submit through the storage
/// presign endpoint. Drafts persist in Documents/ugc/<draft id>/
/// (score.json + draft.json + mark media).
@MainActor
final class UGCViewModel: ObservableObject {
    enum RouteMode: String, CaseIterable {
        case track
        case endpoints

        var displayName: String {
            switch self {
            case .track: return "走一遍录轨迹"
            case .endpoints: return "选起终点"
            }
        }
    }

    @Published var title: String = ""
    @Published var template: SongTemplate = SongTemplate.catalogue[0]
    @Published var routeMode: RouteMode = .track
    @Published private(set) var isRecordingTrack = false
    @Published private(set) var track: [TrackPoint] = []
    @Published private(set) var trackDistanceM: Double = 0
    @Published private(set) var startPoint: GeoCoordinate?
    @Published private(set) var endPoint: GeoCoordinate?
    @Published private(set) var marks: [RouteMark] = []
    @Published private(set) var draft: UGCDraft?
    @Published private(set) var draftNodes: [SceneNode] = []
    @Published private(set) var savedDrafts: [UGCDraft] = []
    @Published private(set) var isAuditioning = false
    @Published private(set) var auditionDistanceM: Double = 0
    @Published var auditionSpeedMultiplier: Double = 10
    @Published private(set) var submittingDraftID: String?
    @Published private(set) var submissionErrors: [String: String] = [:]
    @Published var submissionToken: String
    @Published private(set) var isRequestingVoicePermission = false
    @Published private(set) var isRecordingVoiceMark = false
    @Published var errorMessage: String?
    @Published var statusMessage: String?

    let voiceRecorder = EchoRecorder()

    private var voiceStartTask: Task<Void, Never>?
    private let locationManager: LocationManager
    private let apiBaseURL: URL
    private var locationCancellable: AnyCancellable?
    private var auditionEngine: EngineBridge?
    private var auditionTimer: Timer?
    private var pendingMarkMedia: [String: URL] = [:]
    private var cancellables: Set<AnyCancellable> = []

    init(config: AppConfig, locationManager: LocationManager) {
        self.locationManager = locationManager
        apiBaseURL = config.apiBaseURL
        submissionToken = config.authToken
        voiceRecorder.onAutoStop = { [weak self] fileURL, _ in
            self?.finishVoiceMark(fileURL: fileURL)
        }
        voiceRecorder.onFailure = { [weak self] error in
            self?.cancelVoiceMark()
            self?.errorMessage = error.localizedDescription
        }
        voiceRecorder.objectWillChange
            .sink { [weak self] _ in self?.objectWillChange.send() }
            .store(in: &cancellables)
        savedDrafts = Self.loadSavedDrafts()
    }

    var currentCoordinate: GeoCoordinate? {
        guard let sample = locationManager.lastSample, let capturedAt = sample.fixInstant,
              capturedAt.duration(to: ContinuousClock().now) <= .seconds(15) else { return nil }
        return sample.coordinate
    }

    /// The route that generation will use, per the chosen mode.
    var effectiveTrack: [TrackPoint] {
        switch routeMode {
        case .track:
            return track
        case .endpoints:
            guard let startPoint, let endPoint else { return [] }
            return Self.interpolate(start: startPoint, end: endPoint)
        }
    }

    var effectiveDistanceM: Double {
        ScoreDraftGenerator.trackDistance(effectiveTrack)
    }

    var canGenerate: Bool {
        effectiveTrack.count >= 2 && effectiveDistanceM >= 50
            && !isRecordingTrack
    }

    // MARK: - Route recording

    func beginAuthoring() {
        if locationManager.purpose == .discovery { locationManager.start(.authoring) }
    }

    func endAuthoring() {
        stopTrackRecording()
        if locationManager.purpose == .authoring { locationManager.start(.discovery) }
    }

    func startTrackRecording() {
        guard !isRecordingTrack, locationManager.purpose == .authoring else { return }
        guard locationManager.isAuthorized else {
            locationManager.requestAuthorization()
            errorMessage = "请先授权定位，再开始录轨"
            return
        }
        track = []
        marks = []
        trackDistanceM = 0
        draft = nil
        draftNodes = []
        isRecordingTrack = true
        locationManager.start(.recording)
        locationCancellable = locationManager.$lastSample
            .compactMap { $0 }
            .sink { [weak self] sample in
                MainActor.assumeIsolated { self?.appendTrackPoint(sample) }
            }
    }

    func stopTrackRecording() {
        isRecordingTrack = false
        locationCancellable?.cancel()
        locationCancellable = nil
        if locationManager.purpose == .recording { locationManager.start(.authoring) }
    }

    private func appendTrackPoint(_ sample: LocationSample) {
        guard isRecordingTrack else { return }
        let point = TrackPoint(lat: sample.coordinate.lat,
                               lng: sample.coordinate.lng,
                               timestampMs: sample.timestampUtcMs)
        if let last = track.last {
            let step = last.coordinate.distanceMeters(
                to: point.coordinate)
            // 5 m sampling keeps the polyline faithful without
            // storing GPS jitter; 100 m steps are teleports.
            guard step >= 5, step < 100 else { return }
            trackDistanceM += step
        }
        track.append(point)
    }

    func setStartPoint() {
        startPoint = currentCoordinate
        if startPoint == nil {
            errorMessage = "还没有定位，请稍等或允许定位权限"
        }
    }

    func setEndPoint() {
        endPoint = currentCoordinate
        if endPoint == nil {
            errorMessage = "还没有定位，请稍等或允许定位权限"
        }
    }

    /// Straight-line route between the chosen endpoints, sampled
    /// every ~25 m so node spacing and audition behave the same as
    /// a walked track. (Road-network snapping needs a routing
    /// service the SPEC does not lock yet.)
    private static func interpolate(start: GeoCoordinate,
                                    end: GeoCoordinate) -> [TrackPoint] {
        let distance = start.distanceMeters(to: end)
        let steps = max(2, Int(distance / 25))
        let nowMs = Int64.nowUtcMs
        return (0...steps).map { index in
            let t = Double(index) / Double(steps)
            return TrackPoint(
                lat: start.lat + (end.lat - start.lat) * t,
                lng: start.lng + (end.lng - start.lng) * t,
                timestampMs: nowMs + Int64(Double(index) * 18_000))
        }
    }

    // MARK: - Marks

    func addEmotionMark(note: String) {
        addMark(kind: .emotion, note: note, mediaFileName: nil)
    }

    func startVoiceMark() {
        guard !isRecordingVoiceMark, voiceStartTask == nil else { return }
        isRequestingVoicePermission = true
        voiceStartTask = Task { @MainActor [weak self] in
            do {
                try await EchoAudioSession.requireMicrophonePermission()
                guard !Task.isCancelled, let self else { return }
                self.stopAudition()
                try self.voiceRecorder.startAuthorizedRecording(engineRunning: false)
                self.voiceStartTask = nil
                self.isRequestingVoicePermission = false
                self.isRecordingVoiceMark = true
            } catch {
                guard !Task.isCancelled else { return }
                self?.cancelVoiceMark()
                self?.errorMessage = error.localizedDescription
            }
        }
    }

    func cancelVoiceMark() {
        voiceStartTask?.cancel()
        voiceStartTask = nil
        isRequestingVoicePermission = false
        guard isRecordingVoiceMark else { return }
        voiceRecorder.cancel()
        isRecordingVoiceMark = false
        EchoAudioSession.endRecording(engineRunning: false)
    }

    func stopVoiceMark() {
        guard isRecordingVoiceMark else { return }
        isRecordingVoiceMark = false
        do {
            let take = try voiceRecorder.stop()
            finishVoiceMark(fileURL: take.fileURL)
        } catch {
            EchoAudioSession.endRecording(engineRunning: false)
            errorMessage = error.localizedDescription
        }
    }

    private func finishVoiceMark(fileURL: URL) {
        isRecordingVoiceMark = false
        EchoAudioSession.endRecording(engineRunning: false)
        let fileName = "mark-voice-\(Int64.nowUtcMs).wav"
        pendingMarkMedia[fileName] = fileURL
        addMark(kind: .voice, note: "", mediaFileName: fileName)
    }

    func addPhotoMark(imageData: Data, note: String) {
        do {
            let directory = try Self.pendingMediaDirectory()
            let fileName = "mark-photo-\(Int64.nowUtcMs).jpg"
            let fileURL = directory.appendingPathComponent(fileName)
            try imageData.write(to: fileURL)
            pendingMarkMedia[fileName] = fileURL
            addMark(kind: .photo, note: note, mediaFileName: fileName)
        } catch {
            errorMessage = "照片保存失败"
        }
    }

    private func addMark(kind: RouteMarkKind, note: String,
                         mediaFileName: String?) {
        guard let coordinate = currentCoordinate else {
            errorMessage = "还没有定位，无法打点"
            return
        }
        let distanceAlong: Double
        switch routeMode {
        case .track:
            distanceAlong = trackDistanceM
        case .endpoints:
            distanceAlong = startPoint.map {
                $0.distanceMeters(to: coordinate)
            } ?? 0
        }
        marks.append(RouteMark(
            id: UUID().uuidString.lowercased(),
            kind: kind, note: note,
            lat: coordinate.lat, lng: coordinate.lng,
            distanceAlongM: distanceAlong,
            timestampMs: Int64.nowUtcMs,
            mediaFileName: mediaFileName))
        statusMessage = "已打点：\(kind.displayName)"
    }

    func removeMark(_ mark: RouteMark) {
        marks.removeAll { $0.id == mark.id }
        if let mediaFileName = mark.mediaFileName,
           let fileURL = pendingMarkMedia[mediaFileName] {
            try? FileManager.default.removeItem(at: fileURL)
            pendingMarkMedia[mediaFileName] = nil
        }
    }

    // MARK: - Generation

    func generateDraft() {
        let route = effectiveTrack
        let draftId = UUID().uuidString.lowercased()
        let draftTitle = title.trimmingCharacters(
            in: .whitespacesAndNewlines).isEmpty
            ? "把这条路写成歌" : title
        guard let generated = ScoreDraftGenerator.generate(
            draftId: draftId, title: draftTitle, template: template,
            track: route, marks: marks)
        else {
            errorMessage = "路线太短，至少走 50 米再生成"
            return
        }
        let newDraft = UGCDraft(
            id: draftId, title: draftTitle, templateId: template.id,
            createdAtMs: Int64.nowUtcMs,
            totalDistanceM: generated.totalDistanceM,
            nodeCount: generated.nodes.count,
            marks: marks, track: route,
            submittedObjectKey: nil, submittedAtMs: nil, shareURL: nil)
        do {
            try save(draft: newDraft, document: generated.document)
            draft = newDraft
            draftNodes = generated.nodes
            savedDrafts = Self.loadSavedDrafts()
            statusMessage = "草稿已生成：\(generated.nodes.count) 个节点，"
                + "全长 \(formatDistance(generated.totalDistanceM))"
        } catch {
            errorMessage = "草稿保存失败：\(error.localizedDescription)"
        }
    }

    func openSavedDraft(_ draftID: String) {
        guard let saved = savedDrafts.first(where: { $0.id == draftID }) else { return }
        stopAudition()
        draft = saved
        title = saved.title
        template = saved.template
        marks = saved.marks
        track = saved.track
        trackDistanceM = ScoreDraftGenerator.trackDistance(saved.track)
        routeMode = .track
        if let generated = ScoreDraftGenerator.generate(
            draftId: saved.id, title: saved.title,
            template: saved.template, track: saved.track,
            marks: saved.marks) {
            draftNodes = generated.nodes
        }
    }

    func deleteSavedDraft(_ draftID: String) {
        guard savedDrafts.contains(where: { $0.id == draftID }) else { return }
        do {
            let directory = try Self.draftDirectory(id: draftID, create: false)
            try FileManager.default.removeItem(at: directory)
        } catch let error as CocoaError where error.code == .fileNoSuchFile {
            // The local draft is already absent.
        } catch {
            errorMessage = "无法删除草稿：\(error.localizedDescription)"
            return
        }
        if draft?.id == draftID {
            stopAudition()
            draft = nil
            draftNodes = []
        }
        savedDrafts.removeAll { $0.id == draftID }
        submissionErrors[draftID] = nil
    }

    // MARK: - Local audition (virtual walker)

    /// Play the draft through libctune while a virtual walker moves
    /// along the route, so segment transitions and zone triggers
    /// fire exactly as they would on the street. Template stems
    /// must exist in Documents/ctune/templates/<template id>/;
    /// missing stems surface as assetNotFound, never silence.
    func startAudition() {
        guard let draft, !isAuditioning, !isRecordingVoiceMark,
              !isRequestingVoicePermission else { return }
        do {
            let scoreData = try Data(contentsOf: Self.draftDirectory(
                id: draft.id).appendingPathComponent("score.json"))
            guard let scoreJSON = String(data: scoreData,
                                         encoding: .utf8)
            else { throw ChartuneAPIError.decodingFailed }
            let assetDirectory = try Self.templateDirectory(
                templateId: draft.templateId)
            let draftTemplate = draft.template
            let missing = (draftTemplate.introStems
                + draftTemplate.mainPool
                + draftTemplate.finaleStems).filter {
                !FileManager.default.fileExists(
                    atPath: assetDirectory.appendingPathComponent($0).path)
            }
            guard missing.isEmpty else {
                errorMessage = "模板音色包未下载，缺少："
                    + missing.joined(separator: "、")
                return
            }
            let engine = try auditionEngine ?? EngineBridge()
            auditionEngine = engine
            try engine.loadScene(scoreJSONString: scoreJSON,
                                 assetDirectory: assetDirectory)
            try engine.start()
            isAuditioning = true
            auditionDistanceM = 0
            startAuditionTimer()
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    func stopAudition() {
        auditionTimer?.invalidate()
        auditionTimer = nil
        auditionEngine?.stop()
        isAuditioning = false
    }

    private func startAuditionTimer() {
        auditionTimer?.invalidate()
        auditionTimer = Timer.scheduledTimer(
            withTimeInterval: 0.25, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.auditionTick() }
        }
    }

    private func auditionTick() {
        guard isAuditioning, let draft, let engine = auditionEngine
        else { return }
        // Reference walking speed 1.25 m/s, scaled by the picker.
        auditionDistanceM += 1.25 * auditionSpeedMultiplier * 0.25
        if auditionDistanceM >= draft.totalDistanceM {
            auditionDistanceM = draft.totalDistanceM
            stopAudition()
            statusMessage = "试听走完啦"
            return
        }
        guard let coordinate = coordinate(
            along: draft.track, distanceM: auditionDistanceM)
        else { return }
        engine.updateEnvironment(
            coordinate: coordinate, timestampUtcMs: Int64.nowUtcMs,
            weather: .unknown, speedMps: 1.25, headingDeg: 0)
    }

    private func coordinate(along track: [TrackPoint],
                            distanceM: Double) -> GeoCoordinate? {
        guard track.count >= 2 else { return track.first?.coordinate }
        var remaining = distanceM
        for index in 1..<track.count {
            let segment = track[index - 1].coordinate.distanceMeters(
                to: track[index].coordinate)
            if remaining <= segment {
                let t = segment > 0 ? remaining / segment : 0
                let from = track[index - 1].coordinate
                let to = track[index].coordinate
                return GeoCoordinate(
                    lat: from.lat + (to.lat - from.lat) * t,
                    lng: from.lng + (to.lng - from.lng) * t)
            }
            remaining -= segment
        }
        return track.last?.coordinate
    }

    // MARK: - Submit

    /// Upload score.json + manifest.json through the generic
    /// storage presign endpoint under ugc/{user_id}/{draft_id}/.
    /// There is no scene-registration API yet, so submission stores
    /// the draft package in object storage and returns its CDN
    /// share URL when configured; the local draft stays editable.
    func submitDraft() {
        guard let draft, submittingDraftID == nil else { return }
        let token = submissionToken.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !token.isEmpty else {
            submissionErrors[draft.id] = ChartuneAPIError.missingAuthToken.localizedDescription
            return
        }
        let storageClient = StorageClient(baseURL: apiBaseURL, authToken: token)
        submittingDraftID = draft.id
        submissionErrors[draft.id] = nil
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer { submittingDraftID = nil }
            do {
                let directory = try Self.draftDirectory(id: draft.id, create: false)
                let scoreData = try Data(contentsOf: directory.appendingPathComponent("score.json"))
                let ticket = try await storageClient.uploadData(
                    scoreData, draftID: draft.id, file: .score)
                guard savedDrafts.contains(where: { $0.id == draft.id }) else { return }
                let manifest = UGCManifest(
                    id: draft.id, title: draft.title,
                    templateId: draft.templateId,
                    createdAtMs: draft.createdAtMs,
                    totalDistanceM: draft.totalDistanceM,
                    nodeCount: draft.nodeCount,
                    markCount: draft.marks.count,
                    scoreObjectKey: ticket.objectKey)
                _ = try await storageClient.uploadData(
                    JSONEncoder().encode(manifest), draftID: draft.id, file: .manifest)
                try applySubmission(draftID: draft.id, directory: directory, ticket: ticket)
            } catch {
                if savedDrafts.contains(where: { $0.id == draft.id }) {
                    submissionErrors[draft.id] = error.localizedDescription
                }
            }
        }
    }

    private func applySubmission(draftID: String, directory: URL,
                                 ticket: StoragePresignResponse) throws {
        guard let index = savedDrafts.firstIndex(where: { $0.id == draftID }) else { return }
        let metadata = directory.appendingPathComponent("draft.json")
        guard FileManager.default.fileExists(atPath: directory.appendingPathComponent("score.json").path),
              FileManager.default.fileExists(atPath: metadata.path)
        else { return }

        var submitted = savedDrafts[index]
        submitted.submittedObjectKey = ticket.objectKey
        submitted.submittedAtMs = Int64.nowUtcMs
        submitted.shareURL = ticket.downloadUrl.flatMap { $0.isEmpty ? nil : $0 }
        try writeDraftMetadata(submitted, to: metadata)
        savedDrafts[index] = submitted
        if draft?.id == draftID {
            draft = submitted
            statusMessage = submitted.shareURL == nil ? "草稿已提交" : "草稿已提交，可以分享链接"
        }
    }

    private struct UGCManifest: Encodable {
        var id: String
        var title: String
        var templateId: String
        var createdAtMs: Int64
        var totalDistanceM: Double
        var nodeCount: Int
        var markCount: Int
        var scoreObjectKey: String

        enum CodingKeys: String, CodingKey {
            case id, title
            case templateId = "template_id"
            case createdAtMs = "created_at_ms"
            case totalDistanceM = "total_distance_m"
            case nodeCount = "node_count"
            case markCount = "mark_count"
            case scoreObjectKey = "score_object_key"
        }
    }

    // MARK: - Persistence

    private func save(draft: UGCDraft,
                      document: ScoreDocument) throws {
        let directory = try Self.draftDirectory(id: draft.id)
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        try encoder.encode(document).write(
            to: directory.appendingPathComponent("score.json"))
        try saveDraftMetadata(draft)
        // Move mark media into the draft directory.
        for mark in draft.marks {
            guard let mediaFileName = mark.mediaFileName,
                  let source = pendingMarkMedia[mediaFileName]
            else { continue }
            let destination = directory.appendingPathComponent(
                mediaFileName)
            try? FileManager.default.removeItem(at: destination)
            try FileManager.default.copyItem(at: source, to: destination)
        }
    }

    private func saveDraftMetadata(_ draft: UGCDraft) throws {
        let directory = try Self.draftDirectory(id: draft.id)
        try writeDraftMetadata(draft, to: directory.appendingPathComponent("draft.json"))
    }

    private func writeDraftMetadata(_ draft: UGCDraft, to url: URL) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        try encoder.encode(draft).write(to: url, options: .atomic)
    }

    static func draftDirectory(id: String, create: Bool = true) throws -> URL {
        let documents = FileManager.default.urls(
            for: .documentDirectory, in: .userDomainMask)[0]
        let directory = documents
            .appendingPathComponent("ugc", isDirectory: true)
            .appendingPathComponent(id, isDirectory: true)
        if create {
            try FileManager.default.createDirectory(
                at: directory, withIntermediateDirectories: true)
        }
        return directory
    }

    static func templateDirectory(templateId: String) throws -> URL {
        let documents = FileManager.default.urls(
            for: .documentDirectory, in: .userDomainMask)[0]
        let directory = documents
            .appendingPathComponent("ctune", isDirectory: true)
            .appendingPathComponent("templates", isDirectory: true)
            .appendingPathComponent(templateId, isDirectory: true)
        try FileManager.default.createDirectory(
            at: directory, withIntermediateDirectories: true)
        return directory
    }

    private static func pendingMediaDirectory() throws -> URL {
        let documents = FileManager.default.urls(
            for: .documentDirectory, in: .userDomainMask)[0]
        let directory = documents.appendingPathComponent(
            "ugc-pending-media", isDirectory: true)
        try FileManager.default.createDirectory(
            at: directory, withIntermediateDirectories: true)
        return directory
    }

    private static func loadSavedDrafts() -> [UGCDraft] {
        let documents = FileManager.default.urls(
            for: .documentDirectory, in: .userDomainMask)[0]
        let root = documents.appendingPathComponent(
            "ugc", isDirectory: true)
        guard let entries = try? FileManager.default.contentsOfDirectory(
            at: root, includingPropertiesForKeys: nil)
        else { return [] }
        return entries.compactMap { directory in
            let metadata = directory.appendingPathComponent("draft.json")
            guard let data = try? Data(contentsOf: metadata) else {
                return nil
            }
            return try? JSONDecoder().decode(UGCDraft.self, from: data)
        }.sorted { $0.createdAtMs > $1.createdAtMs }
    }
}
