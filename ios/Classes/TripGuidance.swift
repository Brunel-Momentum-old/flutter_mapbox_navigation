import CoreLocation
import Foundation
import MapboxCoreNavigation
import MapboxDirections
import MapboxNavigation

/// What is known about one running trip, and the calls made on it, with
/// no map or page involved.
///
/// A page's own trip keeps one of these in its `NavigationFactory`. A
/// shared trip's belongs to `TripSession`, and a page that attaches uses
/// that one, so the same rules hold with a page open or not and nothing
/// is forgotten when it closes.
final class TripGuidance {
    /// Something changed between two ticks that the host should hear of.
    var onChange: (() -> Void)?

    var lastKnownLocation: CLLocation?
    var lastRawFixAt: Date?
    var lastProgress: RouteProgress?
    var offRoute = false
    var rerouting = false
    var declinedAlternatives = Set<AlternativeRoute.ID>()
    /// How much faster an alternative has to be before it is offered.
    var fasterRouteMinimumSaving: TimeInterval = defaultFasterRouteMinimumSaving

    var guidanceStartedAt: Date?
    /// This trip began with the navigator still standing where the last
    /// one ended, and it has not yet taken in where the driver is.
    var navigatorBehind = false
    /// The trip's route is to be set again once the navigator has the
    /// phone's position. Outlives `navigatorBehind`: the host stops being
    /// kept waiting after a few seconds, the route still gets set.
    var routeNeedsSettingAgain = false
    var noRerouteUntil: Date?
    /// When re-routes were first held back because the navigator and the
    /// phone disagree about where the driver is.
    var rerouteHeldSince: Date?

    // MARK: Each tick

    /// Takes in a tick. `lastProgress` is left to the caller, which sets
    /// it once the tick's own events are out.
    func take(location: CLLocation, rawLocation: CLLocation, router: Router, voice: RouteVoiceController?) {
        lastKnownLocation = location
        lastRawFixAt = rawLocation.timestamp
        settleNavigator(router, voice: voice, at: location, phone: rawLocation)
        // A re-route that fails, or that the navigator drops, tells nobody
        // it is over. A driver back on the route was left "off route" for
        // the rest of the trip, with the route hidden.
        if (offRoute || rerouting), router.userIsOnRoute(location) {
            offRoute = false
            rerouting = false
        }
    }

    // MARK: A navigator that starts a trip somewhere else

    /// The navigator outlives a trip, and keeps the position the last one
    /// ended at. At the start of the next trip it still stands there for
    /// a second or two. Two things went wrong with that:
    ///
    /// - It called the driver off route and asked for a new route from
    ///   that old spot, with the jump to the real position read as the
    ///   way they were driving. The trip then did not start where the
    ///   driver was, or set off the wrong way round the block, and the
    ///   route stuck whenever it happened to pass them.
    /// - Where the new route ran through the old spot, the navigator
    ///   took the driver to be that far along it already, and stayed
    ///   there.
    ///
    /// So while the navigator is behind, no re-route is allowed; and the
    /// moment it has the phone's position, the trip's own route is set
    /// again, which makes the navigator place the driver on it afresh.
    private func settleNavigator(_ router: Router, voice: RouteVoiceController?, at navigator: CLLocation, phone: CLLocation) {
        let behind = navigator.distance(from: phone) > Self.navigatorSlack(for: phone)
        if guidanceStartedAt == nil {
            let started = Date()
            guidanceStartedAt = started
            navigatorBehind = behind
            routeNeedsSettingAgain = behind
            if behind {
                navTrace("trip starts with the navigator \(Int(navigator.distance(from: phone))) m from the phone")
                // It catches up within a few fixes. If the fixes never
                // come, the host is not left waiting for it for ever.
                DispatchQueue.main.asyncAfter(deadline: .now() + Self.navigatorCatchUpLimit) { [weak self] in
                    guard let self = self, self.navigatorBehind, self.guidanceStartedAt == started else { return }
                    navTrace("navigator still behind after \(Int(Self.navigatorCatchUpLimit)) s: reporting it as it is")
                    self.navigatorBehind = false
                    self.onChange?()
                }
            }
            return
        }
        guard !behind else { return }
        navigatorBehind = false
        guard routeNeedsSettingAgain else { return }
        routeNeedsSettingAgain = false
        // A moment for the navigator to take the route in again before a
        // re-route may be asked for.
        noRerouteUntil = Date().addingTimeInterval(3)
        let dings = voice?.playRerouteSound ?? true
        // Setting the same route again is not a re-route to tell the
        // driver about.
        voice?.playRerouteSound = false
        navTrace("navigator has the phone's position: route set again")
        router.updateRoute(with: router.indexedRouteResponse, routeOptions: nil) { [weak voice] _ in
            voice?.playRerouteSound = dings
        }
    }

    /// Longest the host is kept waiting for the navigator to catch up.
    static let navigatorCatchUpLimit: TimeInterval = 6

    /// How far the navigator's position may sit from the phone's fix and
    /// still be the same place: the fix's error, and the second of travel
    /// the navigator looks ahead by.
    static func navigatorSlack(for fix: CLLocation) -> CLLocationDistance {
        return max(25, fix.horizontalAccuracy * 2) + 1.5 * max(0, fix.speed)
    }

