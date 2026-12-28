import CarPlay
import CoreLocation
import MapboxCoreNavigation
import MapboxDirections
import MapboxNavigation
import UIKit

/// What the car shows and does while driving: the map under Apple's
/// templates and, during a trip, Apple's guidance panel.
///
/// The host hands over its window and map template when the car connects,
/// and takes them back when it goes. In between this follows
/// `TripSession.shared` by itself, whoever starts or ends the trip, and
/// joins one that is already running.
///
/// It never makes a trip, a position or a voice of its own. The voice is
/// the shared trip's (`TripSession.voiceController`), the same with or
/// without a car.
///
/// The host keeps the template's `mapDelegate`, its buttons beside the
/// title, its trip preview and its alerts. This sets the round map buttons,
/// the guidance panel and the panel's colours, and nothing else.
@available(iOS 14.0, *)
@MainActor
public final class CarDriving: NSObject {
    public static let shared = CarDriving()

    public struct State: Equatable {
        public enum Phase: String {
            case noTrip
            /// A route is being worked out, with no trip running yet.
            case starting
            case driving
            /// At the stop, with the trip not ended yet. The guidance panel
            /// has gone.
            case arrived
        }

        public internal(set) var phase = Phase.noTrip
        /// `MapBoxTrip`'s own ids for the trip's destination.
        public internal(set) var destinationId: String?
        /// No real fix for 15 s. The panel says so.
        public internal(set) var gpsLost = false
        public internal(set) var rerouting = false
        public internal(set) var offRoute = false
        /// Set while a faster way is on offer. The host asks the driver, and
        /// answers with `TripSession.shared.acceptFasterRoute` or
        /// `declineFasterRoute`.
        public internal(set) var fasterRouteSavingSeconds: TimeInterval?
        public internal(set) var muted = false
    }

    public private(set) var state = State() {
        didSet { if state != oldValue { onStateChange?(state) } }
    }

    /// On the main thread, whenever `state` changes.
    public var onStateChange: ((State) -> Void)?
    /// The driver turned the voice on or off in the car, for a host that
    /// keeps that choice itself. It is already done when this is called.
    public var onMuteTapped: ((_ muted: Bool) -> Void)?

    /// What the host knows and a trip does not carry. Kept across cars and
    /// trips.
    private var marker = DriverMarker()
    private var place: (at: CLLocationCoordinate2D, lines: [String], number: String?)?
    private var route: (stops: [CarMapStop], line: [CLLocationCoordinate2D])?

    /// The driver's marker, in `setMarker`'s own arguments.
    public func setMarker(_ arguments: NSDictionary?) {
        marker = DriverMarker(arguments: arguments)
        map?.marker = marker
    }

    /// When the driver is told of going over the limit (`CarSpeeding.Settings`).
    /// Nil is the usual.
    public func setSpeedWarning(_ arguments: NSDictionary?) {
        speeding.settings = CarSpeeding.Settings(arguments: arguments)
    }

    /// The address of the stop at `at`: the street, then the unit. Shown
    /// when a trip to it is close. Nil takes it away.
    public func setAddress(at: CLLocationCoordinate2D?, lines: [String], number: String?) {
        place = at.map { ($0, lines, number) }
        applyPlace()
    }

    private func applyPlace() {
        // By place, not by id: a stop keeps its place when the route is made
        // again. Never the last stop's address on the way to the next.
        let session = TripSession.shared
        let end = session.navigationService == nil ? nil : session.request?.waypoints.last?.coordinate
        let now = place.flatMap { place in end.map { place.at.distance(to: $0) < 60 } == true ? place : nil }
        map?.doorNumber = now?.number
        map?.address = now?.lines ?? []
    }

    /// The whole route on the map until told nil.
    public func showStops(_ stops: [CarMapStop]?, line: [CLLocationCoordinate2D] = []) {
        route = stops.map { ($0, line) }
        applyStops()
        drawButtons()
    }

    private func applyStops() {
        if let route = route { map?.showStops(route.stops, line: route.line) } else { map?.hideStops() }
    }

    public var isConnected: Bool { map != nil }

    private weak var window: UIWindow?
    private weak var template: CPMapTemplate?
    private var map: CarMapViewController?
    private var panel: CarGuidancePanel?
    private var idle: CarIdleLocation?
    private var car: CPSessionConfiguration?

    private var rule = CarSessionRule()
    /// The trip owns it. Held here it would keep a replaced trip's service
    /// alive until after the next one is made, and the two share settings.
    private weak var client: TripClientService?
    private var tripId: UUID?
    private var joinedAt = Date()
    private var gps = CarGps()
    private var speeding = CarSpeeding()
    private let speedSound = CarSpeedSound()
    private var talkedAt = Date.distantPast
    private var arrived = false
    private var clock: Timer?
    private var buttonsShown: Buttons?

