// ignore_for_file: public_member_api_docs

import 'dart:convert';

/// One instruction the driver has to follow: what to do and onto which
/// road. [type] and [modifier] are the Directions API vocabulary
/// (`turn` / `merge` / `arrive` / `roundabout` …, and `left` /
/// `slight right` / `uturn` / `straight` …).
class NavManeuver {
  const NavManeuver({this.type, this.modifier, this.text, this.secondaryText});

  factory NavManeuver.fromJson(Map<String, dynamic> json) => NavManeuver(
        type: _string(json['type']),
        modifier: _string(json['modifier']),
        text: _string(json['text']),
        secondaryText: _string(json['secondaryText']),
      );

  final String? type;
  final String? modifier;

  /// Primary banner text, usually the road being turned onto.
  final String? text;
  final String? secondaryText;

  @override
  bool operator ==(Object other) =>
      other is NavManeuver &&
      other.type == type &&
      other.modifier == modifier &&
      other.text == text &&
      other.secondaryText == secondaryText;

  @override
  int get hashCode => Object.hash(type, modifier, text, secondaryText);
}

/// One lane at the upcoming maneuver.
class NavLane {
  const NavLane({
    this.indications = const [],
    this.valid = false,
    this.activeIndication,
  });

  factory NavLane.fromJson(Map<String, dynamic> json) => NavLane(
        indications: [
          if (json['indications'] case final List<dynamic> indications)
            for (final i in indications)
              if (i != null) i.toString(),
        ],
        valid: json['valid'] == true,
        activeIndication: _string(json['active']),
      );

  /// Every direction painted on the lane (`left`, `straight`, …).
  final List<String> indications;

  /// Whether the lane can be used for the upcoming maneuver.
  final bool valid;

  /// Which of [indications] applies to the route, when the SDK says.
  final String? activeIndication;

  @override
  bool operator ==(Object other) =>
      other is NavLane &&
      other.valid == valid &&
      other.activeIndication == activeIndication &&
      other.indications.join(',') == indications.join(',');

  @override
  int get hashCode =>
      Object.hash(valid, activeIndication, indications.join(','));
}

/// A faster route the SDK has found. It is only ever an offer: nothing
/// switches until `acceptFasterRoute` is called.
class NavFasterRoute {
  const NavFasterRoute({required this.savingSeconds});

  final double savingSeconds;

  @override
  bool operator ==(Object other) =>
      other is NavFasterRoute && other.savingSeconds == savingSeconds;

  @override
  int get hashCode => savingSeconds.hashCode;
}

/// Everything a custom turn-by-turn UI needs, sent once per progress
/// tick while guidance is running.
class NavState {
  const NavState({
    this.maneuver,
    this.distanceToManeuver,
    this.then,
    this.lanes = const [],
    this.speedLimit,
    this.speedLimitUnit,
    this.distanceRemaining,
    this.durationRemaining,
    this.eta,
    this.offRoute = false,
    this.rerouting = false,
    this.fasterRoute,
    this.arrived = false,
    this.legsRemaining,
    this.latitude,
    this.longitude,
    this.bearing,
    this.speed,
    this.roadName,
    this.fixAgeSeconds,
  });

  /// Accepts the event payload as a map (Android) or a JSON string (iOS).
  /// Returns null for anything else.
  static NavState? tryParse(Object? data) {
    Object? decoded = data;
    if (decoded is String) {
      if (decoded.isEmpty) return null;
      try {
        decoded = jsonDecode(decoded);
      } on FormatException {
        return null;
      }
    }
    if (decoded is! Map) return null;
    return NavState.fromJson(decoded.cast<String, dynamic>());
  }

  factory NavState.fromJson(Map<String, dynamic> json) {
    final maneuver = json['maneuver'];
    final then = json['then'];
    final faster = json['fasterRoute'];
    final etaMs = _num(json['etaEpochMs']);
    return NavState(
      maneuver: maneuver is Map
          ? NavManeuver.fromJson(maneuver.cast<String, dynamic>())
          : null,
      distanceToManeuver: _num(json['distanceToManeuver'])?.toDouble(),
      then: then is Map
          ? NavManeuver.fromJson(then.cast<String, dynamic>())
          : null,
      lanes: [
        if (json['lanes'] case final List<dynamic> lanes)
          for (final lane in lanes)
            if (lane is Map) NavLane.fromJson(lane.cast<String, dynamic>()),
      ],
      speedLimit: _num(json['speedLimit'])?.round(),
      speedLimitUnit: _string(json['speedLimitUnit']),
      distanceRemaining: _num(json['distanceRemaining'])?.toDouble(),
      durationRemaining: _num(json['durationRemaining'])?.toDouble(),
      eta: etaMs == null
          ? null
          : DateTime.fromMillisecondsSinceEpoch(etaMs.round()),
      offRoute: json['offRoute'] == true,
      rerouting: json['rerouting'] == true,
      fasterRoute: faster is Map && _num(faster['savingSeconds']) != null
          ? NavFasterRoute(
              savingSeconds: _num(faster['savingSeconds'])!.toDouble(),
            )
          : null,
      arrived: json['arrived'] == true,
      legsRemaining: _num(json['legsRemaining'])?.round(),
      latitude: _num(json['latitude'])?.toDouble(),
      longitude: _num(json['longitude'])?.toDouble(),
      bearing: _num(json['bearing'])?.toDouble(),
      speed: _num(json['speed'])?.toDouble(),
      roadName: _string(json['roadName']),
      fixAgeSeconds: _num(json['fixAgeSeconds'])?.toDouble(),
    );
  }