    /// Longest a re-route is held back because the navigator and the
    /// phone disagree. Past this the driver needs a route more than the
    /// route needs to be from exactly the right spot.
    static let rerouteHoldLimit: TimeInterval = 10

    func mayReroute(from fix: CLLocation) -> Bool {
        guard let navigator = lastKnownLocation else { return false }
        if let until = noRerouteUntil, Date() < until { return false }
        let agree = !navigatorBehind && navigator.distance(from: fix) <= Self.navigatorSlack(for: fix)
        if agree {
            rerouteHeldSince = nil
            return true
        }
        let since = rerouteHeldSince ?? Date()
        rerouteHeldSince = since
        return Date().timeIntervalSince(since) >= Self.rerouteHoldLimit
    }

    // MARK: Faster route

    /// The alternative worth offering right now, if any.
    func fasterAlternative(in router: Router) -> AlternativeRoute? {
        return router.continuousAlternatives
            .filter { !declinedAlternatives.contains($0.id) }
            .filter { $0.expectedTravelTimeDelta <= -fasterRouteMinimumSaving }
            .min { $0.expectedTravelTimeDelta < $1.expectedTravelTimeDelta }
    }

    func acceptFasterRoute(in router: Router, completion: @escaping (Bool) -> Void) {
        guard let alternative = fasterAlternative(in: router) else {
            completion(false)
            return
        }
        // The router tells its delegate about the switch, which sends the
        // host its event; and it calls nobody back if the trip is already
        // over, so the host is answered either way.
        var answered = false
        router.updateRoute(with: alternative.indexedRouteResponse, routeOptions: nil) { success in
            answered = true
            completion(success)
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 5) {
            if !answered { completion(false) }
        }
    }

    // MARK: nav_state

    func navState(for progress: RouteProgress, router: Router?, metric: Bool) -> [String: Any] {
        var state: [String: Any] = [
            "distanceRemaining": progress.distanceRemaining,
            "durationRemaining": progress.durationRemaining,
            "etaEpochMs": (Date().timeIntervalSince1970 + progress.durationRemaining) * 1000,
            "offRoute": offRoute,
            "rerouting": rerouting,
            "legsRemaining": max(progress.route.legs.count - 1 - progress.legIndex, 0),
            "arrived": progress.isFinalLeg && progress.currentLegProgress.userHasArrivedAtWaypoint,
        ]

        let legProgress = progress.currentLegProgress
        let stepProgress = legProgress.currentStepProgress
        state["distanceToManeuver"] = stepProgress.distanceRemaining

        if let banner = stepProgress.currentVisualInstruction {
            var maneuver = maneuverJson(banner.primaryInstruction)
            if let secondary = banner.secondaryInstruction?.text, !secondary.isEmpty {
                maneuver["secondaryText"] = secondary
            }
            state["maneuver"] = maneuver

            if let tertiary = banner.tertiaryInstruction {
                let lanes = lanesJson(tertiary)
                if lanes.isEmpty {
                    state["then"] = maneuverJson(tertiary)
                } else {
                    state["lanes"] = lanes
                }
            }
        } else if let upcoming = legProgress.upcomingStep {
            var maneuver: [String: Any] = ["type": upcoming.maneuverType.rawValue]
            if let direction = upcoming.maneuverDirection {
                maneuver["modifier"] = direction.rawValue
            }
            if let name = upcoming.names?.first {
                maneuver["text"] = name
            }
            state["maneuver"] = maneuver
        }

        if let limit = legProgress.currentSpeedLimit {
            let unit: UnitSpeed = metric ? .kilometersPerHour : .milesPerHour
            let value = limit.converted(to: unit).value
            if value.isFinite, value > 0 {
                state["speedLimit"] = Int(value.rounded())
                state["speedLimitUnit"] = metric ? "km/h" : "mph"
            }
        }

        if let location = lastKnownLocation {
            state["latitude"] = location.coordinate.latitude
            state["longitude"] = location.coordinate.longitude
            if location.course >= 0 { state["bearing"] = location.course }
            if location.speed >= 0 { state["speed"] = location.speed }
        }

        // The navigator keeps ticking when fixes stop, so the host needs
        // to be told how old the last real one is.
        if let at = lastRawFixAt {
            state["fixAgeSeconds"] = max(0, Date().timeIntervalSince(at))
        }

        if !offRoute, !rerouting, let router = router, let alternative = fasterAlternative(in: router) {
            state["fasterRoute"] = ["savingSeconds": -alternative.expectedTravelTimeDelta]
        }
        return state
    }

    private func maneuverJson(_ instruction: VisualInstruction) -> [String: Any] {
        var json: [String: Any] = [:]
        if let type = instruction.maneuverType { json["type"] = type.rawValue }
        if let direction = instruction.maneuverDirection { json["modifier"] = direction.rawValue }
        if let text = instruction.text, !text.isEmpty { json["text"] = text }
        return json
    }

    private func lanesJson(_ instruction: VisualInstruction) -> [[String: Any]] {
        var lanes: [[String: Any]] = []
        for component in instruction.components {
            guard case let .lane(indications, isUsable, preferredDirection) = component else { continue }
            var lane: [String: Any] = [
                "indications": indications.descriptions,
                "valid": isUsable,
            ]
            if let preferred = preferredDirection {
                lane["active"] = preferred.rawValue
            }
            lanes.append(lane)
        }
        return lanes
    }
}
