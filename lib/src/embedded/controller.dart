import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_mapbox_navigation/src/models/models.dart';

/// Controller for a single MapBox Navigation instance
/// running on the host platform.
class MapBoxNavigationViewController {
  /// Constructor
  MapBoxNavigationViewController(
    int id,
    ValueSetter<RouteEvent>? eventNotifier,
  ) {
    _methodChannel = MethodChannel('flutter_mapbox_navigation/$id');
    _methodChannel.setMethodCallHandler(_handleMethod);

    _eventChannel = EventChannel('flutter_mapbox_navigation/$id/events');
    _routeEventNotifier = eventNotifier;
  }

  late MethodChannel _methodChannel;
  late EventChannel _eventChannel;

  ValueSetter<RouteEvent>? _routeEventNotifier;

  /// Null until [initialize] or [buildRoute] subscribes. Nullable (not
  /// `late`) so [dispose] is safe when the view closes before a route was
  /// ever built.
  StreamSubscription<dynamic>? _routeEventSubscription;

  ///Current Device OS Version
  Future<String> get platformVersion => _methodChannel
      .invokeMethod('getPlatformVersion')
      .then((dynamic result) => result as String);

  ///Total distance remaining in meters along route.
  Future<double> get distanceRemaining => _methodChannel
      .invokeMethod<double>('getDistanceRemaining')
      .then((dynamic result) => result as double);

  ///Total seconds remaining on all legs.
  Future<double> get durationRemaining => _methodChannel
      .invokeMethod<double>('getDurationRemaining')
      .then((dynamic result) => result as double);

  ///Build the Route Used for the Navigation
  ///
  /// [wayPoints] must not be null. A collection of [WayPoint](longitude,
  /// latitude and name). Must be at least 2 or at most 25. Cannot use
  /// drivingWithTraffic mode if more than 3-waypoints.
  /// [options] options used to generate the route and used while navigating
  ///
  Future<bool> buildRoute({
    required List<WayPoint> wayPoints,
    MapBoxOptions? options,
  }) async {
    assert(wayPoints.length > 1, 'Error: WayPoints must be at least 2');
    if (Platform.isIOS && wayPoints.length > 3 && options?.mode != null) {
      assert(
        options!.mode != MapBoxNavigationMode.drivingWithTraffic,
        '''
          Error: Cannot use drivingWithTraffic Mode 
          when you have more than 3 Stops
        ''',
      );
    }
    final pointList = <Map<String, Object?>>[];

    for (var i = 0; i < wayPoints.length; i++) {
      final wayPoint = wayPoints[i];
      assert(wayPoint.name != null, 'Error: waypoints need name');
      assert(wayPoint.latitude != null, 'Error: waypoints need latitude');
      assert(wayPoint.longitude != null, 'Error: waypoints need longitude');

      final pointMap = <String, dynamic>{
        'Order': i,
        'Name': wayPoint.name,
        'Latitude': wayPoint.latitude,
        'Longitude': wayPoint.longitude,
        'IsSilent': wayPoint.isSilent,
      };
      pointList.add(pointMap);
    }

    var i = 0;
    final wayPointMap = {for (var e in pointList) i++: e};

    var args = <String, dynamic>{};
    if (options != null) args = options.toMap();
    args['wayPoints'] = wayPointMap;

    _listenForRouteEvents();
    return _methodChannel
        .invokeMethod('buildRoute', args)
        .then((dynamic result) => result as bool);
  }

  /// starts listening for events
  Future<void> initialize() async {
    _listenForRouteEvents();
  }

  /// (Re)subscribe to the native event stream. Any previous subscription is
  /// cancelled first so repeated calls never stack listeners; the native
  /// side re-attaches its sink on the new listen (iOS drops it on arrival).
  void _listenForRouteEvents() {
    _routeEventSubscription?.cancel();
    _routeEventSubscription = _eventChannel.receiveBroadcastStream().listen(
      _onRawEvent,
      // A platform-side stream error must not surface as an uncaught error
      // or end the subscription.
      onError: (Object error, StackTrace stackTrace) {
        debugPrint('MapBoxNavigationViewController: event error: $error');
      },
    );
  }

  /// Clear the built route and resets the map
  Future<bool?> clearRoute() async {
    return _methodChannel.invokeMethod('clearRoute', null);
  }

  /// Starts Free Drive Mode
  Future<bool?> startFreeDrive({MapBoxOptions? options}) async {
    Map<String, dynamic>? args;
    if (options != null) args = options.toMap();
    return _methodChannel.invokeMethod('startFreeDrive', args);
  }

  /// Starts the Navigation
  Future<bool?> startNavigation({MapBoxOptions? options}) async {
    Map<String, dynamic>? args;
    if (options != null) args = options.toMap();
    return _methodChannel.invokeMethod('startNavigation', args);
  }

  ///Ends Navigation and Closes the Navigation View
  Future<bool?> finishNavigation() async {
    final success = await _methodChannel.invokeMethod('finishNavigation', null);
    return success as bool?;
  }

  /// Shows the shared trip (`MapBoxTrip`) on this view. From then on the
  /// view's own calls and events are about that trip, [finishNavigation]
  /// ends it, and closing the view leaves it running.
  ///
  /// Completes with false when no shared trip is running, or where shared
  /// trips are not supported.
  Future<bool> attachToTrip() async {
    _listenForRouteEvents();
    return _tripCall('attachToTrip');
  }

