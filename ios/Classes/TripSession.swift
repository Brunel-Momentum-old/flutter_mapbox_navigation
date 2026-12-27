import CoreLocation
import Foundation
import MapboxCoreNavigation
import MapboxDirections
import MapboxNavigation

/// Why a shared trip did not start.
public struct TripError: Error {
    /// "invalid_request", "location_not_allowed", "route_failed",
    /// "superseded" (another trip was asked for) or "cancelled".
    public let code: String
    public let message: String
}

/// The one turn-by-turn trip the phone and the car can both show.
///
/// It belongs to the process, not to a page: it starts, runs and ends
/// with no view, no map and the phone locked. The phone's page and the
/// car attach to it and leave it as they please.
///
/// There is never a second trip beside it. Two would speak over each
/// other, be billed twice and fight over the SDK's one navigator. A trip
/// a page starts for itself, the way pages always have, is still that
/// page's and ends with it; this only keeps note of it, so that whichever
/// starts later ends the one before.
///
/// Main thread only.
public final class TripSession {
    public static let shared = TripSession()

    public enum State: String {
        case idle, building, active, ended, failed
    }

    /// Posted on the main thread whenever `state`, `tripId`, the
    /// destination or `isShownOnPhone` changes.
    public static let didChangeNotification = Notification.Name("TripSessionDidChange")

    /// `building` also while a running trip is about to be replaced; see
    /// `isGuiding`.
    public var state: State {
        if pending != nil { return .building }
        return trip != nil ? .active : outcome
    }

    /// A shared trip is running, whether or not its successor is being
    /// built.
    public var isGuiding: Bool { trip != nil }

    /// New for every trip. A client whose trip has been replaced has to
    /// attach again.
    public var tripId: UUID? { trip?.id }

    /// What was last asked for. Outlives the trip.
    public private(set) var request: TripRequest?
    public var destinationId: String? { request?.destinationId }
    public var destinationName: String? { request?.destinationName }

    /// Set while `state` is `failed`.
    public private(set) var failure: TripError?

    public var isShownOnPhone: Bool { page != nil }

    /// The running trip's service, to read from. A screen that shows the
    /// trip takes `attachClient()` instead: Mapbox's own controllers stop
    /// the service they were given when they go away.
    public var navigationService: NavigationService? { trip?.service }

    /// The route in use now, after any re-route.
    public var indexedRouteResponse: IndexedRouteResponse? { trip?.service.indexedRouteResponse }

    /// What is known about the running trip, for the car.
    var guidance: TripGuidance? { trip?.guidance }

    /// The one voice of the trip.
    public var voiceController: RouteVoiceController? { trip?.voice }

    private struct Pending {
        let token: UUID
        let request: TripRequest
        let completion: (Result<Void, TripError>) -> Void
        var task: URLSessionDataTask?
    }

    private var trip: SharedTrip?
    private var pending: Pending?
    private var outcome: State = .idle
    /// The page showing the shared trip.
    private weak var page: FlutterMapboxNavigationView?

    /// The page to put on the next trip, while the last one goes.
    private weak var pageMovingOver: FlutterMapboxNavigationView?

    /// The route controller of the trip that ended last, until it is gone.
    private weak var lastRouter: Router?
    private var waitingStart: UUID?
    private weak var waitingPage: NavigationFactory?

    /// A page's own trip. Weak: that page decides how long it lives.
    private weak var ownTripPage: NavigationFactory?
    private weak var ownTripService: NavigationService?

    private let channels = NSHashTable<TripChannel>.weakObjects()

    private init() {}

    // MARK: Start and end

    /// Builds a route and starts guiding along it. A trip already running
    /// carries on until the new route is there, and stays if none comes.
    public func start(_ request: TripRequest, completion: @escaping (Result<Void, TripError>) -> Void = { _ in }) {
        assert(Thread.isMainThread)
        Self.prepareSDK()
        cancelPending(code: "superseded", message: "Another trip was asked for")

        guard request.waypoints.count > 1 else {
            fail(TripError(code: "invalid_request", message: "A trip needs a start and a destination"), completion)
            return
        }
        // With no page there is nobody to put the question to, and a trip
        // with no positions would sit at its first instruction for ever.
        guard request.simulatesRoute || Self.locationAllowed else {
            fail(TripError(code: "location_not_allowed", message: "The app may not use the phone's location"), completion)
            return
        }

        let token = UUID()
        pending = Pending(token: token, request: request, completion: completion)
        self.request = request
        failure = nil
        changed()

        let options = request.makeRouteOptions()
        let task = Directions.shared.calculate(options) { [weak self] _, result in
            guard let self = self, let pending = self.pending, pending.token == token else { return }
            switch result {
            case let .success(response) where !(response.routes ?? []).isEmpty:
                self.begin(pending, response: response, options: options)
            case .success:
                self.pending = nil
                self.fail(TripError(code: "route_failed", message: "No route found"), completion)
            case let .failure(error):
                self.pending = nil
                self.fail(TripError(code: "route_failed", message: error.localizedDescription), completion)
            }
        }
        pending?.task = task
    }

