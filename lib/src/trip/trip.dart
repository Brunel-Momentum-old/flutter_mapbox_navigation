import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter_mapbox_navigation/src/models/models.dart';

/// Where the shared trip is in its life.
enum MapBoxTripState {
  /// None has been started yet.
  idle,

  /// The route is being fetched. [MapBoxTripStatus.guiding] says whether
  /// an earlier trip is still running meanwhile.
  building,

  /// Guiding.
  active,

  /// Ended, by the driver or the host.
  ended,

  /// The last one asked for could not start.
  failed,
}

/// The shared trip at one moment.
@immutable
class MapBoxTripStatus {
  /// Constructor
  const MapBoxTripStatus({
    this.state = MapBoxTripState.idle,
    this.guiding = false,
    this.shownOnPhone = false,
    this.tripId,
    this.destinationId,
    this.destinationName,
    this.distanceRemaining,
    this.durationRemaining,
    this.errorCode,
    this.errorMessage,
  });

  /// Reads what the native side sends. Anything it does not say, or says
  /// in a way not known here, is left at its default.
  factory MapBoxTripStatus.fromJson(Map<Object?, Object?> json) {
    T? read<T>(String key) {
      final value = json[key];
      return value is T ? value : null;
    }

    return MapBoxTripStatus(
      state: MapBoxTripState.values.asNameMap()[json['state']] ??
          MapBoxTripState.idle,
      guiding: json['guiding'] == true,
      shownOnPhone: json['shownOnPhone'] == true,
      tripId: read<String>('tripId'),
      destinationId: read<String>('destinationId'),
      destinationName: read<String>('destinationName'),
      distanceRemaining: read<num>('distanceRemaining')?.toDouble(),
      durationRemaining: read<num>('durationRemaining')?.toDouble(),
      errorCode: read<String>('errorCode'),
      errorMessage: read<String>('errorMessage'),
    );
  }

  /// Where it is in its life.
  final MapBoxTripState state;

  /// A trip is running, even if [state] is `building` its successor.
  final bool guiding;

  /// A `MapBoxNavigationView` is attached to it.
  final bool shownOnPhone;

  /// New for every trip. Null when none is running.
  final String? tripId;

  /// The host's own id for the destination, as given to
  /// [MapBoxTrip.start].
  final String? destinationId;

  /// What the destination is called.
  final String? destinationName;

  /// Meters left, once the first position is in.
  final double? distanceRemaining;

  /// Seconds left, once the first position is in.
  final double? durationRemaining;

  /// Why it [MapBoxTripState.failed]; see [MapBoxTrip.start].
  final String? errorCode;

  /// The same, in words for a log.
  final String? errorMessage;
}

/// A turn-by-turn trip that belongs to the app and not to a page.
///
/// It can be started, asked about and ended with no map on screen and
/// with the phone locked, and a closing page does not end it. A
/// `MapBoxNavigationView` shows it with
/// `MapBoxNavigationViewController.attachToTrip`, and the car can show it
/// at the same time.
///
/// Pages that call `buildRoute` and `startNavigation` as before have a
/// trip of their own that ends with them. There is only ever one trip:
/// whichever starts later ends the one before.
///
/// iOS and Android. Elsewhere [isSupported] is false, [status] is idle,
/// the streams stay silent and [start] throws `unsupported`.
class MapBoxTrip {
  MapBoxTrip._();

  /// The one shared trip.
  static final MapBoxTrip instance = MapBoxTrip._();

  static const _methods = MethodChannel('flutter_mapbox_navigation/trip');
  static const _events = EventChannel('flutter_mapbox_navigation/trip/events');

  /// Whether this platform has shared trips.
  Future<bool> isSupported() async => await _ask<bool>('isSupported') ?? false;

