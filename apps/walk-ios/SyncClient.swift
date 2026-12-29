import Combine
import Foundation

/// Multiplayer position sync over `wss://<host>/ws/sync`
/// (SPEC 5.2). Messages are the JSON peer_state format with explicit
/// lat/lng WGS-84 fields and UTC-millisecond timestamps. The client
/// sends a WebSocket ping every 20 seconds (server drops connections
/// silent for 60 seconds) and reconnects with capped exponential
/// backoff unless disconnect() was called explicitly. Single-player
/// playback never depends on this connection being up.
@MainActor
final class SyncClient: ObservableObject {
    enum ConnectionState: Equatable {
        case disconnected
        case connecting
        case connected
        case reconnecting(attempt: Int)
    }

    @Published private(set) var state: ConnectionState = .disconnected

    /// Peer states from other walkers in the room (own echoes filtered).
    var onPeerState: (@MainActor (PeerState) -> Void)?
    var onError: (@MainActor (Error) -> Void)?

    private let baseURL: URL
    private let userId: String
    private var task: URLSessionWebSocketTask?
    private var receiveTask: Task<Void, Never>?
    private var heartbeatTask: Task<Void, Never>?
    private var reconnectTask: Task<Void, Never>?
    private var roomId: String?
    private var token: String?
    private var reconnectAttempt = 0

    init(baseURL: URL, userId: String) {
        self.baseURL = baseURL
        self.userId = userId
    }

    func connect(roomId: String, token: String) {
        teardown()
        self.roomId = roomId
        self.token = token
        reconnectAttempt = 0
        openConnection()
    }

    func disconnect() {
        roomId = nil
        token = nil
        teardown()
        state = .disconnected
    }

    /// Broadcast the local walker's WGS-84 position to the room.
    func send(coordinate: GeoCoordinate, headingDeg: Double,
              timestampUtcMs: Int64) {
        guard let task, state == .connected else { return }
        let peerState = PeerState(
            userId: userId,
            lat: coordinate.lat,
            lng: coordinate.lng,
            heading: headingDeg,
            timestampMs: timestampUtcMs)
        guard let data = try? JSONEncoder().encode(peerState),
              let text = String(data: data, encoding: .utf8)
        else { return }
        task.send(.string(text)) { [weak self] error in
            guard let error else { return }
            Task { @MainActor in
                self?.handleFailure(error, on: task)
            }
        }
    }

    // MARK: - Connection lifecycle

    private func openConnection() {
        guard let roomId, let token else { return }
        guard var components = URLComponents(
            url: baseURL.appendingPathComponent("ws/sync"),
            resolvingAgainstBaseURL: false)
        else {
            state = .disconnected
            return
        }
        components.queryItems = [
            URLQueryItem(name: "room_id", value: roomId),
            URLQueryItem(name: "token", value: token),
        ]
        guard let url = components.url else {
            state = .disconnected
            return
        }

        state = reconnectAttempt == 0
            ? .connecting
            : .reconnecting(attempt: reconnectAttempt)
        let task = URLSession.shared.webSocketTask(with: url)
        self.task = task
        task.resume()
        startReceiving(on: task)
        startHeartbeat(on: task)
    }

    private func teardown() {
        let oldTask = task
        task = nil
        receiveTask?.cancel()
        heartbeatTask?.cancel()
        reconnectTask?.cancel()
        receiveTask = nil
        heartbeatTask = nil
        reconnectTask = nil
        oldTask?.cancel(with: .goingAway, reason: nil)
    }

    private func handleFailure(_ error: Error, on task: URLSessionWebSocketTask) {
        // Receive, send, and ping can all fail for the same socket. Only
        // the first failure for the current socket can retire it and retry.
        guard self.task === task else { return }
        teardown()
        reconnectAttempt += 1
        let delaySeconds = min(pow(2.0, Double(reconnectAttempt)), 30.0)
        reconnectTask = Task { @MainActor [weak self] in
            do {
                try await Task.sleep(
                    nanoseconds: UInt64(delaySeconds * 1_000_000_000))
                try Task.checkCancellation()
            } catch {
                return
            }
            guard let self else { return }
            self.reconnectTask = nil
            self.openConnection()
        }
        state = .reconnecting(attempt: reconnectAttempt)
        onError?(error)
    }

    private func startReceiving(on task: URLSessionWebSocketTask) {
        receiveTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                do {
                    let message = try await task.receive()
                    guard let self, self.task === task else { return }
                    self.confirmConnection(on: task)
                    self.handle(message: message)
                } catch {
                    self?.handleFailure(error, on: task)
                    return
                }
            }
        }
    }

    private func handle(message: URLSessionWebSocketTask.Message) {
        let data: Data?
        switch message {
        case .string(let text):
            data = text.data(using: .utf8)
        case .data(let raw):
            data = raw
        @unknown default:
            data = nil
        }
        guard let data,
              let peerState = try? JSONDecoder().decode(
                  PeerState.self, from: data),
              peerState.type == "peer_state",
              peerState.userId != userId
        else { return }
        onPeerState?(peerState)
    }

    private func confirmConnection(on task: URLSessionWebSocketTask) {
        guard self.task === task, state != .connected else { return }
        reconnectAttempt = 0
        state = .connected
    }

    private func startHeartbeat(on task: URLSessionWebSocketTask) {
        heartbeatTask = Task { @MainActor [weak self] in
            while !Task.isCancelled, self?.task === task {
                do {
                    // The initial pong confirms an established socket even in an empty room.
                    try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                        task.sendPing { error in
                            if let error { continuation.resume(throwing: error) }
                            else { continuation.resume() }
                        }
                    }
                    guard !Task.isCancelled else { return }
                    self?.confirmConnection(on: task)
                    try await Task.sleep(nanoseconds: 20_000_000_000)
                } catch {
                    if !Task.isCancelled { self?.handleFailure(error, on: task) }
                    return
                }
            }
        }
    }
}