    /// Ends the trip, or calls off the one being built. The phone's page,
    /// if it shows the trip, tells its host `navigation_finished`.
    public func end(feedback: EndOfRouteFeedback? = nil) {
        assert(Thread.isMainThread)
        let wasPending = pending != nil
        cancelPending(code: "cancelled", message: "The trip was ended before it began")
        guard trip != nil else {
            if wasPending {
                tellPageMovingOverItEnded()
                outcome = .ended
                changed()
            }
            return
        }
        stopTrip(feedback: feedback) { $0.sharedTripEnded() }
        outcome = .ended
        changed()
    }

    private func begin(_ start: Pending, response: RouteResponse, options: NavigationRouteOptions) {
        // The page stays on screen and moves over to the new trip.
        if let page = page { pageMovingOver = page }
        // The pool: what is let go of here goes now and not at the end of
        // this turn.
        autoreleasepool {
            if let own = ownTripPage, ownTripService != nil { own.tripTakenOver() }
            stopTrip { $0.leaveTrip() }
        }
        // `pending` until then, so the start can still be called off, and
        // whoever calls it off answers it.
        whenLastTripIsGone { [weak self] go in
            guard go, let self = self, self.pending?.token == start.token else { return }
            self.pending = nil
            let next = SharedTrip(request: start.request, response: response, options: options)
            self.trip = next
            next.service.start()
            let shownOn = self.pageMovingOver
            self.pageMovingOver = nil
            shownOn?.joinTrip()
            self.changed()
            start.completion(.success(()))
        }
    }

    /// Runs `make` with true once the last trip's route controller is
    /// gone: at once if it is, or a few turns of the main thread later.
    ///
    /// To the SDK a trip lasts until then, whatever has been stopped on
    /// it, and a guidance view that has just been taken down is held on to
    /// a little longer. A second controller made meanwhile counts as a
    /// second session, and the first one going resets the re-route
    /// settings the SDK keeps for both.
    ///
    /// Only the latest start goes ahead; one before it that still waits is
    /// run with false, as is one called off.
    func whenLastTripIsGone(for page: NavigationFactory? = nil, _ make: @escaping (Bool) -> Void) {
        let start = UUID()
        waitingStart = start
        waitingPage = page
        waitForLastTrip(start, until: Date().addingTimeInterval(Self.lastTripPatience), make)
    }

    /// A screen that never lets go must not keep the driver from setting
    /// off.
    private static let lastTripPatience: TimeInterval = 1

    private func waitForLastTrip(_ start: UUID, until limit: Date, _ make: @escaping (Bool) -> Void) {
        guard waitingStart == start else {
            make(false)
            return
        }
        guard lastRouter != nil, Date() < limit else {
            if lastRouter != nil { navTrace("the last trip is still held on to: starting all the same") }
            waitingStart = nil
            make(true)
            return
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.02) {
            self.waitForLastTrip(start, until: limit, make)
        }
    }

    /// The page gave up on the start it is waiting for.
    func callOffStart(of page: NavigationFactory) {
        if waitingPage === page { waitingStart = nil }
    }

    private func tellPageMovingOverItEnded() {
        pageMovingOver?.sendEvent(eventType: .navigation_finished)
        pageMovingOver = nil
    }

    /// Between two trips the page is on neither.
    func isMovingOver(_ page: FlutterMapboxNavigationView) -> Bool { pageMovingOver === page }

    func stayBehind(_ page: FlutterMapboxNavigationView) {
        if pageMovingOver === page { pageMovingOver = nil }
    }

    private func stopTrip(feedback: EndOfRouteFeedback? = nil, page tell: (FlutterMapboxNavigationView) -> Void) {
        guard let last = trip else { return }
        // Cleared first: the page and the clients may call back in here.
        trip = nil
        last.stop(feedback: feedback)
        if let page = page { tell(page) }
        page = nil
    }

