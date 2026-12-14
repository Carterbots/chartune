import Foundation

/// Errors shared by the Echo and storage-presign clients. The Go API
/// answers failures as {"error": "...", "timestamp_ms": ...}; the
/// server message is surfaced verbatim because it is written for
/// clients (raw SQL errors never leave the server).
enum ChartuneAPIError: Error, LocalizedError {
    case invalidURL
    case missingAuthToken
    case httpStatus(Int, String)
    case decodingFailed
    case uploadFailed(Int)

    var errorDescription: String? {
        switch self {
        case .invalidURL:
            return "服务地址无效"
        case .missingAuthToken:
            return "尚未登录，无法使用回声功能"
        case .httpStatus(let code, let message):
            return message.isEmpty ? "服务返回 \(code)" : message
        case .decodingFailed:
            return "服务数据解析失败"
        case .uploadFailed(let code):
            return "音频上传失败（\(code)），请检查网络后重试"
        }
    }
}

private struct APIErrorBody: Decodable {
    var error: String
    var timestampMs: Int64?

    enum CodingKeys: String, CodingKey {
        case error
        case timestampMs = "timestamp_ms"
    }
}

/// Minimal JSON-over-HTTPS plumbing shared by the authenticated
/// clients. Base URL comes from AppConfig (Info.plist), exactly like
/// WeatherClient; the Bearer JWT is injected by the login flow and
/// held in memory only.
struct ChartuneAPIClient {
    let baseURL: URL
    var authToken: String
    var session: URLSession = .shared

    func request(path: String, method: String,
                 queryItems: [URLQueryItem] = [],
                 jsonBody: (any Encodable)? = nil,
                 requiresAuth: Bool = true) throws -> URLRequest {
        guard var components = URLComponents(
            url: baseURL.appendingPathComponent(path),
            resolvingAgainstBaseURL: false)
        else { throw ChartuneAPIError.invalidURL }
        if !queryItems.isEmpty {
            components.queryItems = queryItems
        }
        guard let url = components.url else {
            throw ChartuneAPIError.invalidURL
        }
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.timeoutInterval = 30
        if requiresAuth {
            guard !authToken.isEmpty else {
                throw ChartuneAPIError.missingAuthToken
            }
            request.setValue("Bearer \(authToken)",
                             forHTTPHeaderField: "Authorization")
        }
        if let jsonBody {
            request.setValue("application/json",
                             forHTTPHeaderField: "Content-Type")
            request.httpBody = try JSONEncoder().encode(
                AnyEncodable(jsonBody))
        }
        return request
    }

    func send<T: Decodable>(_ request: URLRequest,
                            as type: T.Type) async throws -> T {
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse else {
            throw ChartuneAPIError.decodingFailed
        }
        guard (200..<300).contains(http.statusCode) else {
            let message = (try? JSONDecoder().decode(
                APIErrorBody.self, from: data))?.error ?? ""
            throw ChartuneAPIError.httpStatus(http.statusCode, message)
        }
        do {
            return try JSONDecoder().decode(T.self, from: data)
        } catch {
            throw ChartuneAPIError.decodingFailed
        }
    }

    /// PUT a file straight to object storage through a presigned
    /// URL. Audio bytes never transit the Go server (SPEC 5.3). The
    /// Content-Type must match the one the URL was signed with.
    func putFile(_ fileURL: URL, to uploadURL: URL,
                 contentType: String) async throws {
        var request = URLRequest(url: uploadURL)
        request.httpMethod = "PUT"
        request.setValue(contentType, forHTTPHeaderField: "Content-Type")
        request.timeoutInterval = 120
        let (_, response) = try await session.upload(
            for: request, fromFile: fileURL)
        guard let http = response as? HTTPURLResponse,
              (200..<300).contains(http.statusCode)
        else {
            throw ChartuneAPIError.uploadFailed(
                (response as? HTTPURLResponse)?.statusCode ?? -1)
        }
    }

    /// PUT in-memory data (score.json drafts) through a presigned URL.
    func putData(_ data: Data, to uploadURL: URL,
                 contentType: String) async throws {
        var request = URLRequest(url: uploadURL)
        request.httpMethod = "PUT"
        request.setValue(contentType, forHTTPHeaderField: "Content-Type")
        request.timeoutInterval = 60
        let (_, response) = try await session.upload(
            for: request, from: data)
        guard let http = response as? HTTPURLResponse,
              (200..<300).contains(http.statusCode)
        else {
            throw ChartuneAPIError.uploadFailed(
                (response as? HTTPURLResponse)?.statusCode ?? -1)
        }
    }
}

/// Type-erasing wrapper so request bodies can be passed as
/// `any Encodable` and still encode with their own CodingKeys.
private struct AnyEncodable: Encodable {
    private let encodeBody: (Encoder) throws -> Void

    init(_ wrapped: any Encodable) {
        encodeBody = { encoder in try wrapped.encode(to: encoder) }
    }

    func encode(to encoder: Encoder) throws {
        try encodeBody(encoder)
    }
}

// MARK: - Echo API

/// Echo endpoints (server/cmd/api/echo.go). Every call needs the
/// Bearer JWT; coordinates are WGS-84, radius is meters.
struct EchoClient {
    let api: ChartuneAPIClient

