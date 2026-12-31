import Foundation

/// Only an unambiguous, connected directed path can be verified.
struct ArrivalRoute: Sendable {
    struct Edge: Decodable {
        let from: String
        let to: String
        let distanceM: Double?

        private enum CodingKeys: String, CodingKey {
            case from, to
            case distanceM = "distance_m"
        }

        init(from decoder: Decoder) throws {
            let values = try decoder.container(keyedBy: CodingKeys.self)
            from = try values.decode(String.self, forKey: .from)
            to = try values.decode(String.self, forKey: .to)
            // An omitted length falls back to the chord; a malformed length does not.
            if values.contains(.distanceM) {
                distanceM = try values.decode(Double.self, forKey: .distanceM)
            } else {
                distanceM = nil
            }
        }
    }

    let orderedNodes: [SceneNode]
    fileprivate let checkpoints: [GeoCoordinate]
    fileprivate let distanceM: Double

    init?(nodes: [SceneNode], edges: [Edge]) {
        guard nodes.count >= 2, edges.count == nodes.count - 1 else { return nil }
        var byID: [String: SceneNode] = [:]
        for node in nodes {
            guard !node.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  node.coordinate.isValidForArrival, byID[node.id] == nil else { return nil }
            byID[node.id] = node
        }

        var next: [String: String] = [:]
        var incoming: Set<String> = []
        var chordSumM = 0.0
        var distanceM = 0.0
        for edge in edges {
            guard edge.from != edge.to, next[edge.from] == nil,
                  incoming.insert(edge.to).inserted,
                  let from = byID[edge.from]?.coordinate, let to = byID[edge.to]?.coordinate
            else { return nil }
            let chordM = from.distanceMeters(to: to)
            let declaredM = edge.distanceM ?? chordM
            guard chordM.isFinite, declaredM.isFinite, declaredM >= 0 else { return nil }
            next[edge.from] = edge.to
            chordSumM += chordM
            distanceM += max(chordM, declaredM)
        }
        let starts = byID.keys.filter { !incoming.contains($0) }
        guard starts.count == 1, let id = starts.first, var node = byID[id],
              chordSumM >= 30, distanceM.isFinite else { return nil }

        // Follow edge order, not JSON node order. Thin dense intermediate nodes
        // without dropping the actual start or end.
        var ordered = [node]
        var checkpoints = [node.coordinate]
        for index in edges.indices {
            guard let successor = next[node.id], let destination = byID[successor] else { return nil }
            ordered.append(destination)
            let point = destination.coordinate
            let distance = checkpoints[checkpoints.count - 1].distanceMeters(to: point)
            guard distance.isFinite else { return nil }
            if index == edges.count - 1 || distance >= 20 { checkpoints.append(point) }
            node = destination
        }
        guard next[node.id] == nil else { return nil }
        self.orderedNodes = ordered
        self.checkpoints = checkpoints
        self.distanceM = distanceM
    }
}

/// Ephemeral evidence for one walk; confirmation is latched until manual finish.
struct WalkArrival {
    private struct Sample {
        let point: GeoCoordinate
        let accuracyM: Double
        let instant: ContinuousClock.Instant

        func isWithin(_ checkpoint: GeoCoordinate, radiusM: Double) -> Bool {
            point.distanceMeters(to: checkpoint) + accuracyM <= radiusM
        }
    }

    private static let maxFixAge: Duration = .seconds(10)
    private static let maxGap: Duration = .seconds(30)
    private static let maxAccuracyM = 15.0
    private static let maxWalkSpeedMps = 4.0
    private static let stepMarginM = 12.0
    private static let checkpointRadiusM = 30.0
    private static let minEndConfirmation: Duration = .milliseconds(1_500)
    private static let maxEndConfirmation: Duration = .seconds(10)

    private let route: ArrivalRoute
    private let startRadiusM: Double
    private let endRadiusM: Double
    private var acceptFixesAfter: ContinuousClock.Instant
    private var latestTimestampUtcMs: Int64?
    private var previous: Sample?
    private var movementAnchor: Sample?
    private var verifiedDistanceM = 0.0
    private var nextCheckpoint = 0
    private var firstEndFix: ContinuousClock.Instant?
    private var seenOutsideEnd = false
    private var arrived = false

    init(route: ArrivalRoute, startedAt: ContinuousClock.Instant) {
        self.route = route
        acceptFixesAfter = startedAt
        // Fixed-size zones would cover most of a short route.
        startRadiusM = min(Self.checkpointRadiusM, route.distanceM / 3)
        endRadiusM = min(25, route.distanceM / 3)
    }

