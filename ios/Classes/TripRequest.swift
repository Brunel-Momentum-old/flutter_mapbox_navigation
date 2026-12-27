import CoreLocation
import Foundation
import MapboxCoreNavigation
import MapboxDirections

/// Where a shared trip goes, and how. The defaults are the ones a page
/// starts with.
public struct TripRequest {
    /// The start first, the destination last. At least two.
    public var waypoints: [Waypoint]
    /// The host's own id for the destination, handed back as it came.
    public var destinationId: String?
    public var destinationName: String?
    /// "drivingWithTraffic", "driving", "cycling" or "walking".
    public var mode = "drivingWithTraffic"
    /// "metric" or "imperial".
    public var units = "metric"
    public var language = "en"
    public var alternatives = true
    public var allowsUTurnAtWaypoints: Bool?
    /// Drives the route by itself, for trying a trip out at a desk.
    public var simulatesRoute = false
    /// Seconds an alternative has to save before it is offered.
    public var fasterRouteMinimumSaving = defaultFasterRouteMinimumSaving

    public init(waypoints: [Waypoint], destinationId: String? = nil, destinationName: String? = nil) {
        self.waypoints = waypoints
        self.destinationId = destinationId
        self.destinationName = destinationName ?? waypoints.last?.name
    }

    /// Reads what `MapBoxTrip.start` sends. Nil when the stops cannot be
    /// read.
    init?(arguments: NSDictionary?) {
        let keepOrder = arguments?["isOptimized"] as? Bool ?? false
        guard let waypoints = Self.waypoints(from: arguments, keepOrder: keepOrder) else { return nil }
        self.init(waypoints: waypoints,
                  destinationId: arguments?["destinationId"] as? String,
                  destinationName: arguments?["destinationName"] as? String)
        // The SDK's traffic profile takes three stops at most.
        mode = arguments?["mode"] as? String ?? (waypoints.count > 3 ? "driving" : mode)
        units = arguments?["units"] as? String ?? units
        language = arguments?["language"] as? String ?? language
        alternatives = arguments?["alternatives"] as? Bool ?? alternatives
        allowsUTurnAtWaypoints = arguments?["allowsUTurnAtWayPoints"] as? Bool
        simulatesRoute = arguments?["simulateRoute"] as? Bool ?? simulatesRoute
        fasterRouteMinimumSaving = arguments?["fasterRouteMinimumSaving"] as? Double ?? fasterRouteMinimumSaving
    }

    // MARK: Shared with a page's own `buildRoute`

    /// The stops the Dart side sent, or nil when any of them is unusable.
    static func waypoints(from arguments: NSDictionary?, keepOrder: Bool) -> [Waypoint]? {
        guard let points = arguments?["wayPoints"] as? NSDictionary else { return nil }
        var stops: [(order: Int, waypoint: Waypoint)] = []
        for item in points {
            guard let point = item.value as? NSDictionary,
                  let name = point["Name"] as? String,
                  let latitude = point["Latitude"] as? Double,
                  let longitude = point["Longitude"] as? Double else { return nil }
            let waypoint = Waypoint(coordinate: CLLocationCoordinate2D(latitude: latitude, longitude: longitude),
                                    coordinateAccuracy: -1, name: name)
            waypoint.separatesLegs = !(point["IsSilent"] as? Bool ?? false)
            stops.append((point["Order"] as? Int ?? 0, waypoint))
        }
        if !keepOrder { stops.sort { $0.order < $1.order } }
        return stops.map { $0.waypoint }
    }

    static func routeOptions(waypoints: [Waypoint],
                             mode: String?,
                             units: String,
                             language: String,
                             alternatives: Bool,
                             allowsUTurnAtWaypoints: Bool?) -> NavigationRouteOptions {
        let profile: ProfileIdentifier
        switch mode {
        case "cycling": profile = .cycling
        case "driving": profile = .automobile
        case "walking": profile = .walking
        default: profile = .automobileAvoidingTraffic
        }
        let options = NavigationRouteOptions(waypoints: waypoints, profileIdentifier: profile)
        options.roadClassesToAvoid = .toll
        if let allowed = allowsUTurnAtWaypoints { options.allowsUTurnAtWaypoint = allowed }
        options.distanceMeasurementSystem = units == "imperial" ? .imperial : .metric
        options.locale = Locale(identifier: language)
        options.includesAlternativeRoutes = alternatives
        return options
    }

    func makeRouteOptions() -> NavigationRouteOptions {
        let options = Self.routeOptions(waypoints: waypoints,
                                        mode: mode,
                                        units: units,
                                        language: language,
                                        alternatives: alternatives,
                                        allowsUTurnAtWaypoints: allowsUTurnAtWaypoints)
        // The walking profile refuses any road class to avoid.
        if mode == "walking" { options.roadClassesToAvoid = [] }
        return options
    }
}
