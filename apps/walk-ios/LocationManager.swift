import Combine
import CoreLocation
import Foundation

/// One throttled location sample. CoreLocation reports WGS-84, which
/// is exactly what libctune, the backend and sync expect, so no
/// conversion happens here (GCJ-02 is a map-rendering concern only).
struct LocationSample: Equatable {
    var coordinate: GeoCoordinate
    var timestampUtcMs: Int64
    var speedMps: Float
    var headingDeg: Float
    // Heading can be a compass reading; only course describes ground travel.
    var courseDeg: Float
    var horizontalAccuracyM: Double
    /// Estimated capture time before throttling. Future-dated fixes cannot prove arrival.
    var fixInstant: ContinuousClock.Instant?
}

/// Background-capable location pipeline.
///
/// Raw CoreLocation callbacks are throttled to one emission every
/// 250 ms (inside the 100-500 ms window the engine expects), always
/// carrying the freshest fix. Background updates require the
/// `location` UIBackgroundModes entry and the always-authorization
/// usage strings documented in README.md.
final class LocationManager: NSObject, ObservableObject {
    @Published private(set) var authorizationStatus: CLAuthorizationStatus
    @Published private(set) var lastSample: LocationSample?

    /// Called on the main queue for every throttled sample.
    var onSample: ((LocationSample) -> Void)?
    var onError: ((Error) -> Void)?

    private let manager = CLLocationManager()
    private var isTracking = false
    private var lastEmission = -Double.infinity
    private var latestFixTimestamp: Date?
    private var pendingSample: LocationSample?
    private var throttleTimer: Timer?
    private let throttleInterval: TimeInterval = 0.25

    override init() {
        authorizationStatus = manager.authorizationStatus
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyBest
        // Request new measurements even when a walker is standing still.
        manager.distanceFilter = kCLDistanceFilterNone
        manager.activityType = .fitness
        manager.pausesLocationUpdatesAutomatically = false
        manager.allowsBackgroundLocationUpdates = true
        manager.showsBackgroundLocationIndicator = true
    }

    deinit {
        throttleTimer?.invalidate()
    }

    var isAuthorized: Bool {
        authorizationStatus == .authorizedWhenInUse
            || authorizationStatus == .authorizedAlways
    }

    func requestAuthorization() {
        switch authorizationStatus {
        case .notDetermined:
            manager.requestWhenInUseAuthorization()
        case .authorizedWhenInUse:
            // Walking playback continues on the lock screen, so ask to
            // upgrade once the user has seen the value of the feature.
            manager.requestAlwaysAuthorization()
        default:
            break
        }
    }

    func start() {
        guard !isTracking else { return }
        isTracking = true
        lastEmission = -Double.infinity
        latestFixTimestamp = nil
        requestAuthorization()
        manager.startUpdatingLocation()
        manager.startUpdatingHeading()
        startThrottleTimer()
    }

    func stop() {
        isTracking = false
        manager.stopUpdatingLocation()
        manager.stopUpdatingHeading()
        throttleTimer?.invalidate()
        throttleTimer = nil
        pendingSample = nil
    }

    // MARK: - Throttling

    private func startThrottleTimer() {
        throttleTimer?.invalidate()
        throttleTimer = Timer.scheduledTimer(
            withTimeInterval: throttleInterval, repeats: true
        ) { [weak self] _ in
            self?.emitPendingIfDue()
        }
    }

    private func emitPendingIfDue() {
        guard let sample = pendingSample else { return }
        let now = ProcessInfo.processInfo.systemUptime
        guard now - lastEmission >= throttleInterval
        else { return }
        pendingSample = nil
        lastEmission = now
        lastSample = sample
        onSample?(sample)
    }
}

extension LocationManager: CLLocationManagerDelegate {
    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        authorizationStatus = manager.authorizationStatus
        if isTracking && isAuthorized {
            manager.startUpdatingLocation()
            manager.startUpdatingHeading()
        }
    }

    func locationManager(_ manager: CLLocationManager,
                         didUpdateLocations locations: [CLLocation]) {
        guard isTracking, let location = locations.last,
              CLLocationCoordinate2DIsValid(location.coordinate),
              location.horizontalAccuracy >= 0,
              location.horizontalAccuracy <= 65
        else { return }
        let receivedAt = ContinuousClock().now
        let age = Date().timeIntervalSince(location.timestamp)
        guard age >= -1, age <= 15 else { return }
        if let latestFixTimestamp, location.timestamp == latestFixTimestamp { return }
        latestFixTimestamp = location.timestamp
        let heading: Double
        let hasCourse = (0...360).contains(location.course)
        if hasCourse {
            heading = location.course
        } else if let compass = manager.heading, compass.trueHeading >= 0 {
            heading = compass.trueHeading
        } else {
            heading = 0
        }
        pendingSample = LocationSample(
            coordinate: GeoCoordinate(lat: location.coordinate.latitude,
                                      lng: location.coordinate.longitude),
            timestampUtcMs: Int64(
                location.timestamp.timeIntervalSince1970 * 1000),
            // Core Location reports a negative value when speed is unavailable.
            speedMps: location.speed.isFinite && location.speed >= 0 ? Float(location.speed) : -1,
            headingDeg: Float(heading),
            courseDeg: hasCourse ? Float(location.course) : -1,
            horizontalAccuracyM: location.horizontalAccuracy,
            fixInstant: age >= 0 ? receivedAt.advanced(by: .seconds(-age)) : nil)
        emitPendingIfDue()
    }

    func locationManager(_ manager: CLLocationManager,
                         didFailWithError error: Error) {
        // Transient GPS loss is expected in tree cover and under
        // bridges; the engine holds its current segment, so only
        // surface authorization-level failures to the UI.
        if let clError = error as? CLError, clError.code == .denied {
            onError?(error)
        }
    }
}