    mutating func resume(at instant: ContinuousClock.Instant) {
        // A paused or queued sample cannot complete the end-zone dwell.
        acceptFixesAfter = instant
        firstEndFix = nil
    }

    mutating func onFix(_ fix: LocationSample, now: ContinuousClock.Instant) -> Bool {
        if arrived { return true }
        guard let instant = fix.fixInstant, instant <= now else {
            firstEndFix = nil
            return false
        }
        guard instant > acceptFixesAfter else { return false }
        if let previous, instant <= previous.instant { return false }
        if let latestTimestampUtcMs, fix.timestampUtcMs <= latestTimestampUtcMs { return false }
        guard instant.duration(to: now) <= Self.maxFixAge else {
            firstEndFix = nil
            return false
        }
        latestTimestampUtcMs = fix.timestampUtcMs
        guard fix.coordinate.isValidForArrival,
              fix.horizontalAccuracyM > 0, fix.horizontalAccuracyM <= Self.maxAccuracyM else {
            firstEndFix = nil
            return false
        }
        let sample = Sample(point: fix.coordinate, accuracyM: fix.horizontalAccuracyM,
                            instant: instant)
        if let previous {
            let gap = previous.instant.duration(to: instant)
            let stepM = sample.point.distanceMeters(to: previous.point)
            if gap > Self.maxGap || !stepM.isFinite ||
                stepM > Self.maxWalkSpeedMps * Self.seconds(gap) + Self.stepMarginM {
                // A jump or an interruption cannot bridge checkpoints.
                resetProgress()
            } else if previous.instant <= acceptFixesAfter, movementAnchor != nil {
                // After a short pause, retain progress only if both fixes could
                // describe the same spot. Never add the displacement across it.
                if stepM > previous.accuracyM + sample.accuracyM {
                    resetProgress()
                } else {
                    movementAnchor = sample
                }
            }
        }
        previous = sample

        let endIndex = route.checkpoints.count - 1
        let distanceToEndM = sample.point.distanceMeters(to: route.checkpoints[endIndex])
        guard distanceToEndM.isFinite else {
            resetProgress()
            return false
        }
        let outsideEnd = distanceToEndM - sample.accuracyM >= endRadiusM
        guard let anchor = movementAnchor else {
            if sample.isWithin(route.checkpoints[0], radiusM: startRadiusM) {
                movementAnchor = sample
                seenOutsideEnd = outsideEnd
                nextCheckpoint = 1
            }
            return false
        }

        // Accumulate a lower bound on motion, not the UI's GPS distance sum.
        let uncertaintyM = anchor.accuracyM + sample.accuracyM
        let displacementM = sample.point.distanceMeters(to: anchor.point)
        let newDistanceM = max(0, displacementM - uncertaintyM)
        let anchorGap = anchor.instant.duration(to: instant)
        if !displacementM.isFinite || newDistanceM > Self.maxWalkSpeedMps * Self.seconds(anchorGap) {
            resetProgress()
            return false
        }
        let progressM = verifiedDistanceM + newDistanceM
        seenOutsideEnd = seenOutsideEnd || outsideEnd
        if displacementM >= max(12, 2 * uncertaintyM) {
            verifiedDistanceM = progressM
            movementAnchor = sample
        }
        if nextCheckpoint < endIndex {
            if sample.isWithin(route.checkpoints[nextCheckpoint], radiusM: Self.checkpointRadiusM) {
                nextCheckpoint += 1
            }
            return false
        }

        // Require samples whose uncertainty fits wholly within the end zone,
        // after confirmed movement and at least one fix wholly outside it.
        guard seenOutsideEnd, distanceToEndM + sample.accuracyM <= endRadiusM,
              progressM >= max(15, route.distanceM * 0.5) else {
            firstEndFix = nil
            return false
        }
        if let firstEndFix, firstEndFix.duration(to: instant) <= Self.maxEndConfirmation {
            if firstEndFix.duration(to: instant) >= Self.minEndConfirmation { arrived = true }
        } else {
            firstEndFix = instant
        }
        return arrived
    }

    private mutating func resetProgress() {
        movementAnchor = nil
        verifiedDistanceM = 0
        nextCheckpoint = 0
        firstEndFix = nil
        seenOutsideEnd = false
    }

    private static func seconds(_ duration: Duration) -> Double {
        let parts = duration.components
        return Double(parts.seconds) + Double(parts.attoseconds) / 1e18
    }
}

private extension GeoCoordinate {
    var isValidForArrival: Bool {
        (-90...90).contains(lat) && (-180...180).contains(lng)
    }
}