  /// Fetches a route through [wayPoints] (the start first) and guides
  /// along it. Completes once guidance runs.
  ///
  /// A shared trip already running carries on until the new route is
  /// there, and stays if none comes. A page attached to it moves over to
  /// the new one.
  ///
  /// [options] are those of a page's trip; the ones about the map are the
  /// page's own and are ignored here.
  ///
  /// Throws a [PlatformException] with code `invalid_request`,
  /// `location_not_allowed`, `route_failed`, `superseded` (another trip
  /// was asked for meanwhile), `cancelled` (ended before it began) or
  /// `unsupported`.
  Future<MapBoxTripStatus> start({
    required List<WayPoint> wayPoints,
    String? destinationId,
    String? destinationName,
    MapBoxOptions? options,
    double? fasterRouteMinimumSaving,
  }) async {
    final arguments = <String, dynamic>{
      ...?options?.toMap(),
      'wayPoints': {
        for (final (i, point) in wayPoints.indexed)
          i: {
            'Order': i,
            'Name': point.name,
            'Latitude': point.latitude,
            'Longitude': point.longitude,
            'IsSilent': point.isSilent,
          },
      },
      if (destinationId != null) 'destinationId': destinationId,
      if (destinationName != null) 'destinationName': destinationName,
      if (fasterRouteMinimumSaving != null)
        'fasterRouteMinimumSaving': fasterRouteMinimumSaving,
    };
    try {
      return MapBoxTripStatus.fromJson(
        await _methods.invokeMethod<Map<Object?, Object?>>(
              'start',
              arguments,
            ) ??
            const {},
      );
    } on MissingPluginException {
      throw PlatformException(
        code: 'unsupported',
        message: 'Shared trips are not supported on this platform',
      );
    }
  }

  /// The trip as it is now.
  Future<MapBoxTripStatus> status() async => MapBoxTripStatus.fromJson(
        await _ask<Map<Object?, Object?>>('status') ?? const {},
      );

  /// Ends the trip, or calls off the one being built. Completes with
  /// false when there was neither.
  Future<bool> end() async => await _ask<bool>('end') ?? false;

  /// Switches to the faster route on offer in [NavState.fasterRoute].
  /// Completes with false when there is none.
  Future<bool> acceptFasterRoute() async =>
      await _ask<bool>('acceptFasterRoute') ?? false;

  /// Dismisses the faster route on offer and keeps the current one.
  Future<void> declineFasterRoute() => _ask<void>('declineFasterRoute');

  /// Silences or restores spoken instructions, for every trip.
  Future<void> setMuted({required bool muted}) =>
      _ask<void>('setMuted', {'muted': muted});

  /// Every change of state, destination or screen. It does not begin with
  /// how things stand: listen first, then ask [status].
  Stream<MapBoxTripStatus> get statuses => _messages
      .where((message) => message['eventType'] == _statusEvent)
      .map((message) => message['data'])
      .where((data) => data is Map)
      .map((data) => MapBoxTripStatus.fromJson(data! as Map<Object?, Object?>));

  /// What happens on the trip, as the events a page gets: `nav_state` on
  /// every tick, `user_off_route`, `reroute_along`, `failed_to_reroute`,
  /// `faster_route_found`, `route_switched` and `on_arrival`. They come
  /// with or without a page attached.
  Stream<RouteEvent> get routeEvents => _messages
      .where((message) => message['eventType'] != _statusEvent)
      .map(RouteEvent.fromJson);

  static const _statusEvent = 'trip_state';

  /// One subscription for both streams: a second listen on an event
  /// channel takes the first one's place.
  late final Stream<Map<String, dynamic>> _messages = _listen();

  Stream<Map<String, dynamic>> _listen() {
    // No channel to listen to there, which Flutter reports as an error.
    if (defaultTargetPlatform != TargetPlatform.iOS &&
        defaultTargetPlatform != TargetPlatform.android) {
      return const Stream<Map<String, dynamic>>.empty().asBroadcastStream();
    }
    return _events
        .receiveBroadcastStream()
        .map(_decode)
        .where((message) => message != null)
        .cast<Map<String, dynamic>>();
  }

  /// Null for a malformed message, which must not end the stream.
  static Map<String, dynamic>? _decode(dynamic raw) {
    if (raw is! String) return null;
    try {
      final message = jsonDecode(raw);
      return message is Map<String, dynamic> ? message : null;
    } on FormatException {
      return null;
    }
  }

  /// Null where the platform has no shared trips.
  Future<T?> _ask<T>(String method, [Object? arguments]) async {
    try {
      return await _methods.invokeMethod<T>(method, arguments);
    } on MissingPluginException {
      return null;
    }
  }
}