    /// Replaced in tests, where there is no car to draw on.
    var makePanel: (CPMapTemplate) -> CarGuidancePanel = { CarPlayPanel($0) }

    override init() { super.init() }

    // MARK: The car

    /// Call when the car has connected and the map template is, or is about
    /// to be, the root. Again with another template when the root is
    /// replaced; the same pair again does nothing.
    public func connect(window: UIWindow, mapTemplate: CPMapTemplate) {
        if isConnected, self.window === window {
            guard template !== mapTemplate else { return }
            carry(rule.disconnect())
            template?.mapButtons = []
        } else {
            disconnect()
            TripSession.prepareSDK()
            addMap(to: window)
            let center = NotificationCenter.default
            center.addObserver(self, selector: #selector(tripChanged), name: TripSession.didChangeNotification, object: nil)
            center.addObserver(self, selector: #selector(settingsChanged), name: .navigationSettingsDidChange, object: nil)
        }
        template = mapTemplate
        panel = makePanel(mapTemplate)
        buttonsShown = nil
        // The dark card of the drawings, by day and by night.
        mapTemplate.guidanceBackgroundColor = HostMapColor.tip
        applyNight()
        follow()
    }

    /// Call when the car has gone, or the root is no longer a map. The trip
    /// carries on. Nothing of the car is held after this.
    public func disconnect() {
        guard isConnected else { return }
        NotificationCenter.default.removeObserver(self)
        carry(rule.disconnect())
        letGoOfTrip()
        idle?.set(on: false)
        idle = nil
        template?.mapButtons = []
        template = nil
        panel = nil
        car = nil
        buttonsShown = nil
        if let map = map {
            map.willMove(toParent: nil)
            map.view.removeFromSuperview()
            map.removeFromParent()
        }
        map = nil
        window = nil
        state = State()
    }

    private func addMap(to window: UIWindow) {
        self.window = window
        let car = CPSessionConfiguration(delegate: self)
        self.car = car
        let map = CarMapViewController(night: Self.isNight(car.contentStyle, window))
        self.map = map
        // The host's own empty base, or one for a window without.
        let base = window.rootViewController ?? UIViewController()
        if window.rootViewController == nil { window.rootViewController = base }
        base.addChild(map)
        map.view.frame = base.view.bounds
        map.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        map.marker = marker
        base.view.addSubview(map.view)
        map.didMove(toParent: base)
        idle = CarIdleLocation { [weak map] in map?.showIdle(at: $0) }
    }

    private static func isNight(_ style: CPContentStyle, _ window: UIWindow) -> Bool {
        if style.contains(.dark) { return true }
        if style.contains(.light) { return false }
        return window.traitCollection.userInterfaceStyle == .dark
    }

    private func applyNight() {
        guard let car = car, let window = window else { return }
        let night = Self.isNight(car.contentStyle, window)
        map?.setNight(night)
        template?.tripEstimateStyle = night ? .dark : .light
    }

    // MARK: The trip

    @objc private func tripChanged() { follow() }

    /// Brings the car in step with the shared trip.
    private func follow() {
        guard let map = map else { return }
        let session = TripSession.shared
        if session.tripId != tripId {
            letGoOfTrip()
            if let id = session.tripId, let client = session.attachClient() as? TripClientService {
                tripId = id
                self.client = client
                client.delegate = self
                joinedAt = Date()
                idle?.set(on: false)
                map.beginTrip(client.routeProgress, at: session.guidance?.lastKnownLocation,
                              stop: session.request?.waypoints.last?.coordinate)
                // A lost signal brings no ticks to notice it by.
                let clock = Timer(timeInterval: 2, repeats: true) { [weak self] _ in
                    MainActor.assumeIsolated { self?.refresh() }
                }
                RunLoop.main.add(clock, forMode: .common)
                self.clock = clock
            }
        }
        if client == nil { idle?.set(on: true) }
        applyPlace()
        applyStops()
        refresh()
    }

    private func letGoOfTrip() {
        clock?.invalidate()
        clock = nil
        if let client = client {
            client.delegate = nil
            TripSession.shared.detachClient(client)
        }
        client = nil
        tripId = nil
        gps = CarGps()
        speeding = CarSpeeding(settings: speeding.settings)
        arrived = false
        map?.endTrip()
    }

    /// Draws the panel, the buttons and `state` from the trip as it is now.
    private func refresh() {
        guard isConnected else { return }
        let session = TripSession.shared
        let progress = client?.routeProgress
        if let progress = progress {
            arrived = progress.isFinalLeg && progress.currentLegProgress.userHasArrivedAtWaypoint
        }
        carry(rule.update(trip: tripId, arrived: arrived, failed: session.state == .failed))

        var now = State()
        now.muted = NavigationSettings.shared.voiceMuted
        now.destinationId = session.destinationId
        if let progress = progress, let guidance = session.guidance, let router = client?.router {
            gps.update(age: Date().timeIntervalSince(guidance.lastRawFixAt ?? joinedAt))
            now.phase = arrived ? .arrived : .driving
            now.gpsLost = gps.lost
            now.rerouting = guidance.rerouting
            now.offRoute = guidance.offRoute
            if !arrived, !gps.lost, !now.rerouting, !now.offRoute, let faster = guidance.fasterAlternative(in: router) {
                now.fasterRouteSavingSeconds = -faster.expectedTravelTimeDelta
            }
            let known = !arrived && !gps.lost && !now.offRoute && !now.rerouting
            let limit = known ? CarSpeedSign.Limit(progress.currentLegProgress.currentSpeedLimit,
                                                   metric: session.request?.units != "imperial") : nil
            // The voice lets go of the music a second after it stops.
            if session.voiceController?.speechSynthesizer.isSpeaking == true { talkedAt = Date() }
            if speeding.update(speed: guidance.lastKnownLocation?.speed ?? -1, limit: limit,
                               talking: Date().timeIntervalSince(talkedAt) < 1.5, at: Date()), !now.muted {
                speedSound.play(beside: session.voiceController)
            }
            map?.show(limit: limit, over: speeding.isOver)
            map?.via = Self.viaLines(progress, request: session.request, known: known)
            if !arrived { drawPanel(progress, now, settling: guidance.navigatorBehind) }
        } else if session.state == .building {
            now.phase = .starting
        } else {
            now.destinationId = nil
        }
        state = now
        drawButtons()
    }

    /// "Tim Hortons" over "2 min · then Priya Raman", while a stop on the
    /// way comes first. Apple's own panel has the whole trip and its arrival.
    static func viaLines(_ progress: RouteProgress, request: TripRequest?, known: Bool) -> [String] {
        // From the end: a re-route leaves out what is behind the driver.
        let left = progress.route.legs.count - 1 - progress.legIndex
        guard left > 0, let points = request?.waypoints, points.count > left + 1 else { return [] }
        return viaLines(name: points[points.count - 1 - left].name, then: request?.destinationName ?? points.last?.name,
                        seconds: known ? progress.currentLegProgress.durationRemaining : nil)
    }

    static func viaLines(name: String?, then: String?, seconds: TimeInterval?) -> [String] {
        guard let name = name else { return [] }
        let minutes = seconds.map { "\(max(1, Int(($0 / 60).rounded()))) min" }
        let next = then.map { minutes == nil ? "Then \($0)" : "then \($0)" }
        return [name, [minutes, next].compactMap { $0 }.joined(separator: " · ")].filter { !$0.isEmpty }
    }

    private func drawPanel(_ progress: RouteProgress, _ now: State, settling: Bool) {
        let metric = TripSession.shared.request?.units != "imperial"
        let turn = CarTurn(progress)
        let card = CarCard.now(gpsLost: now.gpsLost, settling: settling, rerouting: now.rerouting,
                               offRoute: now.offRoute, hasTurn: turn != nil)
        let step = progress.currentLegProgress.currentStepProgress
        let known = card == .turn
        panel?.show(card, turn: turn,
                    toTurn: known ? CarEstimate(metres: step.distanceRemaining, seconds: step.durationRemaining, metric: metric) : .unknown,
                    toStop: known ? CarEstimate(metres: progress.distanceRemaining, seconds: progress.durationRemaining, metric: metric) : .unknown)
    }

    private func carry(_ steps: [CarSessionRule.Step]) {
        for step in steps {
            switch step {
            case .start:
                guard let request = TripSession.shared.request, let stop = request.waypoints.last else { continue }
                panel?.start(to: stop.coordinate, name: request.destinationName)
            case .finish: panel?.end(cancelled: false)
            case .cancel: panel?.end(cancelled: true)
            }
        }
    }

    // MARK: Round buttons on the map

    private struct Buttons: Equatable {
        var muted: Bool
        /// The map is not where it goes by itself: the way back is shown.
        var away: Bool
        var zoom: Bool
        /// The whole route is up: only the zoom.
        var stops = false
    }

    private func drawButtons() {
        guard let template = template, let map = map else { return }
        if map.camera == .stops {
            let wanted = Buttons(muted: false, away: false, zoom: true, stops: true)
            guard wanted != buttonsShown else { return }
            buttonsShown = wanted
            template.mapButtons = [button("plus") { $0.map?.zoom(by: 1) }, button("minus") { $0.map?.zoom(by: -1) }]
            return
        }
        guard state.phase == .driving || state.phase == .arrived else {
            buttonsShown = nil
            if !template.mapButtons.isEmpty { template.mapButtons = [] }
            return
        }
        let wanted = Buttons(muted: state.muted, away: map.camera == .overview || map.isZoomHeld,
                             zoom: map.camera == .following)
        guard wanted != buttonsShown else { return }
        buttonsShown = wanted
        var buttons = [
            button(wanted.muted ? "speaker.slash.fill" : "speaker.wave.2.fill") { $0.toggleMute() },
            wanted.away
                ? button("location.north.fill") { $0.map?.recentre() }
                : button("arrow.up.left.and.arrow.down.right") { $0.map?.showOverview() },
        ]
        if wanted.zoom {
            buttons.append(button("plus") { $0.map?.zoom(by: 1) })
            buttons.append(button("minus") { $0.map?.zoom(by: -1) })
        }
        template.mapButtons = buttons
    }

    private func button(_ symbol: String, _ action: @escaping @MainActor (CarDriving) -> Void) -> CPMapButton {
        let button = CPMapButton { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self = self else { return }
                action(self)
                self.drawButtons()
            }
        }
        button.image = UIImage(systemName: symbol)
        return button
    }

    private func toggleMute() {
        let muted = !NavigationSettings.shared.voiceMuted
        NavigationSettings.shared.voiceMuted = muted
        onMuteTapped?(muted)
    }

    /// From the phone too.
    @objc private func settingsChanged() {
        if Thread.isMainThread { showMuted() } else { DispatchQueue.main.async { self.showMuted() } }
    }

    /// No more than that: a trip's new voice sends this too, in the middle
    /// of the change from one trip to the next.
    private func showMuted() {
        guard isConnected else { return }
        state.muted = NavigationSettings.shared.voiceMuted
        drawButtons()
    }

    // MARK: For the host's `CPMapTemplateDelegate`

    /// Answer to `mapTemplate(_:displayStyleFor:)`: the lanes are a picture
    /// with no words.
    public static func displayStyle(for maneuver: CPManeuver) -> CPManeuverDisplayStyle {
        CarManeuvers.isLanes(maneuver) ? .symbolOnly : []
    }

    /// Call from `mapTemplateDidCancelNavigation(_:)`: the car's own
    /// navigation has taken over, and Apple wants ours ended at once.
    public func cancelledByCar() {
        TripSession.shared.end()
    }
}

@available(iOS 14.0, *)
extension CarDriving: CPSessionConfigurationDelegate {
    public func sessionConfiguration(_ sessionConfiguration: CPSessionConfiguration, contentStyleChanged contentStyle: CPContentStyle) {
        applyNight()
    }
}

/// What the shared trip tells its screens. All on the main thread.
@available(iOS 14.0, *)
extension CarDriving: NavigationServiceDelegate {
    public nonisolated func navigationService(_ service: NavigationService, didUpdate progress: RouteProgress, with location: CLLocation, rawLocation: CLLocation) {
        MainActor.assumeIsolated {
            guard service === client else { return }
            // Until the navigator has left the last trip's end, it is not
            // where the driver is.
            if TripSession.shared.guidance?.navigatorBehind != true { map?.tick(progress, at: location) }
            refresh()
        }
    }

