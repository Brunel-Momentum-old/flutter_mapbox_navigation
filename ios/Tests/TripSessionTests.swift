// Simulator tests for the shared trip and for a page's own trip.
//
// Not part of the pod, and the example app has no test target: add this
// file to the unit-test target of an app that uses the plugin. They need a
// Flutter window (the app as test host) and any well-formed access token.
// With a token Mapbox does not accept, its billing check stops the process
// a few seconds after the first trip, so run one test per process then.

import CoreLocation
import Flutter
import MapboxCoreNavigation
import MapboxDirections
import MapboxNavigation
import UIKit
import XCTest
@testable import flutter_mapbox_navigation

/// Answers every route request on the spot; nothing else is touched.
final class RouteStub: URLProtocol {
    static var fails = false
    override class func canInit(with request: URLRequest) -> Bool {
        request.url?.path.contains("/directions/v5/") == true
    }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        let body = Self.fails ? #"{"code":"NoRoute","message":"No route found"}"# : fixtureRoute
        let answer = HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil,
                                     headerFields: ["Content-Type": "application/json"])!
        client?.urlProtocol(self, didReceive: answer, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(body.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
}

final class TripSessionTests: XCTestCase {
    private var session: TripSession { TripSession.shared }
    private var host: FlutterViewController {
        UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.flatMap { $0.windows }
            .compactMap { $0.rootViewController as? FlutterViewController }.first
            ?? (UIApplication.shared.delegate!.window!!.rootViewController as! FlutterViewController)
    }

    override class func setUp() {
        URLProtocol.registerClass(RouteStub.self)
    }

    override func setUp() {
        RouteStub.fails = false
        turn { session.end() }
    }

    override func tearDown() {
        turn { session.end() }
        wait(0.5)
    }

    // MARK: Helpers

    /// One turn of the main run loop, as every call from Dart or the car
    /// is: what it let go of is gone afterwards. A test method is itself a
    /// single turn, which would keep closed screens alive to its end.
    private func turn(_ body: () -> Void) { autoreleasepool(invoking: body) }

    private func wait(_ seconds: TimeInterval) {
        turn { RunLoop.main.run(until: Date().addingTimeInterval(seconds)) }
    }

    private func until(_ what: String, _ limit: TimeInterval = 20, _ done: () -> Bool) {
        let end = Date().addingTimeInterval(limit)
        while !done() && Date() < end { wait(0.1) }
        XCTAssert(done(), "timed out: \(what)")
    }

    private func request(_ id: String) -> TripRequest {
        var request = TripRequest(waypoints: [
            Waypoint(coordinate: .init(latitude: 43.65, longitude: -79.38), name: "You"),
            Waypoint(coordinate: .init(latitude: fixtureEnd.0, longitude: fixtureEnd.1), name: "Sam"),
        ], destinationId: id)
        request.simulatesRoute = true
        return request
    }

    private func startTrip(_ id: String = "a") {
        var answer: Result<Void, TripError>?
        turn { session.start(request(id)) { answer = $0 } }
        until("start answered") { answer != nil }
        if case let .failure(error)? = answer { XCTFail("\(error)") }
    }

    private var left: CLLocationDistance {
        session.navigationService?.router.routeProgress.distanceRemaining ?? -1
    }

    private func assertDriving(_ note: String) {
        let before = left
        until("still driving: \(note)", 15) { left >= 0 && left < before - 5 }
        print("TRIPCHECK \(note): \(Int(before)) m -> \(Int(left)) m")
    }

    private func page(_ id: Int64, _ events: @escaping (String) -> Void = { _ in }) -> FlutterMapboxNavigationView {
        let page = FlutterMapboxNavigationView(messenger: host.binaryMessenger, frame: host.view.bounds,
                                               viewId: id, args: ["simulateRoute": true] as NSDictionary)
        turn { host.view.addSubview(page.view()) }
        _ = page.onListen(withArguments: nil) { events("\($0 ?? "")") }
        return page
    }

    private let stops: NSDictionary = ["simulateRoute": true, "wayPoints": [
        0: ["Order": 0, "Name": "You", "Latitude": 43.65, "Longitude": -79.38],
        1: ["Order": 1, "Name": "Sam", "Latitude": fixtureEnd.0, "Longitude": fixtureEnd.1],
    ] as NSDictionary]

    /// `buildRoute` and `startNavigation`, as a page has always done.
    private func startOwnTrip(on page: FlutterMapboxNavigationView) {
        var built: Any?, started: Any?
        turn { page.buildRoute(arguments: stops) { built = $0 } }
        until("built") { built != nil }
        XCTAssertEqual(built as? Bool, true)
        turn { page.startEmbeddedNavigation(arguments: stops) { started = $0 } }
        until("started") { started != nil }
        XCTAssertEqual(started as? Bool, true)
    }

    private func finished(_ events: [String]) -> Int {
        events.filter { $0.contains("navigation_finished") || $0.contains("navigation_cancelled") }.count
    }

    // MARK: A page's own trip taken over

    func testAnotherPagesStartTellsThePageOnce() {
        var first: [String] = [], second: [String] = []
        let a = page(920) { first.append($0) }
        let b = page(921) { second.append($0) }
        startOwnTrip(on: a)
        wait(0.5)
        XCTAssertEqual(finished(first), 0)
        startOwnTrip(on: b)
        wait(0.5)
        XCTAssertEqual(finished(first), 1)
        XCTAssertNil(a._navigationViewController)
        XCTAssertEqual(finished(second), 0)
        XCTAssertNotNil(b._navigationViewController)
        turn { b.endNavigation(result: nil) }
        XCTAssertEqual(finished(first), 1)
        turn { a.view().removeFromSuperview(); b.view().removeFromSuperview() }
    }

    /// A re-target builds and starts again on the page that is up.
    func testTheSamePageStartingAgainIsNotToldItFinished() {
        var events: [String] = []
        let p = page(922) { events.append($0) }
        startOwnTrip(on: p)
        wait(0.5)
        weak var old = p._navigationViewController?.navigationService
        startOwnTrip(on: p)
        XCTAssertEqual(finished(events), 0)
        XCTAssertNil(old)
        XCTAssertNotNil(p._navigationViewController)
        let ticks = events.filter { $0.contains("nav_state") }.count
        until("the new trip ticks") { events.filter { $0.contains("nav_state") }.count > ticks + 1 }
        turn { p.endNavigation(result: nil) }
        XCTAssertEqual(finished(events), 1)
        turn { p.view().removeFromSuperview() }
    }

    // MARK: No shared trip

    func testAPagesOwnTripSaysNothingOnTheTripChannel() {
        let channel = TripChannel()
        session.add(channel)
        var sent: [String] = []
        var notes = 0
        let watch = NotificationCenter.default.addObserver(
            forName: TripSession.didChangeNotification, object: nil, queue: nil) { _ in notes += 1 }
        _ = channel.onListen(withArguments: nil) { sent.append("\($0 ?? "")") }
        let before = session.state

        let p = page(923)
        startOwnTrip(on: p)
        wait(1)
        // Its own voice, untouched by an end() that had nothing to end.
        XCTAssertNotNil(p._navigationViewController?.voiceController)
        XCTAssertNil(session.voiceController)
        turn { p.endNavigation(result: nil) }
        turn { session.end() }
        wait(0.2)

        XCTAssertEqual(sent, [])
        XCTAssertEqual(notes, 0)
        XCTAssertEqual(session.state, before)
        _ = channel.onCancel(withArguments: nil)
        NotificationCenter.default.removeObserver(watch)
        turn { p.view().removeFromSuperview() }
    }
}

let fixtureRoute = #"""
{"code": "Ok", "uuid": "local-fixture", "waypoints": [{"name": "You", "location": [-79.38, 43.65], "distance": 0}, {"name": "Sam", "location": [-79.3676, 43.668], "distance": 0}], "routes": [{"weight_name": "auto", "weight": 230, "duration": 230, "distance": 3000, "voiceLocale": "en-CA", "geometry": "_|dgrA~`~kvCc[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[??we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@", "legs": [{"summary": "First St, Second Ave", "weight": 230, "duration": 230, "distance": 3000, "via_waypoints": [], "admins": [{"iso_3166_1": "CA", "iso_3166_1_alpha3": "CAN"}], "steps": [{"maneuver": {"type": "depart", "instruction": "Drive north on First St.", "bearing_before": 0, "bearing_after": 0, "location": [-79.38, 43.65]}, "geometry": "_|dgrA~`~kvCc[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?c[?", "name": "First St", "mode": "driving", "driving_side": "right", "duration": 150, "distance": 2000, "weight": 150, "intersections": [{"location": [-79.38, 43.65], "bearings": [0], "entry": [true], "out": 0, "geometry_index": 0}], "bannerInstructions": [{"distanceAlongGeometry": 2000, "primary": {"text": "Second Ave", "components": [{"text": "Second Ave", "type": "text"}], "type": "turn", "modifier": "right"}, "secondary": null, "sub": null}], "voiceInstructions": [{"distanceAlongGeometry": 1990, "announcement": "Drive north on First Street.", "ssmlAnnouncement": "<speak>Drive north on First Street.</speak>"}, {"distanceAlongGeometry": 200, "announcement": "Turn right onto Second Avenue.", "ssmlAnnouncement": "<speak>Turn right onto Second Avenue.</speak>"}]}, {"maneuver": {"type": "turn", "modifier": "right", "instruction": "Turn right onto Second Ave.", "bearing_before": 0, "bearing_after": 90, "location": [-79.38, 43.668]}, "geometry": "_ahhrA~`~kvC?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@?we@", "name": "Second Ave", "mode": "driving", "driving_side": "right", "duration": 80, "distance": 1000, "weight": 80, "intersections": [{"location": [-79.38, 43.668], "bearings": [90, 180], "entry": [true, false], "out": 0, "geometry_index": 40, "in": 1}], "bannerInstructions": [{"distanceAlongGeometry": 1000, "primary": {"text": "You will arrive", "components": [{"text": "You will arrive", "type": "text"}], "type": "arrive", "modifier": "straight"}, "secondary": null, "sub": null}], "voiceInstructions": [{"distanceAlongGeometry": 990, "announcement": "In one kilometre you will arrive.", "ssmlAnnouncement": "<speak>In one kilometre you will arrive.</speak>"}, {"distanceAlongGeometry": 100, "announcement": "You have arrived.", "ssmlAnnouncement": "<speak>You have arrived.</speak>"}]}, {"maneuver": {"type": "arrive", "instruction": "You have arrived.", "bearing_before": 90, "bearing_after": 0, "location": [-79.3676, 43.668]}, "geometry": "_ahhrA~yekvC??", "name": "Second Ave", "mode": "driving", "driving_side": "right", "duration": 0, "distance": 0, "weight": 0, "intersections": [{"location": [-79.3676, 43.668], "bearings": [270], "entry": [true], "in": 0, "geometry_index": 60}], "bannerInstructions": [], "voiceInstructions": []}]}]}]}
"""#
let fixtureEnd = (43.668, -79.3676)
