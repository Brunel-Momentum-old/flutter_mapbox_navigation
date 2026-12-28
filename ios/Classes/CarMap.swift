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
    enum Camera { case following, overview, stops }

    private(set) var camera = Camera.following
    /// The driver has set the zoom. The map goes on following them.
    var isZoomHeld: Bool { heldZoom != nil }
    private var heldZoom: CGFloat?

    private let map = NavigationMapView(frame: CGRect(x: 0, y: 0, width: 800, height: 480), navigationCameraType: .carPlay)
    private var night: Bool
    /// Nothing can be drawn on a style that is still on its way.
    private var styleReady = false
    private(set) var progress: RouteProgress?
    private var location: CLLocation?
    private var arrowStep: Int?
    private var pins: PointAnnotationManager?
    private var stop: CLLocationCoordinate2D?
    private var stillTicks = 0
    private var idleShown: CLLocation?

    /// See `keepDrawing`.
    private var lastFrameAt = Date()
    private var movingSince: Date?

    private let speedSign = CarSpeedSign()
    private let clear = UIView()
    private weak var clearedWindow: UIWindow?
    private var signsEdge: NSLayoutConstraint?
    /// How far Apple's round buttons reach in from the right.
    private(set) var buttonsWidth: CGFloat = 0
    private let addressCard = CarAddressCard()

    /// The driver's own choice on the phone: the pin, or the truck.
    var marker = DriverMarker() { didSet { if marker != oldValue, isViewLoaded { applyMarker() } } }
    private let truck = TruckLocationFeed()
    private var truckLayers = 0
    private var truckWatch: Cancelable?

    /// What to say of the stop driven to, and the number on its door.
    var address: [String] = [] { didSet { if address != oldValue { drawSigns() } } }
    var doorNumber: String?
    private var limit: CarSpeedSign.Limit?
    /// Where the driver goes first, and what comes after. Shown until the
    /// last leg.
    var via: [String] = [] { didSet { if via != oldValue { drawSigns() } } }
    private var door = CarDoor()
    /// The map has come in close for the door.
    private var doorShown = false
    private var doorLit = false
    /// The side last known: right beside the stop it can no longer be told.
    private var lastSide: String?
    private var doorTries = 0
    private var doorPoints: PointAnnotationManager?
    private var doorRing: PolygonAnnotationManager?
    private var houseNumbers: String?

    private(set) var stops: [CarMapStop] = []
    private var stopsLine: [CLLocationCoordinate2D] = []
    private var stopPins: PointAnnotationManager?
    private var stopLines: PolylineAnnotationManager?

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
        placeMapMaker()

        applyMarker()
        map.routeLineTracksTraversal = true
        map.showsRelativeDurationOnContinuousAlternativeRoutes = false
        MapPower.setRate(MapPower.moving, on: map.mapView)
        MapPower.quietLocation(of: map)
        map.mapView.mapboxMap.onEvery(event: .styleLoaded) { [weak self] _ in
            self?.styleReady = true
            self?.map.localizeLabels()
            self?.truck.refresh()
            self?.drawRoute()
            self?.drawStops()
        }
        map.mapView.mapboxMap.onEvery(event: .renderFrameFinished) { [weak self] _ in self?.lastFrameAt = Date() }
        loadStyle()
        restCamera()
        attachMap()
        addSigns()
    }

    private func attachMap() {
        map.translatesAutoresizingMaskIntoConstraints = false
        // Under the signs, also when it is put back (`keepDrawing`).
        view.insertSubview(map, at: 0)
        NSLayoutConstraint.activate([
            map.topAnchor.constraint(equalTo: view.topAnchor), map.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            map.leadingAnchor.constraint(equalTo: view.leadingAnchor), map.trailingAnchor.constraint(equalTo: view.trailingAnchor),
        ])
    }

    /// Top right, under Apple's buttons: they and its panels come off the safe
    /// area. The speed limit keeps the corner until an address takes it.
    private func addSigns() {
        let safe = view.safeAreaLayoutGuide
        let signs = UIStackView(arrangedSubviews: [addressCard, speedSign])
        signs.axis = .vertical
        signs.alignment = .trailing
        signs.spacing = 8
        signs.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(signs)
        let signsEdge = signs.trailingAnchor.constraint(equalTo: safe.trailingAnchor, constant: -8)
        self.signsEdge = signsEdge
        NSLayoutConstraint.activate([
            signs.topAnchor.constraint(equalTo: safe.topAnchor, constant: 8),
            signsEdge,
        ])
    }

    /// The map maker's name and its (i) must stay on the map: side by side in
    /// the bottom right corner, on one line. The (i) is somewhere in a box
    /// of 44 by 44: at the bottom on a phone, in the middle on a car's screen.
    private func placeMapMaker() {
        let box = map.mapView.ornaments.attributionButton
        box.layoutIfNeeded()
        let icon = Self.picture(in: box).map { $0.convert($0.bounds, to: box) } ?? CGRect(x: 11, y: 22, width: 22, height: 22)
        var options = map.mapView.ornaments.options
        // The name is 21 high, 6 off the bottom.
        let middle: CGFloat = 6 + 10.5
        options.attributionButton.position = .bottomTrailing
        options.attributionButton.margins = CGPoint(x: buttonsWidth + 6 - (44 - icon.maxX), y: middle - (44 - icon.midY))
        options.logo.position = .bottomTrailing
        options.logo.margins = CGPoint(x: buttonsWidth + 6 + icon.width + 5, y: 6)
        let now = map.mapView.ornaments.options
        guard options.attributionButton.margins != now.attributionButton.margins || options.logo.margins != now.logo.margins
            || now.logo.position != .bottomTrailing else { return }
        map.mapView.ornaments.options = options
    }

    static func picture(in view: UIView) -> UIImageView? {
        if let image = view as? UIImageView, image.bounds.width > 0 { return image }
        view.layoutIfNeeded()
        return view.subviews.lazy.compactMap { picture(in: $0) }.first
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        if let window = view.window as? CPWindow, clearedWindow !== window {
            clearedWindow = window
            keepClear(of: window.mapButtonSafeAreaLayoutGuide)
        }
        if clear.superview != nil, clear.frame.width > 0 {
            let width = max(0, (view.safeAreaLayoutGuide.layoutFrame.maxX - clear.frame.maxX).rounded())
            if width != buttonsWidth, width < view.bounds.width / 2 {
                buttonsWidth = width
                signsEdge?.constant = -8 - width
            }
        }
        // Never under Apple's turn panel, which the safe area leaves out.
        addressCard.room = view.safeAreaLayoutGuide.layoutFrame.width - buttonsWidth - 16
        placeMapMaker()
    }

    /// Apple's round buttons come and go down the right edge. `clear` is the
    /// map they leave free; it changing size lays this view out again.
    func keepClear(of guide: UILayoutGuide) {
        clear.removeFromSuperview()
        clear.isHidden = true
        clear.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(clear)
        NSLayoutConstraint.activate([
            clear.leadingAnchor.constraint(equalTo: guide.leadingAnchor), clear.topAnchor.constraint(equalTo: guide.topAnchor),
            clear.trailingAnchor.constraint(equalTo: guide.trailingAnchor), clear.bottomAnchor.constraint(equalTo: guide.bottomAnchor),
        ])
    }

    /// Nil hides the sign: no limit known, or nobody knows where we are.
    func show(limit: CarSpeedSign.Limit?, over: Bool = false) {
        self.limit = limit
        speedSign.isOver = over
        drawSigns()
    }

    private func drawSigns() {
        let driving = progress != nil && camera != .stops
        speedSign.limit = driving ? limit : nil
        if driving, !via.isEmpty { return addressCard.lines = via }
        guard driving, door.isOn, !address.isEmpty else { return addressCard.lines = [] }
        var lines = [address[0]]
        let rest = Array(address.dropFirst()) + (doorSide.map { ["on your \($0)"] } ?? [])
        if !rest.isEmpty { lines.append(rest.joined(separator: " · ")) }
        addressCard.lines = lines
    }

    // MARK: The driver's marker

    private func applyMarker() {
        truckWatch?.cancel()
        truckWatch = nil
        if let style = marker.style {
            if let location = location { truck.push(location) }
            map.mapView.location.overrideLocationProvider(with: truck)
            map.userLocationStyle = style
            truckLayers = 0
            truckWatch = map.mapView.mapboxMap.onEvery(event: .mapLoadingError) { [weak self] event in
                // The model would not load: the pin, never no marker.
                let message = "\(event.payload.error)".lowercased()
                guard let self = self, self.marker.truck, event.payload.sourceId == "puck-model-source"
                    || message.contains("gltf") || message.contains("model") else { return }
                NSLog("flutter_mapbox_navigation: the car's truck failed (\(message)); using the pin")
                self.marker.truck = false
            }
        } else {
            let puck = PacedPuckView(frame: CGRect(x: 0, y: 0, width: 75, height: 75))
            HostMapColor.style(puck)
            map.userLocationStyle = .courseView(puck)
            if let location = location { map.moveUserLocation(to: location) }
        }
        MapPower.quietLocation(of: map)
    }

    private func moveMarker(to location: CLLocation, animated: Bool) {
        map.moveUserLocation(to: location, animated: animated)
        guard marker.showsTruck else { return }
        truck.push(location)
        // Back on top of whatever was drawn since, only when layers came or
        // went.
        let style = map.mapView.mapboxMap.style
        let layers = style.allLayerIdentifiers
        guard layers.count != truckLayers else { return }
        truckLayers = layers.count
        if layers.last?.id != NavigationFactory.truckLayerId, style.layerExists(withId: NavigationFactory.truckLayerId) {
            try? style.moveLayer(withId: NavigationFactory.truckLayerId, to: .default)
        }
    }

    // MARK: Look

    func setNight(_ night: Bool) {
        guard night != self.night else { return }
        self.night = night
        if isViewLoaded { loadStyle() }
    }

    private func loadStyle() {
        styleReady = false
        houseNumbers = nil
        doorLit = false
        doorTries = 0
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
        moveMarker(to: location, animated: idleShown != nil)
        guard camera != .stops else { return idleShown = location }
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
        if camera == .stops { return fitStops() }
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
        clearStops()
        camera = .following
        leaveDoor()
        door = CarDoor()
        limit = nil
        stillTicks = 0
        let viewport = NavigationViewportDataSource(map.mapView, viewportDataSourceType: .active)
        // As on the phone: heading up, with the marker in one place.
        viewport.options.followingCameraOptions.bearingSmoothing.enabled = false
        viewport.options.followingCameraOptions.pitchNearManeuver.enabled = false
        map.navigationCamera.viewportDataSource = viewport
        // Until the first tick the new camera has nowhere to go.
        if let at = self.location ?? progress.route.shape?.coordinates.first.map({ CLLocation(latitude: $0.latitude, longitude: $0.longitude) }) {
            map.mapView.mapboxMap.setCamera(to: CameraOptions(center: at.coordinate, zoom: 15))
            moveMarker(to: at, animated: false)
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
        moveMarker(to: location, animated: true)
        map.updateRouteLine(routeProgress: progress, coordinate: location.coordinate)
        drawArrow()
        if !door.isOn { lastSide = nil }
        door.update(remaining: progress.distanceRemaining, finalLeg: progress.isFinalLeg)
        updateDoor()
        drawSigns()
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
        leaveDoor()
        door = CarDoor()
        limit = nil
        stop = nil
        heldZoom = nil
        if camera != .stops { camera = .following }
        drawSigns()
        map.removeRoutes()
        map.removeArrow()
        drawSignsOnRoad()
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
        drawSignsOnRoad()
        drawArrow()
        drawPin()
    }

    /// Lights and stop signs along the way. Not over the whole route's pins.
    private func drawSignsOnRoad() {
        guard styleReady else { return }
        CarRoadSigns.draw(camera == .stops ? [] : progress.map { CarRoadSigns.signs(on: $0.route) } ?? [], on: map.mapView)
    }

    private func drawArrow() {
        guard styleReady, camera != .stops, let progress = progress else { return }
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
        // The whole route has a pin of its own for the stop.
        guard camera != .stops, let last = progress?.route.legs.last?.steps.last else { return }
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
        // A stop on the way has a dot of its own.
        let between = progress?.route.legs.dropLast().compactMap { $0.steps.last } ?? []
        pins?.annotations = [pin] + between.map {
            var dot = PointAnnotation(coordinate: $0.maneuverLocation)
            dot.image = .init(image: NavigationFactory.destinationPinImage(pointing: false), name: "car-destination-dot")
            return dot
        }
    }

    // MARK: Camera

    func showOverview() {
        guard progress != nil else { return }
        leaveDoor()
        camera = .overview
        letGoOfZoom()
        map.navigationCamera.moveToOverview()
    }

    func recentre() {
        camera = .following
        letGoOfZoom()
        map.navigationCamera.follow()
        updateDoor()
    }

    func zoom(by steps: CGFloat) {
        if camera == .stops {
            let zoom = min(max(map.mapView.cameraState.zoom + steps, 8), Self.zooms.upperBound)
            map.mapView.camera.ease(to: CameraOptions(zoom: zoom), duration: 0.3)
            return
        }
        // The driver's zoom, not the door's.
        leaveDoor()
        guard progress != nil, camera == .following else { return }
        let zoom = (heldZoom ?? map.mapView.cameraState.zoom) + steps
        heldZoom = min(max(zoom, Self.zooms.lowerBound), Self.zooms.upperBound)
        viewport?.options.followingCameraOptions.zoomUpdatesAllowed = false
        holdCamera()
    }

    // MARK: At the door

    private var doorSide: String? {
        lastSide = sideNow ?? lastSide
        return lastSide
    }

    private var sideNow: String? {
        switch progress?.currentLegProgress.leg.steps.last?.maneuverDirection {
        case .left, .sharpLeft, .slightLeft: return "left"
        case .right, .sharpRight, .slightRight: return "right"
        default:
            guard let location = location, let stop = stop else { return nil }
            return CarDoor.side(from: location, to: stop)
        }
    }

    /// Every tick: the camera close in on the last of the road, the house
    /// numbers, and the stop's building in green once the map has it.
    private func updateDoor() {
        guard door.isOn, camera == .following, heldZoom == nil, let location = location, let stop = stop else {
            return leaveDoor()
        }
        if !doorShown {
            doorShown = true
            map.navigationCamera.stop()
        }
        let height = max(80, view.bounds.height - view.safeAreaInsets.top - view.safeAreaInsets.bottom)
        let metres = location.distance(from: CLLocation(latitude: stop.latitude, longitude: stop.longitude))
        var padding = view.safeAreaInsets
        // The driver low on the screen, and the stop below the address.
        padding.top += height * 0.6
        let ahead = height * 0.8 - (addressCard.isHidden ? 8 : addressCard.bounds.height + 16) - 16
        map.mapView.camera.ease(to: CameraOptions(
            center: location.coordinate, padding: padding,
            zoom: CarDoor.zoom(metres: metres, height: ahead, latitude: location.coordinate.latitude),
            bearing: location.course >= 0 ? location.course : nil, pitch: 20), duration: 1, curve: .linear, completion: nil)
        guard styleReady else { return }
        NavigationFactory.drawHouseNumbers(on: map.mapView, night: night, own: doorNumber, stop: stop, key: &houseNumbers)
        guard !doorLit, doorTries < 12 else { return }
        doorTries += 1
        let tries = doorTries
        map.highlightBuildings(at: [stop], in3D: false) { [weak self] found in
            guard let self = self, self.doorShown else { return }
            if found {
                self.doorLit = true
                self.brightenDoor()
            }
            self.markDoor(at: stop, ring: !found && tries >= 4)
        }
    }

    /// The phone's pale green is lost among the car map's colours. On the
    /// layer itself: the SDK's own colour for it is shared with the phone.
    private func brightenDoor() {
        let style = map.mapView.mapboxMap.style
        guard let lit = style.allLayerIdentifiers.first(where: { $0.id.hasSuffix("_buildingExtrusionLayer") }) else { return }
        do {
            try style.setLayerProperty(for: lit.id, property: "fill-extrusion-color", value: "#3FA468")
            try style.setLayerProperty(for: lit.id, property: "fill-extrusion-opacity", value: 0.95)
        } catch {
            NSLog("flutter_mapbox_navigation: the stop's building keeps its pale green: \(error)")
        }
    }

    /// The number on the house, and a green spot where the map has no
    /// building to light.
    private func markDoor(at stop: CLLocationCoordinate2D, ring: Bool) {
        if doorRing == nil { doorRing = map.mapView.annotations.makePolygonAnnotationManager(id: "car-door-ring") }
        if doorPoints == nil {
            doorPoints = map.mapView.annotations.makePointAnnotationManager(id: "car-door-number")
            doorPoints?.iconAllowOverlap = true
        }
        var spot = PolygonAnnotation(polygon: Polygon([NavigationFactory.circle(around: stop, radius: 15)]))
        spot.fillColor = StyleColor(HostMapColor.buildingFill)
        spot.fillOpacity = 0.55
        spot.fillOutlineColor = StyleColor(HostMapColor.green)
        doorRing?.annotations = ring ? [spot] : []
        guard let number = doorNumber, !number.isEmpty else {
            doorPoints?.annotations = []
            return
        }
        var badge = PointAnnotation(coordinate: stop)
        // Over the house, not on it: its green is what to look for.
        badge.iconAnchor = .bottom
        badge.iconOffset = [0, -6]
        badge.image = .init(image: NavigationFactory.doorBadgeImage(label: number), name: "car-door-\(number)")
        doorPoints?.annotations = [badge]
    }

    private func leaveDoor() {
        guard doorShown else { return }
        doorShown = false
        doorLit = false
        doorTries = 0
        map.unhighlightBuildings()
        doorPoints?.annotations = []
        doorRing?.annotations = []
        if progress != nil, camera == .following { map.navigationCamera.follow() }
    }

    // MARK: The whole route

    /// Every stop, north up, with a trip running or not. A trip goes on
    /// behind it.
    func showStops(_ stops: [CarMapStop], line: [CLLocationCoordinate2D]) {
        let first = camera != .stops
        guard first || stops != self.stops || line.count != stopsLine.count else { return }
        let moved = first || stops.map(\.number) != self.stops.map(\.number)
        if first { leaveDoor() }
        camera = .stops
        letGoOfZoom()
        map.navigationCamera.stop()
        // Drawn again by the next tick once this is over.
        map.removeArrow()
        arrowStep = nil
        pins?.annotations = []
        (self.stops, stopsLine) = (stops, line)
        drawSigns()
        drawSignsOnRoad()
        drawStops()
        if moved { fitStops() }
    }

    func hideStops() {
        guard camera == .stops else { return }
        clearStops()
        camera = .following
        if progress != nil {
            recentre()
            drawPin()
            drawSigns()
            drawSignsOnRoad()
        } else if let location = location {
            showIdle(at: location)
        }
    }

    private func clearStops() {
        (stops, stopsLine) = ([], [])
        stopPins?.annotations = []
        stopLines?.annotations = []
    }

    private func drawStops() {
        guard styleReady, camera == .stops else { return }
        if stopLines == nil { stopLines = map.mapView.annotations.makePolylineAnnotationManager(id: "car-stops-line") }
        if stopPins == nil {
            stopPins = map.mapView.annotations.makePointAnnotationManager(id: "car-stops")
            stopPins?.iconAllowOverlap = true
        }
        if stopsLine.count > 1 {
            var line = PolylineAnnotation(lineCoordinates: stopsLine)
            line.lineColor = StyleColor(HostMapColor.route)
            line.lineWidth = 4
            line.lineOpacity = 0.75
            stopLines?.annotations = [line]
        } else {
            stopLines?.annotations = []
        }
        // The next one last, on top of any it shares a corner with.
        let order: [CarMapStop.State] = [.done, .open, .next]
        stopPins?.annotations = order.flatMap { state in
            stops.filter { $0.state == state }.reversed().map { stop in
                var pin = PointAnnotation(coordinate: stop.coordinate)
                pin.image = .init(image: stop.pin, name: stop.pinName)
                return pin
            }
        }
    }

    private func fitStops() {
        // What is left to do, and the driver; all of them once it is done.
        let open = stops.filter { $0.state != .done }
        var all = (open.isEmpty ? stops : open).map(\.coordinate)
        guard !all.isEmpty else { return }
        if let location = location { all.append(location.coordinate) }
        var padding = view.safeAreaInsets
        padding.top += 24; padding.left += 24; padding.bottom += 24; padding.right += 24
        var options = map.mapView.mapboxMap.camera(for: all, padding: padding, bearing: 0, pitch: 0)
        options.zoom = min(options.zoom ?? 13, 15.5)
        map.mapView.camera.ease(to: options, duration: 0.8)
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
        guard camera != .stops, !doorShown else { return }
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