  /// Takes the shared trip off this view and leaves it running. Completes
  /// with false when the view was not attached.
  Future<bool> detachFromTrip() => _tripCall('detachFromTrip');

  /// A platform without shared trips does not know these calls.
  Future<bool> _tripCall(String method) async {
    try {
      return await _methodChannel.invokeMethod<Object?>(method) == true;
    } on MissingPluginException {
      return false;
    }
  }

  /// Silences or restores spoken instructions.
  Future<void> setMuted({required bool muted}) =>
      _methodChannel.invokeMethod<void>('setMuted', {'muted': muted});

  /// Moves the camera to show the whole remaining route.
  Future<void> showOverview() =>
      _methodChannel.invokeMethod<void>('showOverview');

  /// Returns the camera to following the driver.
  Future<void> recenter() => _methodChannel.invokeMethod<void>('recenter');

  /// Tells the map how much of it is covered by the host's own UI, in
  /// logical pixels, so the driver's position sits in the clear area.
  Future<void> setCameraPadding({
    required double top,
    required double bottom,
    double left = 0,
    double right = 0,
  }) =>
      _methodChannel.invokeMethod<void>('setCameraPadding', {
        'top': top,
        'bottom': bottom,
        'left': left,
        'right': right,
      });

  /// Stops to mark with numbered pins while the whole route is on
  /// screen (overview). Replaces any earlier set; an empty list clears.
  Future<void> setStopPins(List<NavStopPin> pins) =>
      _methodChannel.invokeMethod<void>('setStopPins', {
        'pins': [for (final pin in pins) pin.toMap()],
      });

  /// Turns the door view on or off: a close, low camera pushed toward
  /// the stop's [side] of the street (`left` / `right`), house numbers on
  /// every building, and the building at [latitude], [longitude] marked
  /// with [label]. Call again with new values to update it.
  Future<void> setDoorView({
    required bool enabled,
    String? side,
    double? latitude,
    double? longitude,
    String? label,
  }) =>
      _methodChannel.invokeMethod<void>('setDoorView', {
        'enabled': enabled,
        'side': side,
        'latitude': latitude,
        'longitude': longitude,
        'label': label,
      });

  /// Switches the map between its day and night styles. The host
  /// decides, so its own chrome and the map never disagree.
  Future<void> setNightMode({required bool night}) =>
      _methodChannel.invokeMethod<void>('setNightMode', {'night': night});

  /// Draws the driver's position as [marker]: the pin or a 3D model.
  /// Applied to the map at once if a trip is running, and to every trip
  /// after. Never fails over a bad model: the plugin falls back to the
  /// pin.
  Future<void> setMarker(NavMarker marker) =>
      _methodChannel.invokeMethod<void>('setMarker', marker.toMap());

  /// Draws the route as [look]: in its own colours, washed out while
  /// the driver's position is only the last one known, or grey and
  /// dashed once they have left it.
  Future<void> setRouteLook(NavRouteLook look) =>
      _methodChannel.invokeMethod<void>('setRouteLook', {'look': look.name});

  /// How many seconds faster an alternative route has to be before it is
  /// offered in [NavState.fasterRoute]. The plugin starts at 120.
  Future<void> setFasterRouteMinimumSaving(double seconds) =>
      _methodChannel.invokeMethod<void>(
        'setFasterRouteMinimumSaving',
        {'seconds': seconds},
      );

  /// Switches to the faster route on offer in [NavState.fasterRoute].
  /// Completes with false when there is none.
  Future<bool> acceptFasterRoute() async =>
      await _methodChannel.invokeMethod<bool>('acceptFasterRoute') ?? false;

  /// Dismisses the faster route on offer and keeps the current one.
  Future<void> declineFasterRoute() =>
      _methodChannel.invokeMethod<void>('declineFasterRoute');

  /// Walking directions to the stop from where the driver is, or driving
  /// ones again ([walking] false), swapped into the trip already running:
  /// the door view and the voice carry on. False when no route came back
  /// (the old one stays).
  Future<bool> setTravelMode({required bool walking}) async =>
      await _methodChannel.invokeMethod<bool>(
        'setTravelMode',
        {'walking': walking},
      ) ??
      false;

  /// Generic Handler for Messages sent from the Platform
  Future<dynamic> _handleMethod(MethodCall call) async {
    switch (call.method) {
      case 'sendFromNative':
        final text = call.arguments as String?;
        return Future.value('Text from native: $text');
    }
  }

  /// Call this to cancel the subscription to route events
  /// Add here future disposing methods
  void dispose() {
    _routeEventSubscription?.cancel();
    _routeEventSubscription = null;
  }

  void _onRawEvent(dynamic raw) {
    final RouteEvent event;
    try {
      if (raw is! String) return;
      event = _parseRouteEvent(raw);
    } catch (e) {
      // Skip a malformed event instead of breaking the stream.
      debugPrint('MapBoxNavigationViewController: dropped malformed event: $e');
      return;
    }
    _routeEventNotifier?.call(event);
  }

  RouteEvent _parseRouteEvent(String jsonString) {
    RouteEvent event;
    final map = json.decode(jsonString) as Map<String, dynamic>;
    final progressEvent = RouteProgressEvent.fromJson(map);
    if (progressEvent.isProgressEvent ?? false) {
      event = RouteEvent(
        eventType: MapBoxEvent.progress_change,
        data: progressEvent,
      );
    } else {
      event = RouteEvent.fromJson(map);
    }
    return event;
  }
}