    private func cancelPending(code: String, message: String) {
        guard let last = pending else { return }
        pending = nil
        last.task?.cancel()
        // The trip it was to replace is the one that is asked for again.
        if let trip = trip { request = trip.request }
        last.completion(.failure(TripError(code: code, message: message)))
    }

    private func fail(_ error: TripError, _ completion: (Result<Void, TripError>) -> Void) {
        if let trip = trip {
            request = trip.request
        } else {
            tellPageMovingOverItEnded()
            outcome = .failed
            failure = error
        }
        changed()
        completion(.failure(error))
    }

    private static var locationAllowed: Bool {
        let status = CLLocationManager.authorizationStatus()
        return status == .authorizedAlways || status == .authorizedWhenInUse
    }

    // MARK: Showing the trip

    /// A second screen's hold on the running trip, for example to answer
    /// `CarPlayManagerDelegate.carPlayManager(_:navigationServiceFor:desiredSimulationMode:)`
    /// or for `CarPlayManager.beginNavigationWithCarPlay(using:navigationService:)`.
    ///
    /// It is the trip's own router, route and position. Only its lifetime
    /// differs: `start()` and `stop()` do nothing, so the screen going
    /// away leaves the trip running; `endNavigation(feedback:)` does end
    /// it. Its `delegate` hears everything that happens on the trip; the
    /// questions (may it re-route, …) are answered by the trip itself.
    ///
    /// Held here until `detachClient(_:)` or the end of the trip, so keep
    /// it weakly: a strong hold keeps the trip's service alive beside the
    /// next one's. Nil when no shared trip is running.
    public func attachClient() -> NavigationService? {
        assert(Thread.isMainThread)
        return trip?.addClient()
    }

    /// Lets go of a hold from `attachClient()`. The trip carries on.
    public func detachClient(_ client: NavigationService) {
        assert(Thread.isMainThread)
        guard let client = client as? TripClientService else { return }
        trip?.remove(client)
    }

    struct PageAttachment {
        let client: TripClientService
        let request: TripRequest
        let guidance: TripGuidance
        let voice: RouteVoiceController
    }

    func attachPage(_ newPage: FlutterMapboxNavigationView) -> PageAttachment? {
        guard let trip = trip else { return nil }
        if let other = page, other !== newPage { other.leaveTrip() }
        let client = trip.addClient()
        trip.pageClient = client
        page = newPage
        changed()
        return PageAttachment(client: client, request: trip.request, guidance: trip.guidance, voice: trip.voice)
    }

    /// Goes by the hold and not by the page, which may be half gone.
    func pageLeft(_ client: TripClientService) {
        guard let trip = trip, trip.pageClient === client else { return }
        trip.remove(client)
        trip.pageClient = nil
        page = nil
        changed()
    }

    /// For what changes between two ticks: the page draws it and tells its
    /// own host, and the trip's listeners are told.
    fileprivate func guidanceChanged() {
        page?.emitNavState()
        publishNavState()
    }

    // MARK: A page's own trip

    /// Called before a page makes a service of its own.
    func pageWillStartTrip(_ page: NavigationFactory) {
        // It says itself where it goes; only another page has to be told.
        if pageMovingOver === page { pageMovingOver = nil }
        // The pool as in `begin`.
        autoreleasepool {
            end()
            if let other = ownTripPage, other !== page, ownTripService != nil { other.tripTakenOver() }
        }
    }

    func pageDidStartTrip(_ service: NavigationService, page: NavigationFactory) {
        ownTripService = service
        ownTripPage = page
    }

    /// Every trip that ends, of either kind, passes here.
    func tripFinished(_ service: NavigationService) {
        lastRouter = service.router
        guard ownTripService === service else { return }
        ownTripService = nil
        ownTripPage = nil
    }

    // MARK: The driver's choices

    public func acceptFasterRoute(completion: @escaping (Bool) -> Void) {
        guard let trip = trip else {
            completion(false)
            return
        }
        trip.guidance.acceptFasterRoute(in: trip.service.router, completion: completion)
    }

    public func declineFasterRoute() {
        guard let trip = trip, let offer = trip.guidance.fasterAlternative(in: trip.service.router) else { return }
        trip.guidance.declinedAlternatives.insert(offer.id)
        guidanceChanged()
    }

    // MARK: Telling Dart

    func add(_ channel: TripChannel) { channels.add(channel) }

