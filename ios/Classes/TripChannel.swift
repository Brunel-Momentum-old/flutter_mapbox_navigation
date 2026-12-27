import Flutter
import Foundation
import MapboxCoreNavigation

/// The shared trip on the Dart side (`MapBoxTrip`). One for each engine,
/// all on the same trip.
final class TripChannel: NSObject, FlutterStreamHandler {
    private var sink: FlutterEventSink?

    var isListening: Bool { sink != nil }

    static func register(with messenger: FlutterBinaryMessenger) {
        let handler = TripChannel()
        // The messenger keeps it.
        FlutterMethodChannel(name: "flutter_mapbox_navigation/trip", binaryMessenger: messenger)
            .setMethodCallHandler { call, result in handler.handle(call, result: result) }
        FlutterEventChannel(name: "flutter_mapbox_navigation/trip/events", binaryMessenger: messenger)
            .setStreamHandler(handler)
        TripSession.shared.add(handler)
    }

    func send(_ json: String) { sink?(json) }

    private func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        let session = TripSession.shared
        let arguments = call.arguments as? NSDictionary
        switch call.method {
        case "isSupported":
            result(true)
        case "start":
            guard let request = TripRequest(arguments: arguments) else {
                result(FlutterError(code: "invalid_request", message: "The stops could not be read", details: nil))
                return
            }
            session.start(request) { outcome in
                switch outcome {
                case .success: result(session.status)
                case let .failure(error): result(FlutterError(code: error.code, message: error.message, details: nil))
                }
            }
        case "status":
            result(session.status)
        case "end":
            let hadTrip = session.isGuiding || session.state == .building
            session.end()
            result(hadTrip)
        case "acceptFasterRoute":
            session.acceptFasterRoute { result($0) }
        case "declineFasterRoute":
            session.declineFasterRoute()
            result(nil)
        case "setMuted":
            NavigationSettings.shared.voiceMuted = arguments?["muted"] as? Bool ?? false
            result(nil)
        default:
            result(FlutterMethodNotImplemented)
        }
    }

    func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
        sink = events
        return nil
    }

    func onCancel(withArguments arguments: Any?) -> FlutterError? {
        sink = nil
        return nil
    }
}
