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

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  final calls = <MethodCall>[];
  void answer(Object? Function(MethodCall call) reply) {
    _messenger.setMockMethodCallHandler(_channel, (call) async {
      calls.add(call);
      return reply(call);
    });
  }

  final wayPoints = [
    WayPoint(name: 'You', latitude: 43.65, longitude: -79.38),
    WayPoint(name: 'Sam', latitude: 43.7, longitude: -79.4, isSilent: true),
  ];

  setUp(calls.clear);
  tearDown(() => _messenger.setMockMethodCallHandler(_channel, null));

  group('MapBoxTrip', () {
    test('start sends the stops in order, the destination and the options',
        () async {
      answer(
        (_) => {
          'state': 'active',
          'guiding': true,
          'shownOnPhone': false,
          'tripId': 't1',
          'destinationId': 'stop-9',
          'destinationName': 'Sam',
        },
      );
      final status = await MapBoxTrip.instance.start(
        wayPoints: wayPoints,
        destinationId: 'stop-9',
        destinationName: 'Sam',
        options: MapBoxOptions(simulateRoute: true, units: VoiceUnits.metric),
        fasterRouteMinimumSaving: 90,
      );

      final sent = calls.single.arguments as Map<Object?, Object?>;
      expect(calls.single.method, 'start');
      expect(sent['destinationId'], 'stop-9');
      expect(sent['destinationName'], 'Sam');
      expect(sent['simulateRoute'], true);
      expect(sent['units'], 'metric');
      expect(sent['fasterRouteMinimumSaving'], 90.0);
      expect(sent['wayPoints'], {
        0: {
          'Order': 0,
          'Name': 'You',
          'Latitude': 43.65,
          'Longitude': -79.38,
          'IsSilent': false,
        },
        1: {
          'Order': 1,
          'Name': 'Sam',
          'Latitude': 43.7,
          'Longitude': -79.4,
          'IsSilent': true,
        },
      });
      expect(status.state, MapBoxTripState.active);
      expect(status.guiding, isTrue);
      expect(status.shownOnPhone, isFalse);
      expect(status.tripId, 't1');
      expect(status.destinationId, 'stop-9');
    });

    test('a failed start reaches the caller with its code', () async {
      answer((_) => throw PlatformException(code: 'route_failed'));
      await expectLater(
        MapBoxTrip.instance.start(wayPoints: wayPoints),
        throwsA(
          isA<PlatformException>()
              .having((e) => e.code, 'code', 'route_failed'),
        ),
      );
    });

    test('status, end and the faster-route calls', () async {
      answer(
        (call) => switch (call.method) {
          'isSupported' || 'end' || 'acceptFasterRoute' => true,
          'status' => {
              'state': 'building',
              'guiding': true,
              'distanceRemaining': 1200,
              'durationRemaining': 95.5,
            },
          _ => null,
        },
      );
      final trip = MapBoxTrip.instance;
      expect(await trip.isSupported(), isTrue);
      final status = await trip.status();
      expect(status.state, MapBoxTripState.building);
      expect(status.guiding, isTrue);
      expect(status.distanceRemaining, 1200);
      expect(status.durationRemaining, 95.5);
      expect(await trip.end(), isTrue);
      expect(await trip.acceptFasterRoute(), isTrue);
      await trip.declineFasterRoute();
      await trip.setMuted(muted: true);
      expect(calls.last.arguments, {'muted': true});
    });

    test('a platform without shared trips answers cleanly', () async {
      final trip = MapBoxTrip.instance;
      expect(await trip.isSupported(), isFalse);
      expect((await trip.status()).state, MapBoxTripState.idle);
      expect(await trip.end(), isFalse);
      expect(await trip.acceptFasterRoute(), isFalse);
      await trip.setMuted(muted: true);
      await expectLater(
        trip.start(wayPoints: wayPoints),
        throwsA(
          isA<PlatformException>().having((e) => e.code, 'code', 'unsupported'),
        ),
      );
    });

    test('both streams share one subscription and skip malformed messages',
        () async {
      debugDefaultTargetPlatformOverride = TargetPlatform.iOS;
      var listens = 0;
      _messenger.setMockMessageHandler(_events, (message) async {
        if (_codec.decodeMethodCall(message).method == 'listen') listens++;
        return _codec.encodeSuccessEnvelope(null);
      });
      final statuses = <MapBoxTripStatus>[];
      final events = <RouteEvent>[];
      final a = MapBoxTrip.instance.statuses.listen(statuses.add);
      final b = MapBoxTrip.instance.routeEvents.listen(events.add);
      debugDefaultTargetPlatformOverride = null;

      Future<void> emit(Object? message) => _messenger.handlePlatformMessage(
            _events,
            _codec.encodeSuccessEnvelope(message),
            (_) {},
          );
      await emit('{"eventType": "trip_state", "data": }');
      await emit(7);
      await emit(
        jsonEncode({
          'eventType': 'trip_state',
          'data': {'state': 'failed', 'errorCode': 'route_failed'},
        }),
      );
      await emit(
        jsonEncode({
          'eventType': 'nav_state',
          'data': jsonEncode({'distanceRemaining': 40, 'arrived': true}),
        }),
      );
      await emit('{"eventType": "user_off_route", "data": ""}');

      expect(listens, 1);
      expect(statuses.single.state, MapBoxTripState.failed);
      expect(statuses.single.errorCode, 'route_failed');
      expect(events.map((e) => e.eventType), [
        MapBoxEvent.nav_state,
        MapBoxEvent.user_off_route,
      ]);
      expect((events.first.data as NavState).arrived, isTrue);
      await a.cancel();
      await b.cancel();
      _messenger.setMockMessageHandler(_events, null);
    });
  });

  group('MapBoxNavigationViewController', () {
    const viewChannel = MethodChannel('flutter_mapbox_navigation/3');
    const viewEvents = 'flutter_mapbox_navigation/3/events';

    setUp(() {
      _messenger.setMockMessageHandler(
        viewEvents,
        (_) async => _codec.encodeSuccessEnvelope(null),
      );
    });
    tearDown(() {
      _messenger
        ..setMockMessageHandler(viewEvents, null)
        ..setMockMethodCallHandler(viewChannel, null);
    });

    void answerView(Object? reply) {
      _messenger.setMockMethodCallHandler(viewChannel, (call) async {
        calls.add(call);
        return reply;
      });
    }

    test('attaches and detaches, hearing the trip on the view’s own events',
        () async {
      answerView(true);
      final heard = <RouteEvent>[];
      final controller = MapBoxNavigationViewController(3, heard.add);
      expect(await controller.attachToTrip(), isTrue);
      await _messenger.handlePlatformMessage(
        viewEvents,
        _codec.encodeSuccessEnvelope(
          '{"eventType": "navigation_finished", "data": ""}',
        ),
        (_) {},
      );
      expect(heard.single.eventType, MapBoxEvent.navigation_finished);
      expect(await controller.detachFromTrip(), isTrue);
      expect(calls.map((c) => c.method), ['attachToTrip', 'detachFromTrip']);
      controller.dispose();
    });

    test('attaching is false where shared trips are not known', () async {
      final controller = MapBoxNavigationViewController(3, null);
      expect(await controller.attachToTrip(), isFalse);
      // An older iOS side answers an unknown call with words.
      answerView('method is not implemented');
      expect(await controller.attachToTrip(), isFalse);
      controller.dispose();
    });

    test('a page’s own trip makes the same calls as before, and only those',
        () async {
      answerView(true);
      answer((_) => null);
      final controller = MapBoxNavigationViewController(3, null);
      final options = MapBoxOptions(progressEvents: false, simulateRoute: true);
      await controller.buildRoute(wayPoints: wayPoints, options: options);
      await controller.startNavigation(options: options);
      await controller.finishNavigation();
      controller.dispose();

      expect(
        calls.map((c) => c.method),
        ['buildRoute', 'startNavigation', 'finishNavigation'],
      );
      expect(calls[1].arguments, options.toMap());
      expect(calls[2].arguments, isNull);
      expect(
        (calls[0].arguments as Map).keys.toSet(),
        {...options.toMap().keys, 'wayPoints'},
      );
    });
  });
}
