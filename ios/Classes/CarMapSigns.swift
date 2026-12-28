import CoreLocation
import MapboxMaps
import MapboxNavigation
import UIKit

/// The posted limit, as the sign on the road: white, black edge, the number
/// large. The phone draws the same one.
@available(iOS 14.0, *)
final class CarSpeedSign: UIView {
    struct Limit: Equatable {
        var value: Int
        var metric: Bool

        init(value: Int, metric: Bool) {
            self.value = value
            self.metric = metric
        }

        /// Nil where the map has none, or one that is no number.
        init?(_ limit: Measurement<UnitSpeed>?, metric: Bool) {
            guard let value = limit?.converted(to: metric ? .kilometersPerHour : .milesPerHour).value,
                  value.isFinite, value > 0 else { return nil }
            self.init(value: Int(value.rounded()), metric: metric)
        }
    }

    var limit: Limit? {
        didSet {
            guard limit != oldValue else { return }
            isHidden = limit == nil
            guard let limit = limit else { return }
            number.text = "\(limit.value)"
            unit.text = limit.metric ? "km/h" : "mph"
        }
    }

    /// Going faster than it: the sign turns red.
    var isOver = false {
        didSet {
            guard isOver != oldValue else { return }
            backgroundColor = isOver ? HostMapColor.stopSign : .white
            layer.borderColor = (isOver ? UIColor.white : .black).cgColor
            for label in [word, number, unit] { label.textColor = isOver ? .white : .black }
        }
    }

    private let word = UILabel()
    private let number = UILabel()
    private let unit = UILabel()

    init() {
        super.init(frame: .zero)
        isHidden = true
        backgroundColor = .white
        layer.borderColor = UIColor.black.cgColor
        layer.borderWidth = 2
        layer.cornerRadius = 7
        word.text = "MAXIMUM"
        for (label, font) in [(word, UIFont.systemFont(ofSize: 8, weight: .bold)),
                              (number, .systemFont(ofSize: 25, weight: .heavy)),
                              (unit, .systemFont(ofSize: 9, weight: .semibold))] {
            label.font = font
            label.textColor = .black
            label.textAlignment = .center
        }
        let stack = UIStackView(arrangedSubviews: [word, number, unit])
        stack.axis = .vertical
        stack.spacing = -1
        stack.translatesAutoresizingMaskIntoConstraints = false
        addSubview(stack)
        NSLayoutConstraint.activate([
            widthAnchor.constraint(greaterThanOrEqualToConstant: 48),
            stack.topAnchor.constraint(equalTo: topAnchor, constant: 5),
            stack.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -5),
            stack.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 5),
            stack.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -5),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("not from a storyboard") }
}

/// The stop's address while the driver comes up to it: the street over the
/// unit and the side of the road.
@available(iOS 14.0, *)
final class CarAddressCard: UIView {
    var lines: [String] = [] {
        didSet {
            if lines != oldValue { fill() }
        }
    }

    /// All the room there is beside Apple's turn panel. What does not fit on
    /// one line breaks at its dot.
    var room: CGFloat = 300 {
        didSet {
            guard room != oldValue else { return }
            width?.constant = min(300, max(0, room))
            fill()
        }
    }

    private var width: NSLayoutConstraint?
    private static let sides: CGFloat = 29

    private func fill() {
        // Apple's round buttons can leave a sliver, for the few seconds they
        // are up.
        isHidden = lines.isEmpty || room < 110
        for (label, text) in [(street, lines.first ?? ""), (rest, lines.dropFirst().joined(separator: " · "))] {
            let full = (text as NSString).size(withAttributes: [.font: label.font as Any]).width
            label.text = full > min(300, room) - Self.sides ? text.replacingOccurrences(of: " · ", with: "\n") : text
        }
        rest.isHidden = lines.count < 2
    }

    private let street = UILabel()
    private let rest = UILabel()