    var status: [String: Any] {
        var status: [String: Any] = [
            "state": state.rawValue,
            "guiding": isGuiding,
            "shownOnPhone": isShownOnPhone,
        ]
        status["tripId"] = tripId?.uuidString
        status["destinationId"] = destinationId
        status["destinationName"] = destinationName
        status["distanceRemaining"] = trip?.guidance.lastProgress?.distanceRemaining
        status["durationRemaining"] = trip?.guidance.lastProgress?.durationRemaining
        if let failure = failure {
            status["errorCode"] = failure.code
            status["errorMessage"] = failure.message
        }
        return status
    }

    private func changed() {
        if let data = try? JSONSerialization.data(withJSONObject: ["eventType": "trip_state", "data": status]),
           let json = String(data: data, encoding: .utf8) {
            channels.allObjects.forEach { $0.send(json) }
        }
        NotificationCenter.default.post(name: Self.didChangeNotification, object: self)
    }

    /// The same events a page sends, in the same form.
    func publish(_ eventType: MapBoxEventType, data: String = "") {
        guard channels.allObjects.contains(where: { $0.isListening }),
              let encoded = try? JSONEncoder().encode(MapBoxRouteEvent(eventType: eventType, data: data)),
              let json = String(data: encoded, encoding: .utf8) else { return }
        channels.allObjects.forEach { $0.send(json) }
    }

    fileprivate func publishNavState() {
        guard channels.allObjects.contains(where: { $0.isListening }),
              let trip = trip, !trip.guidance.navigatorBehind, let progress = trip.guidance.lastProgress,
              let data = try? JSONSerialization.data(withJSONObject: trip.guidance.navState(
                for: progress,
                router: trip.service.router,
                metric: trip.request.units != "imperial")),
              let json = String(data: data, encoding: .utf8) else { return }
        publish(.nav_state, data: json)
    }

    // MARK: The SDK

    /// Left to itself the navigator keeps producing positions when fixes
    /// stop, carrying the driver on along the route at their last speed.
    /// A phone that lost GPS mid-drive was "driven" to the destination and
    /// reported as arrived. With a patience this long it speaks only when the phone
    /// has a real fix. This has to be set before anything else touches the
    /// navigation SDK, and only once; the car can get here before Flutter
    /// does.
    public static func prepareSDK() { _ = sdkPrepared }

    private static let sdkPrepared: Void = NavigationSettings.shared.initialize(with: .init(
        statusUpdatingSettings: StatusUpdatingSettings(updatingPatience: 24 * 60 * 60)))

    static func makeService(routeResponse: RouteResponse,
                            routeIndex: Int,
                            routeOptions: RouteOptions,
                            simulate: Bool) -> NavigationService {
        let locationSource = simulate
            ? SimulatedLocationManager(route: routeResponse.routes![routeIndex])
            : HostLocationManager()
        // Never `.onPoorGPS`: it drives the puck along the route by itself
        // whenever 2.5 s pass without a good fix. A driver standing still
        // indoors watched the map creep forward, then snap back and swing
        // round each time a real fix arrived. Only a tunnel may be bridged.
        return MapboxNavigationService(routeResponse: routeResponse,
                                       routeIndex: routeIndex,
                                       routeOptions: routeOptions,
                                       routingProvider: MapboxRoutingProvider(.hybrid),
                                       credentials: NavigationSettings.shared.directions.credentials,
                                       locationSource: locationSource,
                                       simulating: simulate ? .always : .inTunnels)
    }
}

/// One running shared trip: the service, its voice, what is known about
/// it, and the screens on it. It is the service's only delegate, and
/// passes what it hears on to them.
final class SharedTrip: NSObject {
    let id = UUID()
    let request: TripRequest
    let service: NavigationService
    let voice: RouteVoiceController
    let guidance = TripGuidance()

    /// The phone page's hold. With one, the page's controller handles each
    /// tick and question, as for a trip of its own; with none, that is
    /// done here by the same rules.
    weak var pageClient: TripClientService?
    private var clients: [TripClientService] = []

    init(request: TripRequest, response: RouteResponse, options: NavigationRouteOptions) {
        self.request = request
        service = TripSession.makeService(routeResponse: response,
                                          routeIndex: 0,
                                          routeOptions: options,
                                          simulate: request.simulatesRoute)
        // Made before the start, so the first instruction is spoken.
        voice = RouteVoiceController(navigationService: service,
                                     accessToken: service.credentials.accessToken,
                                     host: service.credentials.host.absoluteString)
        // A new voice does not know it has been switched off.
        voice.speechSynthesizer.muted = NavigationSettings.shared.voiceMuted
        super.init()
        guidance.fasterRouteMinimumSaving = request.fasterRouteMinimumSaving
        guidance.onChange = { TripSession.shared.guidanceChanged() }
        service.delegate = self
        // A faster route is offered to the driver, never taken for them.
        service.router.reroutesProactively = false
    }

