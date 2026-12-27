import CarPlay
import CoreLocation
import MapboxCoreNavigation
import MapboxDirections
import MapboxMaps
import MapboxNavigation
import UIKit

/// The map on the car's screen, under Apple's panels.
///
/// It has no location of its own: during a trip it is moved by the shared
/// trip's ticks, and otherwise by `CarIdleLocation`. It is a plain map, so
/// nothing it does starts a Mapbox trip or free-drive session.
@available(iOS 14.0, *)
@MainActor
final class CarMapViewController: UIViewController {
    enum Camera { case following, overview }

    private(set) var camera = Camera.following
    /// The driver has set the zoom. The map goes on following them.
    var isZoomHeld: Bool { heldZoom != nil }
    private var heldZoom: CGFloat?

    private let map = NavigationMapView(frame: CGRect(x: 0, y: 0, width: 800, height: 480), navigationCameraType: .carPlay)
    private var night: Bool
    /// Nothing can be drawn on a style that is still on its way.
    private var styleReady = false
    private var progress: RouteProgress?
    private var location: CLLocation?
    private var arrowStep: Int?
    private var pins: PointAnnotationManager?
    private var stop: CLLocationCoordinate2D?
    private var stillTicks = 0
    private var idleShown: CLLocation?

    /// See `keepDrawing`.
    private var lastFrameAt = Date()
    private var movingSince: Date?

    private static let idleZoom: CGFloat = 14.5
    private static let zooms: ClosedRange<CGFloat> = 11...18

    init(night: Bool) {
        self.night = night
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("not from a storyboard") }

    override func viewDidLoad() {
        super.viewDidLoad()
        // A car's screen gives its touches to Apple's templates.
        view.isUserInteractionEnabled = false
        map.mapView.ornaments.options.compass.visibility = .hidden

        let puck = PacedPuckView(frame: CGRect(x: 0, y: 0, width: 75, height: 75))
        HostMapColor.style(puck)
        map.userLocationStyle = .courseView(puck)
        map.routeLineTracksTraversal = true
        map.showsRelativeDurationOnContinuousAlternativeRoutes = false
        MapPower.setRate(MapPower.moving, on: map.mapView)
        MapPower.quietLocation(of: map)
        map.mapView.mapboxMap.onEvery(event: .styleLoaded) { [weak self] _ in
            self?.styleReady = true
            self?.map.localizeLabels()
            self?.drawRoute()
        }
        map.mapView.mapboxMap.onEvery(event: .renderFrameFinished) { [weak self] _ in self?.lastFrameAt = Date() }
        loadStyle()
        restCamera()
        attachMap()
    }

    private func attachMap() {
        map.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(map)
        NSLayoutConstraint.activate([
            map.topAnchor.constraint(equalTo: view.topAnchor), map.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            map.leadingAnchor.constraint(equalTo: view.leadingAnchor), map.trailingAnchor.constraint(equalTo: view.trailingAnchor),
        ])
    }

    // MARK: Look

    func setNight(_ night: Bool) {
        guard night != self.night else { return }
        self.night = night
        if isViewLoaded { loadStyle() }
    }

    private func loadStyle() {
        styleReady = false
        HostMapColor.style(map, night: night)
        map.mapView.mapboxMap.style.uri = night ? .navigationNight : .navigationDay
    }

    // MARK: No trip

    /// Puts the map on the driver, north up.
    func showIdle(at location: CLLocation) {
        guard progress == nil else { return }
        self.location = location
        MapPower.quietLocation(of: map)
        MapPower.setRate(MapPower.resting, on: map.mapView)
        map.moveUserLocation(to: location, animated: idleShown != nil)
        let options = CameraOptions(center: location.coordinate, padding: view.safeAreaInsets,
                                    zoom: Self.idleZoom, bearing: 0, pitch: 0)
        if idleShown == nil {
            map.mapView.mapboxMap.setCamera(to: options)
        } else {
            map.mapView.camera.ease(to: options, duration: 1)
        }
        idleShown = location
    }

    /// Apple's panels come and go at the edges, and the driver stays in the
    /// middle of what is left.
    override func viewSafeAreaInsetsDidChange() {
        super.viewSafeAreaInsetsDidChange()
        if progress == nil, let location = idleShown { showIdle(at: location) }
    }