    init() {
        super.init(frame: .zero)
        isHidden = true
        backgroundColor = HostMapColor.tip
        layer.cornerRadius = 10
        street.font = .systemFont(ofSize: 17, weight: .bold)
        rest.font = .systemFont(ofSize: 14, weight: .semibold)
        for label in [street, rest] {
            label.textColor = .white
            label.numberOfLines = 2
            label.adjustsFontSizeToFitWidth = true
            label.minimumScaleFactor = 0.8
        }
        let stack = UIStackView(arrangedSubviews: [street, rest])
        stack.axis = .vertical
        stack.spacing = 1
        stack.translatesAutoresizingMaskIntoConstraints = false
        let edge = UIView()
        edge.backgroundColor = HostMapColor.green
        edge.layer.cornerRadius = 2
        edge.translatesAutoresizingMaskIntoConstraints = false
        addSubview(edge)
        addSubview(stack)
        let width = widthAnchor.constraint(lessThanOrEqualToConstant: room)
        self.width = width
        NSLayoutConstraint.activate([
            width,
            edge.widthAnchor.constraint(equalToConstant: 4),
            edge.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 8),
            edge.topAnchor.constraint(equalTo: stack.topAnchor), edge.bottomAnchor.constraint(equalTo: stack.bottomAnchor),
            stack.leadingAnchor.constraint(equalTo: edge.trailingAnchor, constant: 7),
            stack.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -10),
            stack.topAnchor.constraint(equalTo: topAnchor, constant: 8),
            stack.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -8),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("not from a storyboard") }
}

/// Coming up to the stop: on inside 150 m of road, off again past 250 m, so
/// a driver going round the block does not flip it. The phone's own rule.
struct CarDoor: Equatable {
    static let enter: CLLocationDistance = 150
    static let leave: CLLocationDistance = 250

    private(set) var isOn = false

    mutating func update(remaining: CLLocationDistance, finalLeg: Bool) {
        isOn = finalLeg && remaining <= (isOn ? Self.leave : Self.enter)
    }

    /// Which side of a driver heading `course` the stop is on. Nil when it
    /// is more ahead or behind than beside.
    static func side(from here: CLLocation, to stop: CLLocationCoordinate2D) -> String? {
        guard here.course >= 0 else { return nil }
        let there = here.coordinate
        let north = stop.latitude - there.latitude
        let east = (stop.longitude - there.longitude) * cos(there.latitude * .pi / 180)
        guard north != 0 || east != 0 else { return nil }
        let bearing = atan2(east, north) * 180 / .pi
        let off = (bearing - here.course + 900).truncatingRemainder(dividingBy: 360) - 180
        guard (25...155).contains(abs(off)) else { return nil }
        return off > 0 ? "right" : "left"
    }

    /// As close as keeps the stop on the `height` points of map ahead of the
    /// driver, but never so far out that one house cannot be told from the
    /// next: further away than that it comes into view on the way.
    static func zoom(metres: CLLocationDistance, height: CGFloat, latitude: CLLocationDegrees) -> CGFloat {
        let metresPerPoint = (metres + 8) / Double(max(height, 1))
        let fitted = log2(78271.484 * cos(latitude * .pi / 180) / max(metresPerPoint, 0.01))
        return CGFloat(min(18.6, max(17, fitted)))
    }
}

/// A stop of the driver's route on the car's map.
public struct CarMapStop: Equatable {
    public enum State: String { case next, open, done }

    public let number: Int
    public let coordinate: CLLocationCoordinate2D
    public let state: State

    public init(number: Int, coordinate: CLLocationCoordinate2D, state: State) {
        self.number = number
        self.coordinate = coordinate
        self.state = state
    }

    public static func == (a: CarMapStop, b: CarMapStop) -> Bool {
        a.number == b.number && a.state == b.state
            && a.coordinate.latitude == b.coordinate.latitude && a.coordinate.longitude == b.coordinate.longitude
    }

    /// The next one is larger and green, a finished one grey.
    var pin: UIImage {
        let side: CGFloat = state == .next ? 34 : 26
        let fill = state == .next ? HostMapColor.green : state == .done ? HostMapColor.leftRoute : HostMapColor.ink
        let font = UIFont.systemFont(ofSize: side * (number > 99 ? 0.38 : 0.5), weight: .bold)
        let text = NSAttributedString(string: "\(number)", attributes: [.font: font, .foregroundColor: UIColor.white])
        return UIGraphicsImageRenderer(size: CGSize(width: side, height: side)).image { _ in
            let circle = UIBezierPath(ovalIn: CGRect(x: 1.5, y: 1.5, width: side - 3, height: side - 3))
            fill.setFill()
            circle.fill()
            UIColor.white.setStroke()
            circle.lineWidth = 2.5
            circle.stroke()
            let size = text.size()
            text.draw(at: CGPoint(x: (side - size.width) / 2, y: (side - size.height) / 2))
        }
    }

    var pinName: String { "car-stop-\(number)-\(state.rawValue)" }
}