  /// The upcoming maneuver. Null before the first instruction arrives.
  final NavManeuver? maneuver;

  /// Metres to [maneuver].
  final double? distanceToManeuver;

  /// The maneuver straight after [maneuver], when the SDK announces one.
  final NavManeuver? then;

  /// Lanes at [maneuver], left to right. Empty when there is no lane
  /// guidance.
  final List<NavLane> lanes;

  /// Posted limit in [speedLimitUnit] (`km/h` or `mph`). Null when
  /// unknown.
  final int? speedLimit;
  final String? speedLimitUnit;

  /// Metres and seconds left on the whole route.
  final double? distanceRemaining;
  final double? durationRemaining;
  final DateTime? eta;

  /// The driver has left the route and no new one has replaced it yet.
  final bool offRoute;

  /// A new route is being fetched.
  final bool rerouting;

  /// Set while a faster route is on offer.
  final NavFasterRoute? fasterRoute;

  final bool arrived;

  /// How many places of the trip come after the one driven to now: 0 on
  /// the way to the destination, 1 while one more stop comes first. Null
  /// from a native side that does not say.
  final int? legsRemaining;

  /// The matched location guidance is running on.
  final double? latitude;
  final double? longitude;
  final double? bearing;

  /// Metres per second.
  final double? speed;
  final String? roadName;

  /// Seconds since the phone last reported a position.
  ///
  /// The navigator keeps ticking when fixes stop, carrying on from the
  /// last one, so a steady stream of states does not mean the driver's
  /// position is known. This is how a host tells that GPS has gone.
  final double? fixAgeSeconds;
}

/// How the route line is drawn. See
/// `MapBoxNavigationViewController.setRouteLook`.
enum NavRouteLook {
  /// The route in its own colours.
  normal,

  /// Washed out: the position on it is only the last one known.
  faded,

  /// The driver has left it: grey and dashed until a new route replaces
  /// it.
  left,
}

/// The driver's marker on the navigation map. See
/// `MapBoxNavigationViewController.setMarker`.
class NavMarker {
  /// The SDK's pin.
  const NavMarker.pin()
      : truck = false,
        modelAsset = null,
        scale = null,
        rotation = const [0, 0, 0];

  /// A 3D model from the host's Flutter assets: a glTF binary in metres,
  /// +Y up, front towards +Z, origin on the ground under its middle.
  ///
  /// [scale] is a Mapbox style expression for `model-scale` (an array of
  /// three numbers by zoom). [rotation] is applied to the model before
  /// the heading, in degrees `[x, y, z]`. If the model cannot be found
  /// or loaded the plugin shows the pin instead.
  const NavMarker.model({
    required String this.modelAsset,
    required List<Object> this.scale,
    this.rotation = const [0, 0, 0],
  }) : truck = true;

  final bool truck;
  final String? modelAsset;
  final List<Object>? scale;
  final List<double> rotation;

  Map<String, Object?> toMap() => {
        'marker': truck ? 'truck' : 'pin',
        'modelAsset': modelAsset,
        'scale': scale == null ? null : jsonEncode(scale),
        'rotation': rotation,
      };
}

/// A numbered pin for a stop, shown while the map is in overview.
class NavStopPin {
  const NavStopPin({
    required this.latitude,
    required this.longitude,
    required this.label,
    this.current = false,
    this.partner = false,
  });

  final double latitude;
  final double longitude;

  /// What is written on the pin — the stop's number on the route, or for
  /// a [partner] the tag under it ("Sam · waiting").
  final String label;

  /// The stop being driven to: drawn larger, with a halo.
  final bool current;

  /// Another driver's position rather than a stop: drawn as a person,
  /// and shown in every camera mode, not just the overview.
  final bool partner;

  Map<String, Object?> toMap() => {
        'latitude': latitude,
        'longitude': longitude,
        'label': label,
        'current': current,
        'kind': partner ? 'partner' : 'stop',
      };
}

/// The driver took another way by tapping it on the map
/// (`MapBoxEvent.route_switched`).
class RouteSwitched {
  const RouteSwitched({required this.secondsSaved});

  /// What the new way saves against the old one; negative when it takes
  /// longer.
  final int secondsSaved;

  /// Accepts the event payload as a map (Android) or a JSON string (iOS).
  static RouteSwitched? tryParse(Object? data) {
    var decoded = data;
    if (decoded is String) {
      if (decoded.isEmpty) return null;
      try {
        decoded = jsonDecode(decoded);
      } on FormatException {
        return null;
      }
    }
    if (decoded is String) return tryParse(decoded);
    if (decoded is! Map) return null;
    final seconds = decoded['secondsSaved'];
    return seconds is num ? RouteSwitched(secondsSaved: seconds.round()) : null;
  }
}

/// What the map camera is doing.
enum NavCameraState {
  /// Tracking the driver.
  following,

  /// Showing the whole remaining route.
  overview,

  /// Left where the driver panned it.
  free;

  static NavCameraState? tryParse(Object? data) {
    var value = data;
    if (value is String && value.startsWith('"')) {
      try {
        value = jsonDecode(value);
      } on FormatException {
        return null;
      }
    }
    return switch (value) {
      'following' => NavCameraState.following,
      'overview' => NavCameraState.overview,
      'free' => NavCameraState.free,
      _ => null,
    };
  }
}

String? _string(Object? value) {
  final s = value?.toString().trim();
  return s == null || s.isEmpty ? null : s;
}

num? _num(Object? value) => value is num ? value : null;