    init(baseURL: URL, authToken: String) {
        api = ChartuneAPIClient(baseURL: baseURL, authToken: authToken)
    }

    /// Step 1 of publishing: ask for a presigned PUT under
    /// echoes/{scene_id}/{user_id}/.
    func requestUploadURL(sceneId: String) async throws
        -> EchoUploadURLResponse {
        let request = try api.request(
            path: "api/v1/echoes/upload-url", method: "POST",
            jsonBody: EchoUploadURLRequest(
                sceneId: sceneId, extension_: "wav",
                contentType: "audio/wav"))
        return try await api.send(request, as: EchoUploadURLResponse.self)
    }

    /// Step 2: PUT the WAV straight to object storage.
    func uploadAudio(fileURL: URL,
                     ticket: EchoUploadURLResponse) async throws {
        guard let url = URL(string: ticket.uploadUrl) else {
            throw ChartuneAPIError.invalidURL
        }
        try await api.putFile(fileURL, to: url,
                              contentType: ticket.contentType)
    }

    /// Step 3: register the uploaded object. Public Echoes enter
    /// pending moderation; private ones are owner-only.
    func createEcho(_ body: CreateEchoRequest) async throws -> EchoItem {
        let request = try api.request(
            path: "api/v1/echoes", method: "POST", jsonBody: body)
        return try await api.send(request, as: EchoItem.self)
    }

    /// Approved public Echoes near a point plus the viewer's own
    /// private ones, featured first (server-side fair rotation).
    func listEchoes(sceneId: String, coordinate: GeoCoordinate,
                    radiusM: Double = 1000,
                    limit: Int = 50) async throws -> [EchoItem] {
        let request = try api.request(
            path: "api/v1/scenes/\(sceneId)/echoes", method: "GET",
            queryItems: [
                URLQueryItem(name: "lat", value: String(coordinate.lat)),
                URLQueryItem(name: "lng", value: String(coordinate.lng)),
                URLQueryItem(name: "radius_m", value: String(radiusM)),
                URLQueryItem(name: "limit", value: String(limit)),
            ])
        let response = try await api.send(request,
                                          as: EchoListResponse.self)
        return response.echoes
    }

    /// Count one proximity playback. Fire-and-forget from the
    /// caller's perspective; failures never interrupt the walk.
    func recordPlay(echoId: String) async throws -> EchoPlayResponse {
        let request = try api.request(
            path: "api/v1/echoes/\(echoId)/play", method: "POST")
        return try await api.send(request, as: EchoPlayResponse.self)
    }

    func report(echoId: String, reason: String) async throws {
        struct ReportBody: Encodable { var reason: String }
        struct ReportResponse: Decodable {
            var id: String?
            var echoId: String?
            enum CodingKeys: String, CodingKey {
                case id
                case echoId = "echo_id"
            }
        }
        let request = try api.request(
            path: "api/v1/echoes/\(echoId)/report", method: "POST",
            jsonBody: ReportBody(reason: reason))
        _ = try await api.send(request, as: ReportResponse.self)
    }

    func delete(echoId: String) async throws -> EchoDeleteResponse {
        let request = try api.request(
            path: "api/v1/echoes/\(echoId)", method: "DELETE")
        return try await api.send(request, as: EchoDeleteResponse.self)
    }
}

// MARK: - Generic storage presign (UGC score drafts)

struct StoragePresignResponse: Decodable {
    var objectKey: String
    var uploadUrl: String
    var downloadUrl: String?
    var expiresAtMs: Int64

    enum CodingKeys: String, CodingKey {
        case objectKey = "object_key"
        case uploadUrl = "upload_url"
        case downloadUrl = "download_url"
        case expiresAtMs = "expires_at_ms"
    }
}

/// POST /api/v1/storage/presign-put -- the existing generic presign
/// endpoint, used by light UGC to publish score.json drafts. There
/// is no scene-registration endpoint yet, so a submitted draft lives
/// in object storage (plus locally) until that API ships.
struct StorageClient {
    let api: ChartuneAPIClient

    init(baseURL: URL, authToken: String) {
        api = ChartuneAPIClient(baseURL: baseURL, authToken: authToken)
    }

    func presignPut(objectKey: String, contentType: String) async throws
        -> StoragePresignResponse {
        struct Body: Encodable {
            var objectKey: String
            var contentType: String
            var expiresInSeconds: Int64
            enum CodingKeys: String, CodingKey {
                case objectKey = "object_key"
                case contentType = "content_type"
                case expiresInSeconds = "expires_in_seconds"
            }
        }
        let request = try api.request(
            path: "api/v1/storage/presign-put", method: "POST",
            jsonBody: Body(objectKey: objectKey,
                           contentType: contentType,
                           expiresInSeconds: 900),
            requiresAuth: false)
        return try await api.send(request, as: StoragePresignResponse.self)
    }

    func uploadData(_ data: Data, objectKey: String,
                    contentType: String) async throws
        -> StoragePresignResponse {
        let ticket = try await presignPut(objectKey: objectKey,
                                          contentType: contentType)
        guard let url = URL(string: ticket.uploadUrl) else {
            throw ChartuneAPIError.invalidURL
        }
        try await api.putData(data, to: url, contentType: contentType)
        return ticket
    }
}
