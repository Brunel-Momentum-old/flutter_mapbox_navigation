import CarPlay
import CoreLocation
import MapKit
import MapboxDirections
import MapboxNavigation

/// The guidance panel of one car connection. Apple's, or a stand-in for
/// tests.
@available(iOS 14.0, *)
@MainActor
protocol CarGuidancePanel: AnyObject {
    func start(to destination: CLLocationCoordinate2D, name: String?)
    /// `turn` is there whenever `card` is `.turn`.
    func show(_ card: CarCard, turn: CarTurn?, toTurn: CarEstimate, toStop: CarEstimate)
    func end(cancelled: Bool)
}

/// Draws the directions with Apple's navigation session: the turn, the
/// lanes, and the time and distance left.
@available(iOS 14.0, *)
@MainActor
final class CarPlayPanel: CarGuidancePanel {
    private weak var template: CPMapTemplate?
    private var session: CPNavigationSession?
    private var card: CarCard?
    private var turn: CarTurn?
    private var toTurn: CarEstimate?
    private var toStop: CarEstimate?

    init(_ template: CPMapTemplate) {
        self.template = template
    }

    func start(to destination: CLLocationCoordinate2D, name: String?) {
        guard let template = template, session == nil else { return }
        let place = MKMapItem(placemark: MKPlacemark(coordinate: destination))
        place.name = name
        let trip = CPTrip(origin: .forCurrentLocation(), destination: place, routeChoices: [
            CPRouteChoice(summaryVariants: [name ?? ""], additionalInformationVariants: [""], selectionSummaryVariants: [""]),
        ])
        // The next stop's preview would lie over the directions.
        template.hideTripPreviews()
        (card, turn, toTurn, toStop) = (nil, nil, nil, nil)
        session = template.startNavigationSession(for: trip)
    }

    func show(_ card: CarCard, turn: CarTurn?, toTurn: CarEstimate, toStop: CarEstimate) {
        guard let template = template, let session = session else { return }
        if card == .turn, let turn = turn {
            // New maneuvers are also what brings the panel back from a pause.
            if self.card != .turn || self.turn != turn {
                session.upcomingManeuvers = CarManeuvers.make(turn, estimate: toTurn.apple)
                self.toTurn = toTurn
            } else if self.toTurn != toTurn, let maneuver = session.upcomingManeuvers.first {
                session.updateEstimates(toTurn.apple, for: maneuver)
                self.toTurn = toTurn
            }
            self.turn = turn
        } else if self.card != card {
            session.pauseTrip(for: card.pause.reason, description: card.pause.words)
        }
        self.card = card
        if self.toStop != toStop {
            self.toStop = toStop
            template.update(toStop.apple, for: session.trip, with: .default)
        }
    }

    func end(cancelled: Bool) {
        guard let session = session else { return }
        self.session = nil
        cancelled ? session.cancelTrip() : session.finishTrip()
    }
}

@available(iOS 14.0, *)
extension CarEstimate {
    var apple: CPTravelEstimates { CPTravelEstimates(distanceRemaining: distance, timeRemaining: time) }
}

@available(iOS 14.0, *)
extension CarCard {
    /// Apple's rule: a maneuver's picture may only be a maneuver, so these
    /// use the panel's own paused look and not a made-up turn.
    var pause: (reason: CPNavigationSession.PauseReason, words: String?) {
        switch self {
        case .turn, .loading: return (.loading, nil)
        case .noGps: return (.locating, "No GPS. Follow the road. Directions come back with the signal.")
        case .rerouting: return (.rerouting, "Finding a new way")
        case .offRoute: return (.proceedToRoute, "Go back to your route")
        }
    }
}

/// Our turn as Apple's maneuvers.
@available(iOS 14.0, *)
@MainActor
enum CarManeuvers {
    private final class Lanes: NSObject {}

    static func make(_ turn: CarTurn, estimate: CPTravelEstimates) -> [CPManeuver] {
        let first = CPManeuver()
        first.instructionVariants = turn.texts
        first.symbolSet = turn.symbol?.maneuverImageSet(side: turn.side)
        first.initialTravelEstimates = estimate
        if let lanes = turn.lanes {
            colourLanes()
            // Lanes are a second maneuver with a picture and no words.
            guard let picture = lanes.lanesImageSet(side: turn.side, direction: turn.symbol?.maneuverDirection,
                                                    scale: 3) else { return [first] }
            let second = CPManeuver()
            second.symbolSet = picture
            second.instructionVariants = []
            second.userInfo = Lanes()
            return [first, second]
        }
        if let then = turn.then {
            let second = CPManeuver()
            second.symbolSet = then.symbol.maneuverImageSet(side: turn.side)
            second.instructionVariants = [then.text]
            return [first, second]
        }
        return [first]
    }

    static func isLanes(_ maneuver: CPManeuver) -> Bool { maneuver.userInfo is Lanes }

    /// The SDK reads these from the car's appearance, where only its own car
    /// screens, not used here, put them. Nothing on the phone reads them.
    private static func colourLanes() {
        for (style, ink) in [(UIUserInterfaceStyle.light, UIColor.black), (.dark, .white)] {
            let look = LaneView.appearance(for: UITraitCollection(traitsFrom: [
                UITraitCollection(userInterfaceIdiom: .carPlay), UITraitCollection(userInterfaceStyle: style),
            ]))
            look.primaryColor = ink
            look.secondaryColor = ink.withAlphaComponent(0.4)
        }
    }
}