    private func restCamera() {
        map.navigationCamera.stop()
        // The other kind follows any trip there is, a page's own as well.
        map.navigationCamera.viewportDataSource = NavigationViewportDataSource(map.mapView, viewportDataSourceType: .raw)
        MapPower.quietLocation(of: map)
    }

    // MARK: A trip

    func beginTrip(_ progress: RouteProgress, at location: CLLocation?, stop: CLLocationCoordinate2D?) {
        loadViewIfNeeded()
        self.stop = stop
        self.progress = progress
        self.location = location ?? self.location
        heldZoom = nil
        camera = .following
        stillTicks = 0
        let viewport = NavigationViewportDataSource(map.mapView, viewportDataSourceType: .active)
        // As on the phone: heading up, with the marker in one place.
        viewport.options.followingCameraOptions.bearingSmoothing.enabled = false
        viewport.options.followingCameraOptions.pitchNearManeuver.enabled = false
        map.navigationCamera.viewportDataSource = viewport
        // Until the first tick the new camera has nowhere to go.
        if let at = self.location ?? progress.route.shape?.coordinates.first.map({ CLLocation(latitude: $0.latitude, longitude: $0.longitude) }) {
            map.mapView.mapboxMap.setCamera(to: CameraOptions(center: at.coordinate, zoom: 15))
            map.moveUserLocation(to: at)
        }
        MapPower.setRate(MapPower.moving, on: map.mapView)
        drawRoute()
        map.navigationCamera.follow()
    }

    func tick(_ progress: RouteProgress, at location: CLLocation) {
        guard self.progress != nil else { return }
        let moved = self.location.map { location.distance(from: $0) > MapPower.still } ?? true
        self.progress = progress
        self.location = location
        MapPower.quietLocation(of: map)
        map.moveUserLocation(to: location, animated: true)
        map.updateRouteLine(routeProgress: progress, coordinate: location.coordinate)
        drawArrow()
        holdCamera()
        stillTicks = moved ? 0 : stillTicks + 1
        MapPower.setRate(stillTicks >= MapPower.stillTicksBeforeRest ? MapPower.resting : MapPower.moving, on: map.mapView)
        keepDrawing(moving: moved)
    }

    func routeChanged(_ progress: RouteProgress) {
        guard self.progress != nil else { return }
        self.progress = progress
        drawRoute()
    }

    func endTrip() {
        guard progress != nil else { return }
        progress = nil
        stop = nil
        heldZoom = nil
        camera = .following
        map.removeRoutes()
        map.removeArrow()
        arrowStep = nil
        pins?.annotations = []
        restCamera()
        if let location = location {
            // Eased to, from where the trip left the map.
            idleShown = idleShown ?? location
            showIdle(at: location)
        }
    }

    /// All of it again: another route, or a style that has dropped it.
    private func drawRoute() {
        guard styleReady, let progress = progress else { return }
        map.updateRouteLine(routeProgress: progress, coordinate: location?.coordinate, shouldRedraw: true)
        arrowStep = nil
        drawArrow()
        drawPin()
    }

    private func drawArrow() {
        guard styleReady, let progress = progress else { return }
        let step = progress.legIndex * 10_000 + progress.currentLegProgress.stepIndex
        guard step != arrowStep else { return }
        arrowStep = step
        if progress.currentLegProgress.followOnStep != nil {
            map.addArrow(route: progress.route, legIndex: progress.legIndex,
                         stepIndex: progress.currentLegProgress.stepIndex + 1)
        } else {
            map.removeArrow()
        }
    }

    /// The phone's marker at the end of the road, pointing at the stop.
    private func drawPin() {
        guard let last = progress?.route.legs.last?.steps.last else { return }
        if pins == nil {
            let manager = map.mapView.annotations.makePointAnnotationManager(id: "car-destination-pin")
            manager.iconRotationAlignment = .map
            manager.iconAllowOverlap = true
            manager.iconIgnorePlacement = true
            pins = manager
        }
        let direction = NavigationFactory.direction(toStopFrom: last.maneuverLocation, step: last, stop: stop)
        var pin = PointAnnotation(coordinate: last.maneuverLocation)
        pin.image = .init(image: NavigationFactory.destinationPinImage(pointing: direction != nil),
                          name: direction != nil ? "car-destination-arrow" : "car-destination-dot")
        pin.iconRotate = direction ?? 0
        pins?.annotations = [pin]
    }

