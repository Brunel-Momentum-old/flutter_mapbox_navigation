import CoreLocation
import Foundation
import MapboxCoreNavigation
import MapboxDirections
import MapboxNavigation

/// One screen's hold on the shared trip: the trip's own service, minus
/// the power to stop it.
///
/// Mapbox's `NavigationViewController` takes the service's only delegate
/// place when it loads and stops the service when it is freed. Handed the
/// real service, a closing page stopped the trip some time later, and a
/// second screen took the first one's events.
final class TripClientService: NSObject, NavigationService {
    private let service: NavigationService
    private weak var trip: SharedTrip?

    init(trip: SharedTrip) {
        self.trip = trip
        service = trip.service
    }

    /// This screen's own. The real service's is the trip.
    weak var delegate: NavigationServiceDelegate?

    /// The trip was started before anyone could hold it.
    func start() {}

    /// The screen is done with it, which is not the end of the trip.
    func stop() {}

    func endNavigation(feedback: EndOfRouteFeedback?) {
        // A hold on a trip that is over has nothing left to end.
        guard let trip = trip, TripSession.shared.tripId == trip.id else { return }
        TripSession.shared.end(feedback: feedback)
    }

    /// For a screen that has just come up between two ticks.
    func repeatLastTick() { trip?.repeatLastTick(to: self) }

    // MARK: The trip's own

    var locationManager: NavigationLocationManager { service.locationManager }
    @available(*, deprecated)
    var directions: Directions { service.directions }
    @available(*, deprecated)
    var routingProvider: RoutingProvider { service.routingProvider }
    var customRoutingProvider: RoutingProvider? { service.customRoutingProvider }
    var credentials: Credentials { service.credentials }
    var router: Router { service.router }
    var eventsManager: NavigationEventsManager { service.eventsManager }
    var route: Route { service.route }
    var indexedRouteResponse: IndexedRouteResponse { service.indexedRouteResponse }
    var routeProgress: RouteProgress { service.routeProgress }
    var desiredAccuracy: CLLocationAccuracy { service.desiredAccuracy }
    var locationManagerType: NavigationLocationManager.Type { service.locationManagerType }

    var simulationMode: SimulationMode {
        get { service.simulationMode }
        set { service.simulationMode = newValue }
    }
    var simulationSpeedMultiplier: Double {
        get { service.simulationSpeedMultiplier }
        set { service.simulationSpeedMultiplier = newValue }
    }
    var poorGPSPatience: Double {
        get { service.poorGPSPatience }
        set { service.poorGPSPatience = newValue }
    }

    func isInTunnel(at location: CLLocation, along progress: RouteProgress) -> Bool {
        return service.isInTunnel(at: location, along: progress)
    }
}
