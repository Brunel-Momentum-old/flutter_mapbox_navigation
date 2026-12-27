import Flutter
import UIKit
import MapboxMaps
import MapboxDirections
import MapboxCoreNavigation
import MapboxNavigation

public class FlutterMapboxNavigationView : NavigationFactory, FlutterPlatformView
{
    let frame: CGRect
    let viewId: Int64

    let messenger: FlutterBinaryMessenger
    let channel: FlutterMethodChannel
    let eventChannel: FlutterEventChannel

    var navigationMapView: NavigationMapView!
    /// The base map's own location provider, kept while that map is
    /// covered and resting (`restBaseMap`).
    var _baseMapLocationProvider: LocationProvider?
    var arguments: NSDictionary?

    var routeResponse: RouteResponse?
    var selectedRouteIndex = 0
    var routeOptions: NavigationRouteOptions?
    var navigationService: NavigationService!
    /// This page's hold on the shared trip, while it is attached.
    var tripClient: TripClientService?

    var _mapInitialized = false;
    var locationManager = CLLocationManager()

    private let passiveLocationManager = PassiveLocationManager()
    private lazy var passiveLocationProvider = PassiveLocationProvider(locationManager: passiveLocationManager)

    init(messenger: FlutterBinaryMessenger, frame: CGRect, viewId: Int64, args: Any?)
    {
        self.frame = frame
        self.viewId = viewId
        self.arguments = args as! NSDictionary?

        self.messenger = messenger
        self.channel = FlutterMethodChannel(name: "flutter_mapbox_navigation/\(viewId)", binaryMessenger: messenger)
        self.eventChannel = FlutterEventChannel(name: "flutter_mapbox_navigation/\(viewId)/events", binaryMessenger: messenger)

        super.init()

        // Through a go-between that holds this view weakly. The engine
        // keeps its stream handler for good; handed the view itself, it
        // kept every trip's view, map and navigation service alive for
        // the life of the app.
        self.eventChannel.setStreamHandler(WeakStreamHandler(self))

        self.channel.setMethodCallHandler { [weak self](call, result) in

            guard let strongSelf = self else { return }

            let arguments = call.arguments as? NSDictionary

            if(call.method == "getPlatformVersion")
            {
                result("iOS " + UIDevice.current.systemVersion)
            }
            else if(call.method == "buildRoute")
            {
                strongSelf.buildRoute(arguments: arguments, flutterResult: result)
            }
            else if(call.method == "clearRoute")
            {
                strongSelf.clearRoute(arguments: arguments, result: result)
            }
            else if(call.method == "getDistanceRemaining")
            {
                result(strongSelf._distanceRemaining)
            }
            else if(call.method == "getDurationRemaining")
            {
                result(strongSelf._durationRemaining)
            }
            else if(call.method == "finishNavigation")
            {
                strongSelf.endNavigation(result: result)
            }
            else if(call.method == "attachToTrip")
            {
                strongSelf.attachToTrip(result: result)
            }
            else if(call.method == "detachFromTrip")
            {
                let attached = strongSelf.tripClient != nil || TripSession.shared.isMovingOver(strongSelf)
                TripSession.shared.stayBehind(strongSelf)
                strongSelf.leaveTrip()
                result(attached)
            }
            else if(call.method == "startFreeDrive")
            {
                strongSelf.startEmbeddedFreeDrive(arguments: arguments, result: result)
            }
            else if(call.method == "startNavigation")
            {
                strongSelf.startEmbeddedNavigation(arguments: arguments, result: result)
            }
            else if(call.method == "reCenter" || call.method == "recenter"){
                if strongSelf._navigationViewController != nil {
                    strongSelf.recenter()
                } else {
                    strongSelf.navigationMapView?.navigationCamera.follow()
                }
                result(true)
            }
            else if(call.method == "showOverview")
            {
                strongSelf.showOverview()
                result(true)
            }
            else if(call.method == "setMuted")
            {
                strongSelf.setMuted(arguments?["muted"] as? Bool ?? false)
                result(true)
            }
            else if(call.method == "setCameraPadding")
            {
                strongSelf._cameraPaddingTop = CGFloat(arguments?["top"] as? Double ?? 0)
                strongSelf._cameraPaddingBottom = CGFloat(arguments?["bottom"] as? Double ?? 0)
                strongSelf.applyCameraPadding()
                result(true)
            }
            else if(call.method == "setStopPins")
            {
                strongSelf.setStopPins(arguments?["pins"] as? [[String: Any]] ?? [])
                result(true)
            }
            else if(call.method == "setDoorView")
            {
                strongSelf.setDoorView(arguments: arguments)
                result(true)
            }
            else if(call.method == "setNightMode")
            {
                strongSelf.setNightMode(arguments?["night"] as? Bool ?? false)
                result(true)
            }
            else if(call.method == "setMarker")
            {
                strongSelf.setMarker(DriverMarker(arguments: arguments))
                result(true)
            }
            else if(call.method == "setFasterRouteMinimumSaving")
            {
                strongSelf._fasterRouteMinimumSaving = arguments?["seconds"] as? Double ?? defaultFasterRouteMinimumSaving
                strongSelf.emitNavState()
                result(true)
            }
            else if(call.method == "setRouteLook")
            {
                strongSelf.setRouteLook(arguments?["look"] as? String ?? "normal")
                result(true)
            }
            else if(call.method == "acceptFasterRoute")
            {
                strongSelf.acceptFasterRoute(result: result)
            }
            else if(call.method == "declineFasterRoute")
            {
                strongSelf.declineFasterRoute()
                result(true)
            }
            else if(call.method == "setTravelMode")
            {
                strongSelf.setTravelMode(walking: arguments?["walking"] as? Bool ?? false, result: result)
            }
            else
            {
                result("method is not implemented");
            }

        }
    }