    func stop(feedback: EndOfRouteFeedback?) {
        guidance.onChange = nil
        NavigationFactory.finish(service, feedback: feedback)
        clients.removeAll()
    }

    func addClient() -> TripClientService {
        let client = TripClientService(trip: self)
        clients.append(client)
        return client
    }

    func remove(_ client: TripClientService) {
        clients.removeAll { $0 === client }
    }

    /// Who answers questions while the page is up.
    private var pageDelegate: NavigationServiceDelegate? { pageClient?.delegate }

    private func tell(_ body: (NavigationServiceDelegate, NavigationService) -> Void) {
        // A copy: a client may leave while being told.
        for client in Array(clients) {
            if let delegate = client.delegate { body(delegate, client) }
        }
    }

    func repeatLastTick(to client: TripClientService) {
        guard let progress = guidance.lastProgress, let location = guidance.lastKnownLocation else { return }
        client.delegate?.navigationService(client,
                                           didUpdate: progress,
                                           with: location,
                                           rawLocation: service.router.rawLocation ?? location)
    }
}

extension SharedTrip: NavigationServiceDelegate {
    func navigationService(_ service: NavigationService, didUpdate progress: RouteProgress, with location: CLLocation, rawLocation: CLLocation) {
        if pageDelegate == nil {
            guidance.take(location: location, rawLocation: rawLocation, router: service.router, voice: voice)
            guidance.lastProgress = progress
        }
        tell { $0.navigationService($1, didUpdate: progress, with: location, rawLocation: rawLocation) }
        TripSession.shared.publishNavState()
    }

    func navigationService(_ service: NavigationService, shouldRerouteFrom location: CLLocation) -> Bool {
        let wasOffRoute = guidance.offRoute
        let allowed: Bool
        if let page = pageDelegate, let client = pageClient {
            allowed = page.navigationService(client, shouldRerouteFrom: location)
        } else {
            allowed = guidance.mayReroute(from: location)
            if allowed { guidance.offRoute = true }
        }
        if guidance.offRoute, !wasOffRoute {
            TripSession.shared.publish(.user_off_route)
            TripSession.shared.publishNavState()
        }
        return allowed
    }

    func navigationService(_ service: NavigationService, willRerouteFrom location: CLLocation) {
        guidance.rerouting = true
        tell { $0.navigationService($1, willRerouteFrom: location) }
        TripSession.shared.publishNavState()
    }

    func navigationService(_ service: NavigationService, modifiedOptionsForReroute options: RouteOptions) -> RouteOptions {
        guard let page = pageDelegate, let client = pageClient else { return options }
        return page.navigationService(client, modifiedOptionsForReroute: options)
    }

    func navigationService(_ service: NavigationService, didRerouteAlong route: Route, at location: CLLocation?, proactive: Bool) {
        guidance.offRoute = false
        guidance.rerouting = false
        tell { $0.navigationService($1, didRerouteAlong: route, at: location, proactive: proactive) }
        TripSession.shared.publish(.reroute_along)
        TripSession.shared.publishNavState()
    }

    func navigationService(_ service: NavigationService, didFailToRerouteWith error: Error) {
        guidance.rerouting = false
        tell { $0.navigationService($1, didFailToRerouteWith: error) }
        TripSession.shared.publish(.failed_to_reroute, data: error.localizedDescription)
        TripSession.shared.publishNavState()
    }

    func navigationService(_ service: NavigationService, didUpdateAlternatives updatedAlternatives: [AlternativeRoute], removedAlternatives: [AlternativeRoute]) {
        tell { $0.navigationService($1, didUpdateAlternatives: updatedAlternatives, removedAlternatives: removedAlternatives) }
        if guidance.fasterAlternative(in: service.router) != nil { TripSession.shared.publish(.faster_route_found) }
        TripSession.shared.publishNavState()
    }

    func navigationService(_ service: NavigationService, didArriveAt waypoint: Waypoint) -> Bool {
        var advances = true
        tell { delegate, client in
            let answer = delegate.navigationService(client, didArriveAt: waypoint)
            if client === pageClient { advances = answer }
        }
        TripSession.shared.publish(.on_arrival, data: "true")
        return advances
    }

