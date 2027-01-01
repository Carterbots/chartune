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
    /// Require a measured course uncertainty before lateralizing a live cue.
    var guidanceCourseDeg: Float
    var horizontalAccuracyM: Double
    /// Estimated capture time before throttling. Future-dated fixes cannot prove arrival.
    var fixInstant: ContinuousClock.Instant?
}

/// Background-capable location pipeline.
///
/// Outside discovery, callbacks are throttled to one emission every
/// 250 ms (inside the 100-500 ms window the engine expects), always
/// carrying the freshest fix. Background updates require the
/// `location` UIBackgroundModes entry and the always-authorization
/// usage strings documented in README.md.
final class LocationManager: NSObject, ObservableObject {
    enum Purpose {
        case discovery, preparation, authoring, walking, recording

        var background: Bool { self == .walking || self == .recording }
        var maximumErrorM: Double { self == .discovery ? 500 : 65 }
    }

    @Published private(set) var authorizationStatus: CLAuthorizationStatus
    @Published private(set) var lastSample: LocationSample?

    /// Called on the main queue for every throttled sample.
    var onSample: ((LocationSample) -> Void)?
    var onError: ((Error) -> Void)?
    var onAuthorizationChanged: ((Bool) -> Void)?

    private let manager = CLLocationManager()
    private(set) var purpose: Purpose?
    private var activeSince: ContinuousClock.Instant?
    private var lastEmission = -Double.infinity
    private var latestFixTimestamp: Date?
    private var pendingSample: LocationSample?
    private var throttleTimer: Timer?
    private let throttleInterval: TimeInterval = 0.25

    override init() {
        authorizationStatus = manager.authorizationStatus
        super.init()
        manager.delegate = self
        manager.allowsBackgroundLocationUpdates = false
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
        case .authorizedWhenInUse where purpose?.background == true:
            // Walking playback continues on the lock screen, so ask to
            // upgrade once the user has seen the value of the feature.
            manager.requestAlwaysAuthorization()
        default:
            break
        }
    }

    func start(_ purpose: Purpose) {
        guard self.purpose != purpose else { return }
        stop()
        self.purpose = purpose
        activeSince = ContinuousClock().now
        lastEmission = -Double.infinity
        latestFixTimestamp = nil
        let browsing = purpose == .discovery
        manager.desiredAccuracy = browsing ? kCLLocationAccuracyHundredMeters : kCLLocationAccuracyBest
        // Walking needs new measurements even when stationary for dwell triggers.
        manager.distanceFilter = browsing ? 50 : kCLDistanceFilterNone
        manager.activityType = purpose.background ? .fitness : .other
        manager.pausesLocationUpdatesAutomatically = browsing
        manager.allowsBackgroundLocationUpdates = purpose.background
        manager.showsBackgroundLocationIndicator = purpose.background
        requestAuthorization()
        startAuthorizedUpdates()
    }

    private func startAuthorizedUpdates() {
        guard let purpose, isAuthorized else { return }
        manager.startUpdatingLocation()
        if purpose == .walking { manager.startUpdatingHeading() }
        if purpose != .discovery && throttleTimer == nil { startThrottleTimer() }
    }

    func stop() {
        purpose = nil
        activeSince = nil
        manager.stopUpdatingLocation()
        manager.stopUpdatingHeading()
        manager.allowsBackgroundLocationUpdates = false
        manager.showsBackgroundLocationIndicator = false
        throttleTimer?.invalidate()
        throttleTimer = nil
        pendingSample = nil
        lastSample = nil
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
        guard purpose == .discovery || now - lastEmission >= throttleInterval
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
        onAuthorizationChanged?(isAuthorized)
        if isAuthorized {
            startAuthorizedUpdates()
        } else {
            manager.stopUpdatingLocation()
            manager.stopUpdatingHeading()
            throttleTimer?.invalidate()
            throttleTimer = nil
            pendingSample = nil
            lastSample = nil
        }
    }

    func locationManager(_ manager: CLLocationManager,
                         didUpdateLocations locations: [CLLocation]) {
        guard let purpose, isAuthorized, let location = locations.last,
              CLLocationCoordinate2DIsValid(location.coordinate),
              location.horizontalAccuracy >= 0,
              location.horizontalAccuracy <= purpose.maximumErrorM
        else { return }
        let receivedAt = ContinuousClock().now
        let age = Date().timeIntervalSince(location.timestamp)
        guard age >= 0, age <= 15 else { return }
        let capturedAt = receivedAt.advanced(by: .seconds(-age))
        // CoreLocation may replay a cached fix after changing accuracy.
        guard let activeSince, capturedAt > activeSince else { return }
        if let latestFixTimestamp, location.timestamp <= latestFixTimestamp,
           location.timestamp.timeIntervalSince(latestFixTimestamp) > -15 { return }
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
            guidanceCourseDeg: hasCourse && (0...25).contains(location.courseAccuracy)
                ? Float(location.course) : -1,
            horizontalAccuracyM: location.horizontalAccuracy,
            fixInstant: capturedAt)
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