    public func view() -> UIView
    {
        if(_mapInitialized)
        {
            return navigationMapView
        }

        setupMapView()

        return navigationMapView
    }

    
    private func setupMapView()
    {
        navigationMapView = NavigationMapView(frame: frame)
        navigationMapView.delegate = self
        setRate(MapPower.moving, on: navigationMapView.mapView)
        _frameTrace?.watch(navigationMapView.mapView, as: "base")

        if(self.arguments != nil)
        {
           
            parseFlutterArguments(arguments: arguments)
            
            if(_mapStyleUrlDay != nil)
            {
                navigationMapView.mapView.mapboxMap.style.uri = StyleURI.init(url: URL(string: _mapStyleUrlDay!)!)
            }

            var currentLocation: CLLocation!

            locationManager.requestWhenInUseAuthorization()

            if(CLLocationManager.authorizationStatus() == .authorizedWhenInUse ||
                CLLocationManager.authorizationStatus() == .authorizedAlways) {
                currentLocation = locationManager.location

            }

            let initialLatitude = arguments?["initialLatitude"] as? Double ?? currentLocation?.coordinate.latitude
            let initialLongitude = arguments?["initialLongitude"] as? Double ?? currentLocation?.coordinate.longitude
            if(initialLatitude != nil && initialLongitude != nil)
            {
                moveCameraToCoordinates(latitude: initialLatitude!, longitude: initialLongitude!)
            }

        }

        if _longPressDestinationEnabled
        {
            let gesture = UILongPressGestureRecognizer(target: self, action: #selector(handleLongPress(_:)))
            gesture.delegate = self
            navigationMapView?.addGestureRecognizer(gesture)
        }
        
        if _enableOnMapTapCallback {
            let onTapGesture = UITapGestureRecognizer(target: self, action: #selector(handleTap(_:)))
            onTapGesture.numberOfTapsRequired = 1
            onTapGesture.delegate = self
            navigationMapView?.addGestureRecognizer(onTapGesture)
        }
    }

    func clearRoute(arguments: NSDictionary?, result: @escaping FlutterResult)
    {
        if routeResponse == nil
        {
            result(true)
            return
        }
        TripSession.shared.callOffStart(of: self)
        if (navigationService != nil) {
            Self.finish(navigationService)
            navigationService = nil
        }
        navigationMapView?.removeRoutes()
        routeResponse = nil
        sendEvent(eventType: MapBoxEventType.navigation_cancelled)
        result(true)
    }

    func buildRoute(arguments: NSDictionary?, flutterResult: @escaping FlutterResult)
    {
        _wayPoints.removeAll()
        isEmbeddedNavigation = true
        sendEvent(eventType: MapBoxEventType.route_building)

        // Every early exit must still reply, or the Dart `await buildRoute()`
        // never completes.
        let failBuild = { [weak self] in
            self?.sendEvent(eventType: MapBoxEventType.route_build_failed)
            flutterResult(false)
        }

        guard let wayPoints = TripRequest.waypoints(from: arguments, keepOrder: _isOptimized) else { failBuild(); return }
        _wayPoints.append(contentsOf: wayPoints)

        parseFlutterArguments(arguments: arguments)
        
        if(_wayPoints.count > 3 && arguments?["mode"] == nil)
        {
            _navigationMode = "driving"
        }

        let routeOptions = TripRequest.routeOptions(waypoints: _wayPoints,
                                                    mode: _navigationMode,
                                                    units: _voiceUnits,
                                                    language: _language,
                                                    alternatives: _alternatives,
                                                    allowsUTurnAtWaypoints: _allowsUTurnAtWayPoints)
        self.routeOptions = routeOptions

        // Generate the route object and draw it on the map
        _ = Directions.shared.calculate(routeOptions) { [weak self] (session, result) in

            guard case let .success(response) = result, let strongSelf = self,
                  let routes = response.routes, !routes.isEmpty else {
                flutterResult(false)
                self?.sendEvent(eventType: MapBoxEventType.route_build_failed)
                return
            }
            strongSelf.routeResponse = response
            strongSelf.selectedRouteIndex = 0
            strongSelf.sendEvent(eventType: MapBoxEventType.route_built, data: strongSelf.encodeRouteResponse(response: response))
            // The map under the trip is always the day one, whatever the
            // last trip left the route colours at.
            if let base = strongSelf.navigationMapView { HostMapColor.style(base, night: false) }
            strongSelf.navigationMapView?.showcase(routes, routesPresentationStyle: .all(shouldFit: true), animated: true)
            flutterResult(true)
        }
    }

    func startEmbeddedFreeDrive(arguments: NSDictionary?, result: @escaping FlutterResult) {

        let locationProvider: LocationProvider = passiveLocationProvider
        navigationMapView.mapView.location.overrideLocationProvider(with: locationProvider)
        passiveLocationProvider.startUpdatingLocation()

        navigationMapView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        navigationMapView.userLocationStyle = .puck2D()

        let navigationViewportDataSource = NavigationViewportDataSource(navigationMapView.mapView)
        navigationViewportDataSource.options.followingCameraOptions.zoomUpdatesAllowed = false
        navigationViewportDataSource.followingMobileCamera.zoom = _zoom
        navigationMapView.navigationCamera.viewportDataSource = navigationViewportDataSource
        result(true)
    }

    /// Host view controller for the embedded NavigationViewController.
    ///
    /// Prefer the view controller that actually owns this platform view (via
    /// the responder chain), then the UIScene-aware root lookup. Never
    /// force-casts: a key window whose root is not the FlutterViewController
    /// (system alert, permission prompt) used to crash here.
    func embeddedHostViewController() -> UIViewController? {
        var responder: UIResponder? = navigationMapView
        while let current = responder {
            if let viewController = current as? UIViewController {
                return viewController
            }
            responder = current.next
        }
        return flutterRootViewController()
    }

    /// Ends and detaches the current embedded session, if any, without
    /// emitting events. Called before a new start so a second start never
    /// stacks a second NavigationViewController / NavigationService on top of
    /// a live one.
    func tearDownEmbeddedNavigation() {
        guard tripClient == nil else {
            leaveTrip()
            return
        }
        guard let previous = _navigationViewController else { return }
        Self.finish(previous.navigationService)
        removeGuidanceView()
        releaseTripObjects()
    }

    func removeGuidanceView() {
        guard let previous = _navigationViewController else { return }
        previous.willMove(toParent: nil)
        previous.view.removeFromSuperview()
        previous.removeFromParent()
        _navigationViewController = nil
    }

    deinit {
        navTrace("view released")
        // Flutter let go of the view without a finishNavigation first.
        if let client = tripClient {
            // A shared trip carries on without this page. The host view
            // controller would keep the guidance view alive.
            removeGuidanceView()
            TripSession.shared.pageLeft(client)
        } else if let live = _navigationViewController {
            Self.finish(live.navigationService)
        }
        eventChannel.setStreamHandler(nil)
        channel.setMethodCallHandler(nil)
    }

    override func releaseTripObjects() {
        super.releaseTripObjects()
        navigationService = nil
        wakeBaseMap()
    }

    func startEmbeddedNavigation(arguments: NSDictionary?, result: @escaping FlutterResult) {
        guard let response = self.routeResponse,
              let routes = response.routes, !routes.isEmpty,
              let routeOptions = self.routeOptions else {
            result(false)
            return
        }
        guard navigationMapView != nil, let hostViewController = embeddedHostViewController() else {
            sendEvent(eventType: MapBoxEventType.route_build_failed, data: "Could not find a view controller to host navigation")
            result(FlutterError(code: "NO_FLUTTER_VC", message: "Could not find a view controller to host navigation", details: nil))
            return
        }
        if selectedRouteIndex >= routes.count {
            selectedRouteIndex = 0
        }

        // Double start: end the live session before building a new service.
        autoreleasepool {
            tearDownEmbeddedNavigation()
            TripSession.shared.pageWillStartTrip(self)
        }
        TripSession.shared.whenLastTripIsGone(for: self) { [weak self, weak hostViewController] go in
            guard go, let self = self, let hostViewController = hostViewController else {
                result(false)
                return
            }
            self.beginOwnTrip(in: hostViewController, response: response, routeOptions: routeOptions)
            result(true)
        }
    }

    private func beginOwnTrip(in hostViewController: UIViewController, response: RouteResponse, routeOptions: NavigationRouteOptions) {
        isEmbeddedNavigation = true
        guidance.guidanceStartedAt = nil
        guidance.navigatorBehind = false
        guidance.noRerouteUntil = nil
        navTrace("trip starting")

        navigationService = TripSession.makeService(routeResponse: response,
                                                    routeIndex: selectedRouteIndex,
                                                    routeOptions: routeOptions,
                                                    simulate: _simulateRoute)
        navigationService.delegate = self
        TripSession.shared.pageDidStartTrip(navigationService, page: self)

        embedGuidance(in: hostViewController,
                      service: navigationService,
                      response: response,
                      routeIndex: selectedRouteIndex,
                      routeOptions: routeOptions)
    }

    /// Puts the guidance map over the base map, showing the trip `service`
    /// runs. `attachment` is set when that is the shared trip.
    private func embedGuidance(in hostViewController: UIViewController,
                               service: NavigationService,
                               response: RouteResponse,
                               routeIndex: Int,
                               routeOptions: RouteOptions,
                               attachment: TripSession.PageAttachment? = nil) {
        var dayStyle = CustomDayStyle()
        if(_mapStyleUrlDay != nil){
            dayStyle = CustomDayStyle(url: _mapStyleUrlDay)
        }
        let nightStyle = CustomNightStyle()
        if(_mapStyleUrlNight != nil){
            nightStyle.mapStyleURL = URL(string: _mapStyleUrlNight!)!
        }
        // Headless: the host app draws every control. Two invisible
        // banners stand in for Mapbox's, sized by `setCameraPadding`.
        let topSpacer = SpacerBannerViewController()
        let bottomSpacer = SpacerBannerViewController()
        let navigationOptions = NavigationOptions(styles: [dayStyle, nightStyle],
                                                  navigationService: service,
                                                  voiceController: attachment?.voice,
                                                  topBanner: topSpacer,
                                                  bottomBanner: bottomSpacer)

        let navigationViewController = NavigationViewController(for: response, routeIndex: routeIndex, routeOptions: routeOptions, navigationOptions: navigationOptions)
        navigationViewController.delegate = self

        resetHeadlessState()
        // After the reset, which must not forget what the trip knows.
        sharedGuidance = attachment?.guidance
        _topSpacer = topSpacer
        _bottomSpacer = bottomSpacer
        _navigationViewController = navigationViewController
        hostViewController.addChild(navigationViewController)

        self.navigationMapView.addSubview(navigationViewController.view)
        navigationViewController.view.translatesAutoresizingMaskIntoConstraints = false
        constraintsWithPaddingBetween(holderView: self.navigationMapView, topView: navigationViewController.view, padding: 0.0)
        navigationViewController.didMove(toParent: hostViewController)
        makeHeadless(navigationViewController)
        applyCameraPadding()
        restBaseMap()
        if let map = navigationViewController.navigationMapView?.mapView {
            setRate(MapPower.moving, on: map)
            _frameTrace?.watch(map, as: "nav")
        }
    }

    // MARK: The shared trip — see TripSession.swift

    /// Shows the shared trip here. A trip of the page's own cannot be
    /// running at the same time.
    func attachToTrip(result: @escaping FlutterResult) {
        guard TripSession.shared.isGuiding else {
            // Between two trips, and on its way to the next.
            result(TripSession.shared.isMovingOver(self))
            return
        }
        guard joinTrip() else {
            result(FlutterError(code: "NO_FLUTTER_VC", message: "Could not find a view controller to host navigation", details: nil))
            return
        }
        result(true)
    }

    @discardableResult
    func joinTrip() -> Bool {
        if tripClient != nil { return true }
        guard navigationMapView != nil, let hostViewController = embeddedHostViewController(),
              let attachment = TripSession.shared.attachPage(self) else { return false }
        isEmbeddedNavigation = true
        tripClient = attachment.client
        // The trip's own, so what is shown and asked for here matches it.
        _voiceUnits = attachment.request.units
        _language = attachment.request.language
        _alternatives = attachment.request.alternatives
        // As it is now, not as it was built: it may have been re-routed.
        let indexed = attachment.client.indexedRouteResponse
        embedGuidance(in: hostViewController,
                      service: attachment.client,
                      response: indexed.routeResponse,
                      routeIndex: indexed.routeIndex,
                      routeOptions: attachment.client.routeProgress.routeOptions,
                      attachment: attachment)
        // The next tick can be a while off with the van parked. Once the
        // map is laid out, show where the trip already is.
        DispatchQueue.main.async { [weak self] in
            guard let self = self, let client = self.tripClient, client === attachment.client else { return }
            client.repeatLastTick()
        }
        return true
    }

    /// Takes the shared trip off this page and leaves it running.
    func leaveTrip() {
        guard let client = tripClient else { return }
        tripClient = nil
        TripSession.shared.pageLeft(client)
        removeGuidanceView()
        // Before the release, which clears what is known about the trip.
        sharedGuidance = nil
        releaseTripObjects()
    }

    /// The shared trip ended, from here or anywhere else.
    func sharedTripEnded() {
        guard tripClient != nil else { return }
        sendEvent(eventType: MapBoxEventType.navigation_finished)
        leaveTrip()
    }

    override func endNavigation(result: FlutterResult?) {
        guard tripClient != nil || TripSession.shared.isMovingOver(self) else {
            TripSession.shared.callOffStart(of: self)
            super.endNavigation(result: result)
            return
        }
        TripSession.shared.end()
        result?(true)
    }

    func constraintsWithPaddingBetween(holderView: UIView, topView: UIView, padding: CGFloat) {
        guard holderView.subviews.contains(topView) else {
            return
        }
        topView.translatesAutoresizingMaskIntoConstraints = false
        let pinTop = NSLayoutConstraint(item: topView, attribute: .top, relatedBy: .equal,
                                        toItem: holderView, attribute: .top, multiplier: 1.0, constant: padding)
        let pinBottom = NSLayoutConstraint(item: topView, attribute: .bottom, relatedBy: .equal,
                                           toItem: holderView, attribute: .bottom, multiplier: 1.0, constant: padding)
        let pinLeft = NSLayoutConstraint(item: topView, attribute: .left, relatedBy: .equal,
                                         toItem: holderView, attribute: .left, multiplier: 1.0, constant: padding)
        let pinRight = NSLayoutConstraint(item: topView, attribute: .right, relatedBy: .equal,
                                          toItem: holderView, attribute: .right, multiplier: 1.0, constant: padding)
        holderView.addConstraints([pinTop, pinBottom, pinLeft, pinRight])
    }

    func moveCameraToCoordinates(latitude: Double, longitude: Double) {
        let navigationViewportDataSource = NavigationViewportDataSource(navigationMapView.mapView, viewportDataSourceType: .raw)
        navigationViewportDataSource.options.followingCameraOptions.zoomUpdatesAllowed = false
        navigationViewportDataSource.followingMobileCamera.center = CLLocationCoordinate2D(latitude: latitude, longitude: longitude)
        navigationViewportDataSource.followingMobileCamera.zoom = _zoom
        navigationViewportDataSource.followingMobileCamera.bearing = _bearing
        navigationViewportDataSource.followingMobileCamera.pitch = 15
        navigationViewportDataSource.followingMobileCamera.padding = .zero
        navigationMapView.navigationCamera.viewportDataSource = navigationViewportDataSource
    }

    func moveCameraToCenter()
    {
        var duration = 5.0
        if(!_animateBuildRoute)
        {
            duration = 0.0
        }

        let navigationViewportDataSource = NavigationViewportDataSource(navigationMapView.mapView, viewportDataSourceType: .raw)
        navigationViewportDataSource.options.followingCameraOptions.zoomUpdatesAllowed = false
        navigationViewportDataSource.followingMobileCamera.zoom = 13.0
        navigationViewportDataSource.followingMobileCamera.pitch = 15
        navigationViewportDataSource.followingMobileCamera.padding = .zero
        //navigationViewportDataSource.followingMobileCamera.center = mapView?.centerCoordinate
        navigationMapView.navigationCamera.viewportDataSource = navigationViewportDataSource

        // Create a camera that rotates around the same center point, rotating 180°.
        // `fromDistance:` is meters above mean sea level that an eye would have to be in order to see what the map view is showing.
        //let camera = NavigationCamera( Camera(lookingAtCenter: mapView.centerCoordinate, altitude: 2500, pitch: 15, heading: 180)

        // Animate the camera movement over 5 seconds.
        //navigationMapView.mapView.mapboxMap.setCamera(to: CameraOptions(center: navigationMapView.mapView.ma, zoom: 13.0))
                                       //(camera, withDuration: duration, animationTimingFunction: CAMediaTimingFunction(name: CAMediaTimingFunctionName.easeInEaseOut))
    }

}

extension FlutterMapboxNavigationView : NavigationServiceDelegate {

    public func navigationService(_ service: NavigationService, didUpdate progress: RouteProgress, with location: CLLocation, rawLocation: CLLocation) {
        _lastKnownLocation = location
        _distanceRemaining = progress.distanceRemaining
        _durationRemaining = progress.durationRemaining
        sendEvent(eventType: MapBoxEventType.navigation_running)
        //_currentLegDescription =  progress.currentLeg.description
        if(_eventSink != nil)
        {
            let jsonEncoder = JSONEncoder()

            let progressEvent = MapBoxRouteProgressEvent(progress: progress)
            // A progress sample that fails to encode is skipped, never fatal.
            // utf8, not ascii: ascii returns nil for any accented street name.
            if let progressEventJsonData = try? jsonEncoder.encode(progressEvent),
               let progressEventJson = String(data: progressEventJsonData, encoding: String.Encoding.utf8)
            {
                _eventSink?(progressEventJson)
            }

        }
    }
}

extension FlutterMapboxNavigationView : NavigationMapViewDelegate {

//    public func mapView(_ mapView: NavigationMapView, didFinishLoading style: Style) {
//        _mapInitialized = true
//        sendEvent(eventType: MapBoxEventType.map_ready)
//    }

    public func navigationMapView(_ mapView: NavigationMapView, didSelect route: Route) {
        self.selectedRouteIndex = self.routeResponse?.routes?.firstIndex(of: route) ?? 0
        let sorted = (self.routeResponse?.routes ?? []).sorted(by: { first, second in
           first == route
        })
        mapView.show(sorted)
    }

    public func mapViewDidFinishLoadingMap(_ mapView: NavigationMapView) {
        // Wait for the map to load before initiating the first camera movement.
        moveCameraToCenter()
    }

}

extension FlutterMapboxNavigationView : UIGestureRecognizerDelegate {
            
    public func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith otherGestureRecognizer: UIGestureRecognizer) -> Bool {
        return true
    }
    
    @objc func handleLongPress(_ gesture: UILongPressGestureRecognizer) {
        guard gesture.state == .ended else { return }
        let location = navigationMapView.mapView.mapboxMap.coordinate(for: gesture.location(in: navigationMapView.mapView))
        requestRoute(destination: location)
    }
    
    @objc func handleTap(_ gesture: UITapGestureRecognizer) {
        guard gesture.state == .ended else {return}
        let location = navigationMapView.mapView.mapboxMap.coordinate(for: gesture.location(in: navigationMapView.mapView))
        let waypoint: Encodable = [
            "latitude" : location.latitude,
            "longitude" : location.longitude,
        ]
        do {
            let encodedData = try JSONEncoder().encode(waypoint)
            let jsonString = String(data: encodedData,
                                    encoding: .utf8)
            
            if (jsonString?.isEmpty ?? true) {
                return
            }
            
            sendEvent(eventType: .on_map_tap,data: jsonString!)
        } catch {
            return
        }
    }

    func requestRoute(destination: CLLocationCoordinate2D) {
        isEmbeddedNavigation = true
        sendEvent(eventType: MapBoxEventType.route_building)

        guard let userLocation = navigationMapView.mapView.location.latestLocation else { return }
        let location = CLLocation(latitude: userLocation.coordinate.latitude,
                                  longitude: userLocation.coordinate.longitude)
        let userWaypoint = Waypoint(location: location, heading: userLocation.heading, name: "Current Location")
        let destinationWaypoint = Waypoint(coordinate: destination)

        let routeOptions = NavigationRouteOptions(waypoints: [userWaypoint, destinationWaypoint])
        routeOptions.roadClassesToAvoid = .toll

        Directions.shared.calculate(routeOptions) { [weak self] (session, result) in

            if let strongSelf = self {

                switch result {
                case .failure(let error):
                    print(error.localizedDescription)
                    strongSelf.sendEvent(eventType: MapBoxEventType.route_build_failed)
                case .success(let response):
                    guard let routes = response.routes, let route = response.routes?.first else {
                        strongSelf.sendEvent(eventType: MapBoxEventType.route_build_failed)
                        return
                    }
                    strongSelf.routeResponse = response
                    strongSelf.sendEvent(eventType: MapBoxEventType.route_built, data: strongSelf.encodeRouteResponse(response: response))
                    strongSelf.routeOptions = routeOptions
                    strongSelf._routes = routes
                    strongSelf.navigationMapView.show(routes)
                    strongSelf.navigationMapView.showWaypoints(on: route)
                }

            }


        }
    }

}

/// Passes stream calls on to a handler it does not keep alive.
final class WeakStreamHandler: NSObject, FlutterStreamHandler {
    private weak var target: FlutterStreamHandler?

    init(_ target: FlutterStreamHandler) {
        self.target = target
    }

    func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
        return target?.onListen(withArguments: arguments, eventSink: events)
    }

    func onCancel(withArguments arguments: Any?) -> FlutterError? {
        return target?.onCancel(withArguments: arguments)
    }
}