    func navigationService(_ service: NavigationService, shouldPreventReroutesWhenArrivingAt waypoint: Waypoint) -> Bool {
        guard let page = pageDelegate, let client = pageClient else {
            return RouteController.DefaultBehavior.shouldPreventReroutesWhenArrivingAtWaypoint
        }
        return page.navigationService(client, shouldPreventReroutesWhenArrivingAt: waypoint)
    }

    func navigationService(_ service: NavigationService, shouldDiscard location: CLLocation) -> Bool {
        guard let page = pageDelegate, let client = pageClient else {
            return RouteController.DefaultBehavior.shouldDiscardLocation
        }
        return page.navigationService(client, shouldDiscard: location)
    }

    func navigationServiceShouldDisableBatteryMonitoring(_ service: NavigationService) -> Bool {
        guard let page = pageDelegate, let client = pageClient else {
            return RouteController.DefaultBehavior.shouldDisableBatteryMonitoring
        }
        return page.navigationServiceShouldDisableBatteryMonitoring(client)
    }

    // MARK: Passed on as they are

    func navigationService(_ service: NavigationService, didFailToUpdateAlternatives error: AlternativeRouteError) {
        tell { $0.navigationService($1, didFailToUpdateAlternatives: error) }
    }

    func navigationService(_ service: NavigationService, didSwitchToCoincidentOnlineRoute coincideRoute: Route) {
        tell { $0.navigationService($1, didSwitchToCoincidentOnlineRoute: coincideRoute) }
    }

    func navigationService(_ service: NavigationService, willTakeAlternativeRoute route: Route, at location: CLLocation?) {
        tell { $0.navigationService($1, willTakeAlternativeRoute: route, at: location) }
    }

    func navigationService(_ service: NavigationService, didTakeAlternativeRouteAt location: CLLocation?) {
        tell { $0.navigationService($1, didTakeAlternativeRouteAt: location) }
    }

    func navigationService(_ service: NavigationService, didFailToTakeAlternativeRouteAt location: CLLocation?) {
        tell { $0.navigationService($1, didFailToTakeAlternativeRouteAt: location) }
    }

    func navigationService(_ service: NavigationService, didRefresh routeProgress: RouteProgress) {
        tell { $0.navigationService($1, didRefresh: routeProgress) }
    }

    func navigationServiceDidFailToRefreshExpiredRoute(_ service: NavigationService) {
        tell { $0.navigationServiceDidFailToRefreshExpiredRoute($1) }
    }

    func navigationService(_ service: NavigationService, willArriveAt waypoint: Waypoint, after remainingTimeInterval: TimeInterval, distance: CLLocationDistance) {
        tell { $0.navigationService($1, willArriveAt: waypoint, after: remainingTimeInterval, distance: distance) }
    }

    func navigationService(_ service: NavigationService, didPassVisualInstructionPoint instruction: VisualInstructionBanner, routeProgress: RouteProgress) {
        tell { $0.navigationService($1, didPassVisualInstructionPoint: instruction, routeProgress: routeProgress) }
    }

    func navigationService(_ service: NavigationService, didPassSpokenInstructionPoint instruction: SpokenInstruction, routeProgress: RouteProgress) {
        tell { $0.navigationService($1, didPassSpokenInstructionPoint: instruction, routeProgress: routeProgress) }
    }

    func navigationServiceDidChangeAuthorization(_ service: NavigationService, didChangeAuthorizationFor locationManager: CLLocationManager) {
        tell { $0.navigationServiceDidChangeAuthorization($1, didChangeAuthorizationFor: locationManager) }
    }

    func navigationService(_ service: NavigationService, willBeginSimulating progress: RouteProgress, becauseOf reason: SimulationIntent) {
        tell { $0.navigationService($1, willBeginSimulating: progress, becauseOf: reason) }
    }

    func navigationService(_ service: NavigationService, didBeginSimulating progress: RouteProgress, becauseOf reason: SimulationIntent) {
        tell { $0.navigationService($1, didBeginSimulating: progress, becauseOf: reason) }
    }

    func navigationService(_ service: NavigationService, willEndSimulating progress: RouteProgress, becauseOf reason: SimulationIntent) {
        tell { $0.navigationService($1, willEndSimulating: progress, becauseOf: reason) }
    }

    func navigationService(_ service: NavigationService, didEndSimulating progress: RouteProgress, becauseOf reason: SimulationIntent) {
        tell { $0.navigationService($1, didEndSimulating: progress, becauseOf: reason) }
    }
}
