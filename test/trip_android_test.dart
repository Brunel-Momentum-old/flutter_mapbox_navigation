import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter_mapbox_navigation/flutter_mapbox_navigation.dart';
import 'package:flutter_test/flutter_test.dart';

const _channel = MethodChannel('flutter_mapbox_navigation/trip');
const _events = 'flutter_mapbox_navigation/trip/events';
const _codec = StandardMethodCodec();

TestDefaultBinaryMessenger get _messenger =>
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

/// In a file of its own: the trip listens once for the whole process, on
/// the platform it is first asked on.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('on Android the trip is started, heard and ended', () async {
    debugDefaultTargetPlatformOverride = TargetPlatform.android;
    final calls = <String>[];
    _messenger
      ..setMockMethodCallHandler(_channel, (call) async {
        calls.add(call.method);
        return switch (call.method) {
          'isSupported' || 'end' => true,
          'start' => {'state': 'active', 'guiding': true, 'tripId': 't1'},
          _ => null,
        };
      })
      ..setMockMessageHandler(_events, (message) async {
        calls.add(_codec.decodeMethodCall(message).method);
        return _codec.encodeSuccessEnvelope(null);
      });
    final trip = MapBoxTrip.instance;
    final statuses = <MapBoxTripStatus>[];
    final events = <RouteEvent>[];
    final a = trip.statuses.listen(statuses.add);
    final b = trip.routeEvents.listen(events.add);
    debugDefaultTargetPlatformOverride = null;

    expect(await trip.isSupported(), isTrue);
    final started = await trip.start(
      wayPoints: [
        WayPoint(name: 'You', latitude: 43.65, longitude: -79.38),
        WayPoint(name: 'Sam', latitude: 43.7, longitude: -79.4),
      ],
    );
    expect(started.state, MapBoxTripState.active);

    Future<void> emit(String message) => _messenger.handlePlatformMessage(
          _events,
          _codec.encodeSuccessEnvelope(message),
          (_) {},
        );
    await emit(
      jsonEncode({
        'eventType': 'trip_state',
        'data': {'state': 'active', 'guiding': true, 'shownOnPhone': true},
      }),
    );
    // Android sends `nav_state` as an object where iOS sends a string.
    await emit(
      '{  "eventType": "nav_state",  "data": '
      '{"distanceRemaining": 1560.5, "offRoute": false, "arrived": false, '
      '"legsRemaining": 0, "maneuver": {"type": "turn", "modifier": "right", '
      '"text": "King Street West"}, "speedLimit": 40}}',
    );
    await emit('{  "eventType": "user_off_route",  "data": {}}');
    await emit('{  "eventType": "on_arrival",  "data": "true"}');

    expect(statuses.single.shownOnPhone, isTrue);
    expect(events.map((e) => e.eventType), [
      MapBoxEvent.nav_state,
      MapBoxEvent.user_off_route,
      MapBoxEvent.on_arrival,
    ]);
    final state = events.first.data as NavState;
    expect(state.distanceRemaining, 1560.5);
    expect(state.maneuver?.text, 'King Street West');
    expect(state.speedLimit, 40);

    expect(await trip.end(), isTrue);
    expect(
      calls,
      containsAllInOrder(['listen', 'isSupported', 'start', 'end']),
    );
    expect(calls.where((call) => call == 'listen'), hasLength(1));
    await a.cancel();
    await b.cancel();
    _messenger
      ..setMockMethodCallHandler(_channel, null)
      ..setMockMessageHandler(_events, null);
  });
}
