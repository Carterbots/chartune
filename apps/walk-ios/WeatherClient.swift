import Foundation

/// Weather through the chartune backend only (SPEC 5.1):
/// `GET /api/v1/weather?lat=..&lng=..&region=CN|GLOBAL`.
/// The backend proxies QWeather / OpenWeather behind a 15-minute
/// grid cache and returns the unified internal weather_code. No
/// third-party weather API key exists anywhere in the client.
/// Coordinates sent are WGS-84.
struct WeatherClient {
    enum WeatherError: Error, LocalizedError {
        case invalidURL
        case httpStatus(Int)
        case decodingFailed

        var errorDescription: String? {
            switch self {
            case .invalidURL: return "天气服务地址无效"
            case .httpStatus(let code): return "天气服务返回 \(code)"
            case .decodingFailed: return "天气数据解析失败"
            }
        }
    }

    private struct WeatherDTO: Decodable {
        var weatherCode: Int32
        var temperatureC: Float
        var windSpeedMps: Float
        var timestampMs: Int64

        enum CodingKeys: String, CodingKey {
            case weatherCode = "weather_code"
            case temperatureC = "temperature_c"
            case windSpeedMps = "wind_speed_mps"
            case timestampMs = "timestamp_ms"
        }
    }

    let baseURL: URL
    var session: URLSession = .shared

    func fetch(coordinate: GeoCoordinate,
               region: WeatherRegion) async throws -> WeatherSnapshot {
        guard var components = URLComponents(
            url: baseURL.appendingPathComponent("api/v1/weather"),
            resolvingAgainstBaseURL: false)
        else { throw WeatherError.invalidURL }
        components.queryItems = [
            URLQueryItem(name: "lat", value: String(coordinate.lat)),
            URLQueryItem(name: "lng", value: String(coordinate.lng)),
            URLQueryItem(name: "region", value: region.rawValue),
        ]
        guard let url = components.url else {
            throw WeatherError.invalidURL
        }
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.timeoutInterval = 15

        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse else {
            throw WeatherError.decodingFailed
        }
        guard http.statusCode == 200 else {
            throw WeatherError.httpStatus(http.statusCode)
        }
        do {
            let dto = try JSONDecoder().decode(WeatherDTO.self, from: data)
            return WeatherSnapshot(
                weatherCode: WeatherCode(rawValue: dto.weatherCode) ?? .unknown,
                temperatureC: dto.temperatureC,
                windSpeedMps: dto.windSpeedMps,
                timestampMs: dto.timestampMs)
        } catch {
            throw WeatherError.decodingFailed
        }
    }
}