    // MARK: Camera

    func showOverview() {
        guard progress != nil else { return }
        camera = .overview
        letGoOfZoom()
        map.navigationCamera.moveToOverview()
    }

    func recentre() {
        camera = .following
        letGoOfZoom()
        map.navigationCamera.follow()
    }

    func zoom(by steps: CGFloat) {
        guard progress != nil, camera == .following else { return }
        let zoom = (heldZoom ?? map.mapView.cameraState.zoom) + steps
        heldZoom = min(max(zoom, Self.zooms.lowerBound), Self.zooms.upperBound)
        viewport?.options.followingCameraOptions.zoomUpdatesAllowed = false
        holdCamera()
    }

    private var viewport: NavigationViewportDataSource? {
        map.navigationCamera.viewportDataSource as? NavigationViewportDataSource
    }

    private func letGoOfZoom() {
        heldZoom = nil
        viewport?.options.followingCameraOptions.zoomUpdatesAllowed = true
    }

    /// The camera where the driver asked for it, after the SDK's own update.
    private func holdCamera() {
        // The SDK can drop its camera to idle with nobody touching the map.
        if map.navigationCamera.state == .idle {
            camera == .overview ? map.navigationCamera.moveToOverview() : map.navigationCamera.follow()
        }
        guard let zoom = heldZoom, let viewport = viewport else { return }
        viewport.followingCarPlayCamera.zoom = zoom
        // Without its zoom the SDK stops turning the map as well.
        if let course = location?.course, course >= 0 { viewport.followingCarPlayCamera.bearing = course }
        map.navigationCamera.viewportDataSource(viewport, didUpdate: [
            CameraOptions.followingCarPlayCamera: viewport.followingCarPlayCamera,
        ])
    }

    /// The map SDK stops drawing when the app stops being active, which it
    /// also takes from the phone, and starts again only when this screen
    /// itself comes back. Should the car's map have stopped while the car
    /// still shows it and the driver moves, taking it off the window and
    /// putting it back starts it.
    private func keepDrawing(moving: Bool) {
        guard moving, (view.window as? CPWindow)?.templateApplicationScene?.activationState == .foregroundActive else {
            movingSince = nil
            return
        }
        let now = Date()
        let since = movingSince ?? now
        movingSince = since
        guard now.timeIntervalSince(max(since, lastFrameAt)) > 5 else { return }
        NSLog("flutter_mapbox_navigation: the car's map had stopped drawing; started again")
        movingSince = nil
        map.removeFromSuperview()
        attachMap()
    }
}

/// Where the driver is while no trip runs. Off during a trip, which has its
/// own; never asks for permission.
@available(iOS 14.0, *)
@MainActor
final class CarIdleLocation: NSObject, CLLocationManagerDelegate {
    private let manager = CLLocationManager()
    private let onFix: (CLLocation) -> Void
    private(set) var isOn = false

    init(onFix: @escaping (CLLocation) -> Void) {
        self.onFix = onFix
        super.init()
        manager.desiredAccuracy = kCLLocationAccuracyNearestTenMeters
        manager.distanceFilter = 10
        manager.delegate = self
    }

    func set(on: Bool) {
        guard on != isOn else { return }
        isOn = on
        on ? start() : manager.stopUpdatingLocation()
    }

    private func start() {
        guard [.authorizedAlways, .authorizedWhenInUse].contains(manager.authorizationStatus) else { return }
        if let last = manager.location { onFix(last) }
        manager.startUpdatingLocation()
    }

    // Called on the main thread, where the manager was made.
    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let last = locations.last, last.horizontalAccuracy >= 0 else { return }
        MainActor.assumeIsolated { if isOn { onFix(last) } }
    }

    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        MainActor.assumeIsolated { if isOn { start() } }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {}
}