    public nonisolated func navigationService(_ service: NavigationService, willRerouteFrom location: CLLocation) {
        MainActor.assumeIsolated { refresh() }
    }

    public nonisolated func navigationService(_ service: NavigationService, didFailToRerouteWith error: Error) {
        MainActor.assumeIsolated { refresh() }
    }

    public nonisolated func navigationService(_ service: NavigationService, didRerouteAlong route: Route, at location: CLLocation?, proactive: Bool) {
        MainActor.assumeIsolated { routeChanged(service) }
    }

    public nonisolated func navigationService(_ service: NavigationService, didRefresh routeProgress: RouteProgress) {
        MainActor.assumeIsolated { routeChanged(service) }
    }

    public nonisolated func navigationService(_ service: NavigationService, didUpdateAlternatives updatedAlternatives: [AlternativeRoute], removedAlternatives: [AlternativeRoute]) {
        MainActor.assumeIsolated { refresh() }
    }

    public nonisolated func navigationService(_ service: NavigationService, didArriveAt waypoint: Waypoint) -> Bool {
        MainActor.assumeIsolated { refresh() }
        // Only the phone's page is asked; this is not read.
        return true
    }

    private func routeChanged(_ service: NavigationService) {
        guard service === client else { return }
        map?.routeChanged(service.routeProgress)
        refresh()
    }
}
