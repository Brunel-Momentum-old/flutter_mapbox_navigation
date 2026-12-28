import CoreLocation
import MapboxDirections
import MapboxMaps
import Turf
import UIKit

/// The traffic lights and stop signs along the route on the car's map. The
/// SDK draws them only on its own screens. Known only where the directions
/// carry them.
@available(iOS 14.0, *)
enum CarRoadSigns {
    enum Kind: String { case light, stop }

    struct Sign: Equatable {
        let kind: Kind
        let coordinate: CLLocationCoordinate2D

        static func == (a: Sign, b: Sign) -> Bool {
            a.kind == b.kind && a.coordinate.latitude == b.coordinate.latitude && a.coordinate.longitude == b.coordinate.longitude
        }
    }

    private static let id = "car-road-signs"

    /// A turn is the last crossing of one step and the first of the next:
    /// it is named once.
    static func signs(on route: Route) -> [Sign] {
        var signs: [Sign] = []
        for crossing in route.legs.flatMap(\.steps).flatMap({ $0.intersections ?? [] }) {
            let kind: Kind
            if crossing.trafficSignal == true { kind = .light } else if crossing.stopSign == true { kind = .stop } else { continue }
            let sign = Sign(kind: kind, coordinate: crossing.location)
            if sign != signs.last { signs.append(sign) }
        }
        return signs
    }

    /// Empty takes them off.
    static func draw(_ signs: [Sign], on mapView: MapView) {
        let style = mapView.mapboxMap.style
        let features = FeatureCollection(features: signs.map {
            var feature = Feature(geometry: .point(Point($0.coordinate)))
            feature.properties = ["sign": .string("\(id)-\($0.kind.rawValue)")]
            return feature
        })
        if style.sourceExists(withId: id) {
            try? style.updateGeoJSONSource(withId: id, geoJSON: .featureCollection(features))
            // A new route's line may have been put on top.
            let pin = "car-destination-pin"
            try? style.moveLayer(withId: id, to: style.layerExists(withId: pin) ? .below(pin) : .default)
            return
        }
        guard !signs.isEmpty else { return }
        do {
            try style.addImage(NavigationFactory.trafficLightImage(), id: "\(id)-light")
            try style.addImage(stopImage(), id: "\(id)-stop")
            var source = GeoJSONSource()
            source.data = .featureCollection(features)
            try style.addSource(source, id: id)
            var layer = SymbolLayer(id: id)
            layer.source = id
            // A route's worth of them from far out is confetti.
            layer.minZoom = 13.5
            layer.iconImage = .expression(Exp(.get) { "sign" })
            // As on the phone: both lights of a crossing, over the road
            // names, smaller the further out the map is.
            layer.iconAllowOverlap = .constant(true)
            layer.iconIgnorePlacement = .constant(true)
            layer.iconSize = .expression(Exp(.interpolate) {
                Exp(.linear)
                Exp(.zoom)
                14
                0.45
                16
                0.62
                17.5
                0.8
            })
            try style.addPersistentLayer(layer)
        } catch {
            NSLog("flutter_mapbox_navigation: no lights on the car's map (\(error))")
        }
    }

    static func stopImage() -> UIImage {
        let side: CGFloat = 40
        return UIGraphicsImageRenderer(size: CGSize(width: side, height: side)).image { _ in
            let middle = side / 2, reach = side / 2 - 1.5
            let edge = UIBezierPath()
            for corner in 0..<8 {
                let angle = (Double(corner) + 0.5) * .pi / 4
                let point = CGPoint(x: middle + reach * CGFloat(cos(angle)), y: middle + reach * CGFloat(sin(angle)))
                corner == 0 ? edge.move(to: point) : edge.addLine(to: point)
            }
            edge.close()
            HostMapColor.stopSign.setFill()
            edge.fill()
            UIColor.white.setStroke()
            edge.lineWidth = 2.5
            edge.stroke()
            let word = NSAttributedString(string: "STOP", attributes: [
                .font: UIFont.systemFont(ofSize: 11.5, weight: .heavy), .foregroundColor: UIColor.white,
            ])
            let size = word.size()
            word.draw(at: CGPoint(x: middle - size.width / 2, y: middle - size.height / 2))
        }
    }
}
