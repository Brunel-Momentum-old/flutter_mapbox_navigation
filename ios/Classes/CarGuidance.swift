import CoreLocation
import Foundation
import MapboxCoreNavigation
import MapboxDirections

/// The rules of what the car shows while driving, with none of Apple's
/// car classes, so they can be tested without a car.

/// Distances the way the phone rounds them (`nav_format.dart`): never more
/// exact than a driver can use.
enum CarDistance {
    static func rounded(_ metres: CLLocationDistance, metric: Bool) -> Measurement<UnitLength> {
        let metres = metres.isFinite ? max(0, metres) : 0
        guard metric else {
            let miles = metres / 1609.344
            if miles >= 9.95 { return .init(value: miles.rounded(), unit: .miles) }
            if miles >= 0.19 { return .init(value: max(0.2, (miles * 10).rounded() / 10), unit: .miles) }
            return .init(value: max(50, (metres / 0.3048 / 50).rounded() * 50), unit: .feet)
        }
        if metres >= 9950 { return .init(value: (metres / 1000).rounded(), unit: .kilometers) }
        if metres >= 975 { return .init(value: (metres / 100).rounded() / 10, unit: .kilometers) }
        if metres >= 250 { return .init(value: (metres / 50).rounded() * 50, unit: .meters) }
        return .init(value: max(10, (metres / 10).rounded() * 10), unit: .meters)
    }
}

/// Distance and time as they are shown. Apple asks for an update only when
/// that changes.
struct CarEstimate: Equatable {
    let distance: Measurement<UnitLength>
    /// Whole minutes, in seconds.
    let time: TimeInterval

    init(metres: CLLocationDistance, seconds: TimeInterval, metric: Bool) {
        distance = CarDistance.rounded(metres, metric: metric)
        let seconds = seconds.isFinite ? max(0, seconds) : 0
        time = max(1, (seconds / 60).rounded(.up)) * 60
    }

    private init() {
        distance = .init(value: -1, unit: .meters)
        time = -1
    }

    /// Apple draws anything under zero as "--".
    static let unknown = CarEstimate()
}

/// The next turn, and what goes under it.
struct CarTurn: Equatable {
    /// The longest first, as Apple wants them.
    let texts: [String]
    let symbol: VisualInstruction?
    let side: DrivingSide
    /// What follows at once, when the lanes do not take its place.
    let then: Then?
    /// The banner part that holds the lanes.
    let lanes: VisualInstruction?
    /// Two turns in a row can read the same.
    let step: Int

    struct Then: Equatable {
        let text: String
        let symbol: VisualInstruction
    }

    init?(_ progress: RouteProgress) {
        let leg = progress.currentLegProgress
        self.init(banner: leg.currentStepProgress.currentVisualInstruction,
                  upcoming: leg.upcomingStep,
                  step: progress.legIndex * 10_000 + leg.stepIndex)
    }

    init?(banner: VisualInstructionBanner?, upcoming: RouteStep?, step: Int) {
        guard banner != nil || upcoming != nil else { return nil }
        let primary = banner?.primaryInstruction
        let type = primary?.maneuverType ?? upcoming?.maneuverType
        if type == .arrive {
            texts = [Self.arrival(primary?.maneuverDirection ?? upcoming?.maneuverDirection)]
        } else {
            // The spoken sentence ("Turn right onto King Street West"), then
            // the banner's own words, which are only the street.
            var seen = Set<String>()
            texts = [upcoming?.instructions, primary?.text]
                .compactMap { $0?.trimmingCharacters(in: CharacterSet(charactersIn: ". \n")) }
                .filter { !$0.isEmpty && seen.insert($0).inserted }
                .sorted { $0.count > $1.count }
        }
        guard !texts.isEmpty else { return nil }
        symbol = primary
        side = banner?.drivingSide ?? .right
        self.step = step

        let below = banner?.tertiaryInstruction
        let hasLanes = below?.components.contains { if case .lane = $0 { return true } else { return false } } ?? false
        lanes = hasLanes ? below : nil
        if let below = below, !hasLanes {
            let text = below.maneuverType == .arrive ? Self.arrival(below.maneuverDirection) : below.text ?? ""
            then = text.isEmpty ? nil : Then(text: text, symbol: below)
        } else {
            then = nil
        }
    }

    /// The SDK's own sentence says "you have arrived" the whole way there.
    private static func arrival(_ direction: ManeuverDirection?) -> String {
        switch direction {
        case .left?, .slightLeft?, .sharpLeft?: return "Your stop is on the left"
        case .right?, .slightRight?, .sharpRight?: return "Your stop is on the right"
        default: return "You arrive at your stop"
        }
    }
}

/// What the guidance panel says: a turn, or why there is none.
enum CarCard: Equatable {
    case turn
    /// The trip has just begun and it is not yet known where the driver is.
    case loading
    case noGps
    case rerouting
    case offRoute

    static func now(gpsLost: Bool, settling: Bool, rerouting: Bool, offRoute: Bool, hasTurn: Bool) -> CarCard {
        // First, because without a position the rest is only a guess.
        if gpsLost { return .noGps }
        if settling { return .loading }
        if rerouting { return .rerouting }
        if offRoute { return .offRoute }
        return hasTurn ? .turn : .loading
    }
}

/// The same limits as the phone's page.
struct CarGps {
    static let lostAfter: TimeInterval = 15
    static let backWithin: TimeInterval = 5
    private(set) var lost = false

    /// `age`: how old the phone's last real fix is.
    mutating func update(age: TimeInterval) {
        lost = age > (lost ? Self.backWithin : Self.lostAfter)
    }
}

/// When Apple's navigation session starts and ends. One session for a trip,
/// and never two at once.
struct CarSessionRule {
    enum Step: Equatable {
        case start(UUID)
        /// They got there, or ended it.
        case finish
        /// Another trip took its place, it failed, or the car went away.
        case cancel
    }

    private(set) var running: UUID?

    /// `trip`: the shared trip now, if any. `arrived`: it has reached the
    /// stop. It can run on after that, until the host ends it.
    mutating func update(trip: UUID?, arrived: Bool, failed: Bool = false) -> [Step] {
        var steps: [Step] = []
        if let now = running, now != trip {
            running = nil
            steps.append(trip == nil && !failed ? .finish : .cancel)
        }
        if let now = running, arrived, now == trip {
            running = nil
            steps.append(.finish)
        }
        if running == nil, let trip = trip, !arrived {
            running = trip
            steps.append(.start(trip))
        }
        return steps
    }

    mutating func disconnect() -> [Step] {
        guard running != nil else { return [] }
        running = nil
        return [.cancel]
    }
}
