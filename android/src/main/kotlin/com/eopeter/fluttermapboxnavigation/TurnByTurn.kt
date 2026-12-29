package com.eopeter.fluttermapboxnavigation

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.location.Location
import android.os.Bundle
import com.mapbox.android.core.location.LocationEngineProvider
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.LifecycleOwner
import com.eopeter.fluttermapboxnavigation.databinding.NavigationActivityBinding
import com.eopeter.fluttermapboxnavigation.models.MapBoxEvents
import com.eopeter.fluttermapboxnavigation.models.MapBoxRouteProgressEvent
import com.eopeter.fluttermapboxnavigation.models.Waypoint
import com.eopeter.fluttermapboxnavigation.models.WaypointSet
import com.eopeter.fluttermapboxnavigation.utilities.CustomInfoPanelEndNavButtonBinder
import com.eopeter.fluttermapboxnavigation.utilities.PluginUtilities
import com.google.gson.Gson
import com.mapbox.maps.EdgeInsets
import com.mapbox.navigation.core.reroute.RerouteController
import com.mapbox.navigation.core.reroute.RerouteState
import com.mapbox.navigation.dropin.navigationview.NavigationViewListener
import com.mapbox.navigation.ui.app.internal.SharedApp
import com.mapbox.navigation.ui.app.internal.audioguidance.AudioAction
import com.mapbox.navigation.ui.app.internal.camera.CameraAction
import com.mapbox.navigation.ui.app.internal.camera.TargetCameraMode
import com.mapbox.navigation.ui.app.internal.navigation.NavigationState
import com.mapbox.navigation.ui.app.internal.navigation.NavigationStateAction
import com.eopeter.fluttermapboxnavigation.trip.DEFAULT_FASTER_ROUTE_MIN_SAVING_S
import com.eopeter.fluttermapboxnavigation.trip.TripGuidance
import com.eopeter.fluttermapboxnavigation.trip.TripSession
import com.mapbox.maps.Style
import com.mapbox.api.directions.v5.DirectionsCriteria
import com.mapbox.api.directions.v5.models.RouteLeg
import com.mapbox.api.directions.v5.models.RouteOptions
import com.mapbox.geojson.LineString
import com.mapbox.geojson.Point
import com.mapbox.navigation.base.extensions.applyDefaultNavigationOptions
import com.mapbox.navigation.base.extensions.applyLanguageAndVoiceUnitOptions
import com.mapbox.navigation.base.options.NavigationOptions
import com.mapbox.navigation.base.route.NavigationRoute
import com.mapbox.navigation.base.route.NavigationRouterCallback
import com.mapbox.navigation.base.route.RouterFailure
import com.mapbox.navigation.base.route.RouterOrigin
import com.mapbox.navigation.base.trip.model.RouteLegProgress
import com.mapbox.navigation.base.trip.model.RouteProgress
import com.mapbox.navigation.core.arrival.ArrivalObserver
import com.mapbox.navigation.core.directions.session.RoutesExtra
import com.mapbox.navigation.core.directions.session.RoutesObserver
import com.mapbox.navigation.core.directions.session.RoutesUpdatedResult
import com.mapbox.navigation.core.lifecycle.MapboxNavigationApp
import com.mapbox.navigation.core.trip.session.*
import io.flutter.plugin.common.EventChannel
import com.mapbox.turf.TurfConstants
import com.mapbox.turf.TurfMeasurement
import com.mapbox.turf.TurfMisc
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.*
import kotlin.math.roundToInt
import kotlin.math.hypot
import kotlin.math.abs
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.KProperty
import com.mapbox.maps.MapView

/** Map kept clear between the host's sheet and the centre of the puck. */
private const val PUCK_CLEARANCE_DP = 72f

/** Room for the host's floating buttons under its banner. */
private const val CAMERA_TOP_MARGIN_DP = 64f

/** Keeps the route and its pins off the screen edges in the overview. */
private const val CAMERA_SIDE_MARGIN_DP = 32f

/** A stretch of heavy traffic shorter than this, in metres, gets no tag. */
private const val TRAFFIC_TAG_MIN_RUN_M = 100.0

/** Nor does a delay of fewer minutes than this: not worth a driver's glance. */
private const val TRAFFIC_TAG_MIN_MINUTES = 2

/** How long before the traffic ahead is looked at again on the same route. */
private const val TRAFFIC_RECHECK_MS = 30_000L

/**
 * Where heavy traffic starts when the directions give congestion as a
 * number from 0 to 100, which is how the navigation SDK asks for it. This
 * is the SDK's own line between moderate and heavy, so the tag and the
 * red on the route line agree.
 */
private const val HEAVY_CONGESTION_FROM = 60

/** How far along another way its tag sits, in metres past the fork. */
private const val ALTERNATIVE_TAG_PAST_FORK_M = 200.0

open class TurnByTurn(
    ctx: Context,
    act: Activity,
    bind: NavigationActivityBinding,
    accessToken: String
) : MethodChannel.MethodCallHandler,
    EventChannel.StreamHandler,
    Application.ActivityLifecycleCallbacks {

    open fun initFlutterChannelHandlers() {
        this.methodChannel?.setMethodCallHandler(this)
        val channel = this.eventChannel ?: return
        val relay = EventRelay(this, channel)
        this.eventRelay = relay
        channel.setStreamHandler(relay)
    }

    /**
     * Lets the engine's hold on this view through its event channel go.
     * For when the view is disposed: nothing is sent after this.
     */
    protected fun releaseEventChannel() {
        this.eventSink = null
        this.eventRelay?.release()
        this.eventRelay = null
    }

    /**
     * What the engine holds as the handler of a view's event channel, in
     * place of the view.
     *
     * The engine keeps a handler for as long as it is set, and with it
     * everything the handler can reach. When that was the view, a closed
     * navigation screen stayed within reach for as long as the app ran.
     * Taking the handler off as the view is disposed is not the answer
     * either: the Dart side cancels its stream a moment after the view
     * has gone, and a cancel that finds no handler comes back to it as an
     * error. So this lets go of the view at once, stays to answer that
     * cancel, and takes itself off when it comes.
     */
    private class EventRelay(
        private var view: TurnByTurn?,
        private val channel: EventChannel,
    ) : EventChannel.StreamHandler {
        private var listening = false

        override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
            this.listening = true
            this.view?.onListen(arguments, events)
        }

        override fun onCancel(arguments: Any?) {
            this.listening = false
            val view = this.view
            if (view != null) {
                view.onCancel(arguments)
            } else {
                // The cancel that was being waited for.
                this.channel.setStreamHandler(null)
            }
        }

        /** The view has been disposed. */
        fun release() {
            this.view = null
            // Nobody listening: no cancel is on its way to wait for.
            if (!this.listening) this.channel.setStreamHandler(null)
        }
    }

    open fun initNavigation() {
        // Setting the navigator up makes a new one, and would end the
        // shared trip on the one there is.
        if (TripSession.holdsNavigator) {
            this.setUpAfterHold = TripSession.holds - 1
            this.locationEngine = MapboxNavigationApp.current()?.navigationOptions?.locationEngine as? SteadyLocationEngine
            this.registerObservers()
            return
        }
        this.setUpAfterHold = TripSession.holds
        val engine = SteadyLocationEngine(LocationEngineProvider.getBestLocationEngine(this.context))
        this.locationEngine = engine
        val navigationOptions = NavigationOptions.Builder(this.context)
            .accessToken(this.token)
            // Fixes that wander while the driver stands still are held
            // in place before the navigator sees them.
            .locationEngine(engine)
            .build()

        MapboxNavigationApp
            .setup(navigationOptions)
            .attach(this.activity as LifecycleOwner)

        // initialize navigation trip observers
        this.registerObservers()
    }

    override fun onMethodCall(methodCall: MethodCall, result: MethodChannel.Result) {
        when (methodCall.method) {
            "getPlatformVersion" -> {
                result.success("Android ${android.os.Build.VERSION.RELEASE}")
            }
            "enableOfflineRouting" -> {
                // downloadRegionForOfflineRouting(call, result)
            }
            "buildRoute" -> {
                this.buildRoute(methodCall, result)
            }
            "clearRoute" -> {
                this.clearRoute(methodCall, result)
            }
            "startFreeDrive" -> {
                FlutterMapboxNavigationPlugin.enableFreeDriveMode = true
                this.startFreeDrive()
                result.success(true)
            }
            "startNavigation" -> {
                FlutterMapboxNavigationPlugin.enableFreeDriveMode = false
                this.startNavigation(methodCall, result)
            }
            "finishNavigation" -> {
                this.finishNavigation(methodCall, result)
            }
            "getDistanceRemaining" -> {
                result.success(this.distanceRemaining)
            }
            "getDurationRemaining" -> {
                result.success(this.durationRemaining)
            }
            "setMuted" -> {
                val muted = methodCall.argument<Boolean>("muted") ?: false
                SharedApp.store.dispatch(if (muted) AudioAction.Mute else AudioAction.Unmute)
                TripSession.noteMuted(muted)
                result.success(true)
            }
            "showOverview" -> {
                this.mapLook.wakeMap()
                SharedApp.store.dispatch(CameraAction.SetCameraMode(TargetCameraMode.Overview))
                // Said here and now, not when Drop-In gets round to
                // reporting it: the door view moves the camera on the
                // next fix unless it already knows the overview is up,
                // and any move of its own ends the overview.
                this.sendCameraState("overview")
                result.success(true)
            }
            "recenter", "reCenter" -> {
                this.mapLook.wakeMap()
                if (this.mapLook.isDoorView) {
                    SharedApp.store.dispatch(CameraAction.SetCameraMode(TargetCameraMode.Idle))
                    this.sendCameraState("following")
                    this.lastLocation?.let { this.mapLook.onLocation(it) }
                } else {
                    SharedApp.store.dispatch(CameraAction.SetCameraMode(TargetCameraMode.Following))
                }
                result.success(true)
            }
            "setCameraPadding" -> {
                val density = this.context.resources.displayMetrics.density.toDouble()
                this.hostPadding = EdgeInsets(
                    (methodCall.argument<Double>("top") ?: 0.0) * density,
                    (methodCall.argument<Double>("left") ?: 0.0) * density,
                    (methodCall.argument<Double>("bottom") ?: 0.0) * density,
                    (methodCall.argument<Double>("right") ?: 0.0) * density,
                )
                this.applyHostPadding()
                // The door view frames the map by hand. Left to the next
                // fix, the marker sat behind the host's sheet whenever
                // the sheet came up.
                if (this.mapLook.isDoorView) this.lastLocation?.let { this.mapLook.onLocation(it) }
                result.success(true)
            }
            "setStopPins" -> {
                val pins = methodCall.argument<List<Map<*, *>>>("pins") ?: emptyList()
                this.mapLook.setStopPins(pins)
                result.success(true)
            }
            "setDoorView" -> {
                val enabled = methodCall.argument<Boolean>("enabled") ?: false
                val wasOn = this.mapLook.isDoorView
                this.mapLook.setDoorView(
                    enabled,
                    methodCall.argument<String>("side"),
                    methodCall.argument<Double>("latitude"),
                    methodCall.argument<Double>("longitude"),
                    methodCall.argument<String>("label"),
                )
                // The overview the driver asked for outlasts the door view
                // coming and going. It is theirs to leave, by re-centring;
                // only then does the door view, if it is on, take the camera.
                val overviewUp = this.cameraState == "overview"
                if (enabled && !wasOn && !overviewUp) {
                    // The door view drives the camera by hand.
                    SharedApp.store.dispatch(CameraAction.SetCameraMode(TargetCameraMode.Idle))
                    this.lastLocation?.let { this.mapLook.onLocation(it) }
                } else if (!enabled && wasOn && !overviewUp) {
                    SharedApp.store.dispatch(CameraAction.SetCameraMode(TargetCameraMode.Following))
                }
                result.success(true)
            }
            "setFasterRouteMinimumSaving" -> {
                this.fasterRouteMinSavingS =
                    methodCall.argument<Double>("seconds") ?: DEFAULT_FASTER_ROUTE_MIN_SAVING_S
                this.emitNavState()
                result.success(true)
            }
            "setRouteLook" -> {
                val look = methodCall.argument<String>("look") ?: "normal"
                this.mapLook.setRouteLook(look, if (look == "left") this.routeStillAhead() else null)
                result.success(true)
            }
            "setMarker" -> {
                this.mapLook.setMarker(DriverMarker.from(this.context, methodCall.arguments as? Map<*, *>))
                result.success(true)
            }
            "setNightMode" -> {
                this.nightMode = methodCall.argument<Boolean>("night") ?: false
                this.mapLook.night = this.nightMode
                this.applyMapStyleUris()
                result.success(true)
            }
            "acceptFasterRoute" -> {
                result.success(this.acceptFasterRoute())
            }
            "declineFasterRoute" -> {
                this.fasterAlternative()?.let { this.declinedAlternativeIds.add(it.id) }
                this.emitNavState()
                result.success(true)
            }
            "setTravelMode" -> {
                this.setTravelMode(methodCall.argument<Boolean>("walking") ?: false, result)
            }
            "attachToTrip" -> {
                // Between two trips it is on its way to the next.
                result.success(if (TripSession.isGuiding) this.joinTrip() else TripSession.isMovingOver(this))
            }
            "detachFromTrip" -> {
                val attached = this.attachedToTrip || TripSession.isMovingOver(this)
                TripSession.stayBehind(this)
                this.leaveTrip()
                result.success(attached)
            }
            else -> result.notImplemented()
        }
    }

    private fun buildRoute(methodCall: MethodCall, result: MethodChannel.Result) {
        // The shared trip on this view goes on until guidance along the
        // new route begins, and what is known about it with it.
        if (!this.attachedToTrip) {
            this.isNavigationCanceled = false
            this.offRoute = false
            this.rerouting = false
            this.arrived = false
            this.lastProgress = null
            this.declinedAlternativeIds.clear()
        }
        if (this.routeLeftHidden) {
            this.routeLeftHidden = false
            this.mapLook.setRouteLook("normal", null)
        }
        this.mapLook.leaveDoorView()

        val arguments = methodCall.arguments as? Map<*, *>
        if (arguments != null) this.setOptions(arguments)
        this.addedWaypoints.clear()
        val points = arguments?.get("wayPoints") as? Map<*, *>
        if (points == null || MapboxNavigationApp.current() == null) {
            // Not ready (Drop-In not initialised yet) or no waypoints: reply
            // false instead of crashing on a null navigation instance.
            this.sendEvent(MapBoxEvents.ROUTE_BUILD_FAILED)
            result.success(false)
            return
        }
        for (item in points) {
            val point = item.value as? Map<*, *> ?: continue
            val latitude = point["Latitude"] as? Double ?: continue
            val longitude = point["Longitude"] as? Double ?: continue
            val isSilent = point["IsSilent"] as? Boolean ?: false
            this.addedWaypoints.add(Waypoint(Point.fromLngLat(longitude, latitude),isSilent))
        }
        this.getRoute(this.context)
        result.success(true)
    }

    private fun getRoute(context: Context) {
        val navigation = MapboxNavigationApp.current()
        if (navigation == null) {
            this.sendEvent(MapBoxEvents.ROUTE_BUILD_FAILED)
            return
        }
        navigation.requestRoutes(
            routeOptions = RouteOptions
                .builder()
                .applyDefaultNavigationOptions(navigationMode)
                .applyLanguageAndVoiceUnitOptions(context)
                .coordinatesList(this.addedWaypoints.coordinatesList())
                .waypointIndicesList(this.addedWaypoints.waypointsIndices())
                .waypointNamesList(this.addedWaypoints.waypointsNames())
                .language(navigationLanguage)
                .alternatives(alternatives)
                .steps(true)
                .voiceUnits(navigationVoiceUnits)
                .bannerInstructions(bannerInstructionsEnabled)
                .voiceInstructions(voiceInstructionsEnabled)
                .exclude(DirectionsCriteria.EXCLUDE_TOLL)
                .build(),
            callback = object : NavigationRouterCallback {
                override fun onRoutesReady(
                    routes: List<NavigationRoute>,
                    routerOrigin: RouterOrigin
                ) {
                    this@TurnByTurn.currentRoutes = routes
                    this@TurnByTurn.ownRouteIds.addAll(routes.map { it.id })
                    this@TurnByTurn.sendEvent(
                        MapBoxEvents.ROUTE_BUILT,
                        Gson().toJson(routes.map { it.directionsRoute.toJson() })
                    )
                    // It changes where the navigator's positions come from.
                    if (!TripSession.holdsNavigator) {
                        this@TurnByTurn.binding.navigationView.api.routeReplayEnabled(
                            this@TurnByTurn.simulateRoute
                        )
                    }
                    this@TurnByTurn.binding.navigationView.api.startRoutePreview(routes)
                    this@TurnByTurn.binding.navigationView.customizeViewBinders {
                        this.infoPanelEndNavigationButtonBinder =
                            CustomInfoPanelEndNavButtonBinder(activity) { this@TurnByTurn.sendEvent(it) }
                    }
                }

                override fun onFailure(
                    reasons: List<RouterFailure>,
                    routeOptions: RouteOptions
                ) {
                    this@TurnByTurn.sendEvent(MapBoxEvents.ROUTE_BUILD_FAILED)
                }

                override fun onCanceled(
                    routeOptions: RouteOptions,
                    routerOrigin: RouterOrigin
                ) {
                    this@TurnByTurn.sendEvent(MapBoxEvents.ROUTE_BUILD_CANCELLED)
                }
            }
        )
    }

    private fun clearRoute(methodCall: MethodCall, result: MethodChannel.Result) {
        this.currentRoutes = null
        val navigation = MapboxNavigationApp.current()
        if (!TripSession.isGuiding) navigation?.stopTripSession()
        this.sendEvent(MapBoxEvents.NAVIGATION_CANCELLED)
        result.success(true)
    }

    private fun startFreeDrive() {
        this.binding.navigationView.api.startFreeDrive()
    }

    private fun startNavigation(methodCall: MethodCall, result: MethodChannel.Result) {
        val arguments = methodCall.arguments as? Map<*, *>
        if (arguments != null) {
            this.setOptions(arguments)
        }

        this.startNavigation()

        if (this.currentRoutes != null) {
            result.success(true)
        } else {
            result.success(false)
        }
    }

    private fun finishNavigation(methodCall: MethodCall, result: MethodChannel.Result) {
        if (this.attachedToTrip || TripSession.isMovingOver(this)) {
            TripSession.end()
            result.success(true)
            return
        }
        this.finishNavigation()

        if (this.currentRoutes != null) {
            result.success(true)
        } else {
            result.success(false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startNavigation() {
        if (this.currentRoutes == null) {
            this.sendEvent(MapBoxEvents.NAVIGATION_CANCELLED)
            return
        }
        val routes = this.currentRoutes!!
        TripSession.pageWillStartTrip(this)
        this.ensureOwnNavigator()
        // Leaving the shared trip forgets these with it.
        this.currentRoutes = routes
        this.ownRouteIds.addAll(routes.map { it.id })
        this.isNavigationCanceled = false
        // Whatever route the shared navigation object still holds from a
        // trip before this one is not this trip's to report on.
        val mine = this.currentRoutes!!.map { it.id }.toSet()
        this.leftoverRouteIds = this.activeRoutes.map { it.id }.toSet() - mine
        this.lastProgress = null
        this.guidanceStarted = true
        // The host fades the route while it re-targets and takes it to be
        // back to normal once guidance has started. The SDK draws the new
        // route into the layers it already has, faded ones included.
        this.mapLook.setRouteLook("normal", null)
        // And the last trip's stop is not this one's.
        this.mapLook.setDestinationPin(null, null)
        // Nor its traffic.
        this.clearTrafficTag()
        // Nor is how long the driver stood before it, or the turn the
        // camera was last looking down on.
        this.mapLook.resetPace()
        this.mapLook.dropTurnView()
        this.binding.navigationView.api.startActiveGuidance(this.currentRoutes!!)
        this.sendEvent(MapBoxEvents.NAVIGATION_RUNNING)
        TripSession.pageDidStartTrip(this)
    }

    /**
     * A shared trip leaves the navigator stopped, or never let this view
     * set its own up. A trip of this view's own starts on a fresh one, as
     * on a page just opened.
     */
    private fun ensureOwnNavigator() {
        if (this.setUpAfterHold == TripSession.holds) return
        this.unregisterObservers()
        this.initNavigation()
        this.binding.navigationView.api.routeReplayEnabled(this.simulateRoute)
    }

    private fun finishNavigation(isOffRouted: Boolean = false) {
        TripSession.pageTripFinished(this)
        // The shared trip's navigator is not this view's to stop.
        if (!TripSession.isGuiding) {
            // Null-safe: finishing before Drop-In initialised used to NPE.
            MapboxNavigationApp.current()?.stopTripSession()
            // The navigation object is shared and outlives this view. Left
            // with this trip's route, it handed the next trip's view this
            // trip's progress until that one's own route was in.
            MapboxNavigationApp.current()?.setNavigationRoutes(emptyList())
            // No route, no progress to say the tunnel has ended.
            this.locationEngine?.inTunnel = false
        }
        // Nor any to say the turn the camera was looking down on is past,
        // or to take the traffic tag off a route that is no longer there.
        this.mapLook.dropTurnView()
        this.clearTrafficTag()
        this.guidanceStarted = false
        this.isNavigationCanceled = true
        this.sendEvent(MapBoxEvents.NAVIGATION_CANCELLED)
    }

    /**
     * Keeps [ownRouteIds] up with the trip. A re-route or a new
     * alternative gives the trip routes with ids of their own, and they
     * are this view's as much as the ones it asked for. They are taken
     * as such when the route they replace was this view's, or the first
     * of them already is (this view starting its trip, or switching to
     * an alternative it was offered). Routes that somebody else has set
     * on the navigator are neither.
     */
    private fun adoptRoutes(update: RoutesUpdatedResult) {
        val routes = update.navigationRoutes
        val first = routes.firstOrNull() ?: return
        val replacesOwn = update.reason != RoutesExtra.ROUTES_UPDATE_REASON_NEW &&
            this.activeRoutes.firstOrNull()?.id in this.ownRouteIds
        if (replacesOwn || this.attachedToTrip || first.id in this.ownRouteIds) {
            routes.forEach { this.ownRouteIds.add(it.id) }
        }
    }

    /**
     * The safety net for a view taken down with its trip still running.
     * Nothing else ends a trip but the host asking for it, so a screen
     * that went without asking would leave the navigator guiding along
     * its route with no screen to show it.
     *
     * Only when the route the navigator is on is still one of this
     * view's. The navigator outlives the view, and by the time an old
     * view is disposed a newer one may have a trip of its own on it.
     * That one is not this view's to stop.
     */
    protected fun finishTripLeftRunning() {
        TripSession.stayBehind(this)
        if (this.attachedToTrip) {
            this.leaveTrip()
            return
        }
        if (!this.guidanceStarted) return
        TripSession.pageTripFinished(this)
        this.guidanceStarted = false
        this.isNavigationCanceled = true
        try {
            val navigation = MapboxNavigationApp.current() ?: return
            val running = navigation.getNavigationRoutes().firstOrNull()?.id ?: return
            if (running !in this.ownRouteIds) return
            navigation.stopTripSession()
            navigation.setNavigationRoutes(emptyList())
            this.locationEngine?.inTunnel = false
        } catch (e: java.lang.Exception) {
            Log.w("TurnByTurn", "trip of a disposed view not ended: $e")
        }
    }

    // The shared trip: see TripSession.

    /** Shows the shared trip here. */
    internal fun joinTrip(): Boolean {
        if (this.attachedToTrip) return true
        val attachment = TripSession.attachPage(this) ?: return false
        this.attachedToTrip = true
        this.ownGuidance = TripGuidance().also { it.fasterRouteMinimumSaving = this.fasterRouteMinSavingS }
        this.guidance = attachment.guidance
        this.navigationMode = attachment.request.profile
        this.navigationVoiceUnits =
            if (attachment.request.metric) DirectionsCriteria.METRIC else DirectionsCriteria.IMPERIAL
        this.navigationLanguage = attachment.request.language
        this.alternatives = attachment.request.alternatives
        this.leftoverRouteIds = emptySet()
        this.ownRouteIds.clear()
        this.ownRouteIds.addAll(this.activeRoutes.map { it.id })
        this.currentRoutes = this.activeRoutes
        this.isNavigationCanceled = false
        this.guidanceStarted = true
        this.routeLeftHidden = false
        this.mapLook.setRouteLook("normal", null)
        this.mapLook.setDestinationPin(null, null)
        this.clearTrafficTag()
        this.mapLook.resetPace()
        this.mapLook.dropTurnView()
        this.mapLook.setTrafficLights(this.trafficLightsOn(this.activeRoutes.firstOrNull()))
        // Only the screen's state: setting the routes again would send
        // the trip back to its first leg.
        SharedApp.store.dispatch(NavigationStateAction.Update(NavigationState.ActiveNavigation))
        this.sendEvent(MapBoxEvents.NAVIGATION_RUNNING)
        // The next tick can be a while off with the car parked.
        this.binding.root.post {
            if (!this.attachedToTrip) return@post
            this.lastLocation?.let { this.mapLook.onLocation(it) }
            this.emitNavState()
        }
        return true
    }

    /** Takes the shared trip off this view and leaves it running. */
    internal fun leaveTrip() {
        if (!this.attachedToTrip) return
        this.attachedToTrip = false
        TripSession.pageLeft(this)
        this.guidance = this.ownGuidance.also { it.lastLocation = this.lastLocation }
        this.guidanceStarted = false
        this.isNavigationCanceled = true
        this.currentRoutes = null
        this.ownRouteIds.clear()
        this.mapLook.leaveDoorView()
        this.mapLook.dropTurnView()
        this.clearTrafficTag()
        this.mapLook.setDestinationPin(null, null)
        this.mapLook.setTurnTag(null, null)
        this.mapLook.setAlternativeTags(emptyList())
        this.showFasterRouteOnMap(null)
        this.mapLook.setTrafficLights(emptyList())
        // The navigator still has the route, and Drop-In draws it.
        this.mapLook.setRouteLook("left", null)
        this.routeLeftHidden = true
        SharedApp.store.dispatch(NavigationStateAction.Update(NavigationState.FreeDrive))
    }

    /** The shared trip ended, from here or anywhere else. */
    internal fun sharedTripEnded() {
        if (!this.attachedToTrip) return
        this.sendEvent(MapBoxEvents.NAVIGATION_FINISHED)
        this.leaveTrip()
    }

    /** It was moving over to the next shared trip, and none came. */
    internal fun nextTripNeverCame() = this.sendEvent(MapBoxEvents.NAVIGATION_FINISHED)

    /** Another trip starts, and this view's own ends with it. */
    internal fun tripTakenOver() {
        if (this.guidanceStarted && !this.attachedToTrip) this.finishNavigation()
    }

    private fun setOptions(arguments: Map<*, *>) {
        val navMode = arguments["mode"] as? String
        if (navMode != null) {
            when (navMode) {
                "walking" -> this.navigationMode = DirectionsCriteria.PROFILE_WALKING
                "cycling" -> this.navigationMode = DirectionsCriteria.PROFILE_CYCLING
                "driving" -> this.navigationMode = DirectionsCriteria.PROFILE_DRIVING
            }
        }

        val simulated = arguments["simulateRoute"] as? Boolean
        if (simulated != null) {
            this.simulateRoute = simulated
        }

        val language = arguments["language"] as? String
        if (language != null) {
            this.navigationLanguage = language
        }

        val units = arguments["units"] as? String

        if (units != null) {
            if (units == "imperial") {
                this.navigationVoiceUnits = DirectionsCriteria.IMPERIAL
            } else if (units == "metric") {
                this.navigationVoiceUnits = DirectionsCriteria.METRIC
            }
        }

        this.mapStyleUrlDay = arguments["mapStyleUrlDay"] as? String
        this.mapStyleUrlNight = arguments["mapStyleUrlNight"] as? String

        //Set the style Uri
        if (this.mapStyleUrlDay == null) this.mapStyleUrlDay = Style.MAPBOX_STREETS
        if (this.mapStyleUrlNight == null) this.mapStyleUrlNight = Style.DARK

        this.applyMapStyleUris()

        this.initialLatitude = arguments["initialLatitude"] as? Double
        this.initialLongitude = arguments["initialLongitude"] as? Double

        val zm = arguments["zoom"] as? Double
        if (zm != null) {
            this.zoom = zm
        }

        val br = arguments["bearing"] as? Double
        if (br != null) {
            this.bearing = br
        }

        val tt = arguments["tilt"] as? Double
        if (tt != null) {
            this.tilt = tt
        }

        val optim = arguments["isOptimized"] as? Boolean
        if (optim != null) {
            this.isOptimized = optim
        }

        val anim = arguments["animateBuildRoute"] as? Boolean
        if (anim != null) {
            this.animateBuildRoute = anim
        }

        val altRoute = arguments["alternatives"] as? Boolean
        if (altRoute != null) {
            this.alternatives = altRoute
        }

        val voiceEnabled = arguments["voiceInstructionsEnabled"] as? Boolean
        if (voiceEnabled != null) {
            this.voiceInstructionsEnabled = voiceEnabled
        }

        val bannerEnabled = arguments["bannerInstructionsEnabled"] as? Boolean
        if (bannerEnabled != null) {
            this.bannerInstructionsEnabled = bannerEnabled
        }

        val longPress = arguments["longPressDestinationEnabled"] as? Boolean
        if (longPress != null) {
            this.longPressDestinationEnabled = longPress
        }

        val progress = arguments["progressEvents"] as? Boolean
        if (progress != null) {
            this.progressEvents = progress
        }

        val onMapTap = arguments["enableOnMapTapCallback"] as? Boolean
        if (onMapTap != null) {
            this.enableOnMapTapCallback = onMapTap
        }
    }

    open fun registerObservers() {
        // register event listeners
        MapboxNavigationApp.current()?.registerBannerInstructionsObserver(this.bannerInstructionObserver)
        MapboxNavigationApp.current()?.registerVoiceInstructionsObserver(this.voiceInstructionObserver)
        MapboxNavigationApp.current()?.registerOffRouteObserver(this.offRouteObserver)
        MapboxNavigationApp.current()?.registerRoutesObserver(this.routesObserver)
        MapboxNavigationApp.current()?.registerLocationObserver(this.locationObserver)
        MapboxNavigationApp.current()?.registerRouteProgressObserver(this.routeProgressObserver)
        MapboxNavigationApp.current()?.registerArrivalObserver(this.arrivalObserver)
        MapboxNavigationApp.current()?.getRerouteController()
            ?.registerRerouteStateObserver(this.rerouteStateObserver)
        this.binding.navigationView.addListener(this.cameraListener)
    }

    open fun unregisterObservers() {
        // unregister event listeners to prevent leaks or unnecessary resource consumption
        MapboxNavigationApp.current()?.unregisterBannerInstructionsObserver(this.bannerInstructionObserver)
        MapboxNavigationApp.current()?.unregisterVoiceInstructionsObserver(this.voiceInstructionObserver)
        MapboxNavigationApp.current()?.unregisterOffRouteObserver(this.offRouteObserver)
        MapboxNavigationApp.current()?.unregisterRoutesObserver(this.routesObserver)
        MapboxNavigationApp.current()?.unregisterLocationObserver(this.locationObserver)
        MapboxNavigationApp.current()?.unregisterRouteProgressObserver(this.routeProgressObserver)
        MapboxNavigationApp.current()?.unregisterArrivalObserver(this.arrivalObserver)
        MapboxNavigationApp.current()?.getRerouteController()
            ?.unregisterRerouteStateObserver(this.rerouteStateObserver)
        this.binding.navigationView.removeListener(this.cameraListener)
    }

    // Flutter stream listener delegate methods
    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        this.eventSink = events
    }

    override fun onCancel(arguments: Any?) {
        this.eventSink = null
    }

    /**
     * Sends an event to whoever listens on this view's own channel.
     *
     * Every view used to send through one slot shared by the whole
     * plugin, filled by whichever view was listened to last and emptied
     * by whichever was cancelled last. Closing one navigation screen and
     * opening another, the old view's cancel could land after the new
     * view's listen and leave the new screen with no events at all.
     */
    protected fun sendEvent(event: MapBoxEvents, data: String = "") {
        PluginUtilities.sendEvent(this.eventSink, event, data)
    }

    private fun sendEvent(event: MapBoxRouteProgressEvent) {
        PluginUtilities.sendEvent(this.eventSink, event)
    }

    private val context: Context = ctx
    val activity: Activity = act
    private val token: String = accessToken
    open var methodChannel: MethodChannel? = null
    open var eventChannel: EventChannel? = null

    /// Where this view's events go: the listener on its own channel.
    private var eventSink: EventChannel.EventSink? = null
    private var eventRelay: EventRelay? = null

    /// The location engine the navigator was set up with, kept so it can
    /// be told when the route has the driver in a tunnel.
    private var locationEngine: SteadyLocationEngine? = null

    /**
     * Helper class that keeps added waypoints and transforms them to the [RouteOptions] params.
     */
    private val addedWaypoints = WaypointSet()

    // Config
    private var initialLatitude: Double? = null
    private var initialLongitude: Double? = null

    // val wayPoints: MutableList<Point> = mutableListOf()
    private var navigationMode = DirectionsCriteria.PROFILE_DRIVING_TRAFFIC
    var simulateRoute = false
    private var mapStyleUrlDay: String? = null
    private var mapStyleUrlNight: String? = null
    private var navigationLanguage = "en"
    private var navigationVoiceUnits = DirectionsCriteria.IMPERIAL
    private var zoom = 15.0
    private var bearing = 0.0
    private var tilt = 0.0
    private var distanceRemaining: Float? = null
    private var durationRemaining: Double? = null

    private var alternatives = true

    var allowsUTurnAtWayPoints = false
    var enableRefresh = false
    private var voiceInstructionsEnabled = true
    private var bannerInstructionsEnabled = true
    private var longPressDestinationEnabled = true

    /// Whether `progress_change` goes out on every tick. It carries the
    /// whole leg, step by step, and is built and encoded afresh each
    /// second. A host that reads `nav_state` turns it off.
    protected var progressEvents = true
    private var enableOnMapTapCallback = false
    private var animateBuildRoute = true
    private var isOptimized = false

    private var currentRoutes: List<NavigationRoute>? = null
    private var isNavigationCanceled = false

    /// Set once this view has started guidance on a route of its own.
    private var guidanceStarted = false

    /// The shared trip left this view with its line hidden.
    private var routeLeftHidden = false
    private var leftoverRouteIds: Set<String> = emptySet()

    /// Every route that is this view's: the ones it asked for, and the
    /// ones re-routing and alternatives have brought into its trip since.
    private val ownRouteIds = mutableSetOf<String>()

    /// What is known about the trip on this view: its own, or the shared
    /// one while attached to it.
    private var guidance = TripGuidance()
    private var ownGuidance = TripGuidance()
    private var lastLocation by guided(TripGuidance::lastLocation)
    private var lastProgress by guided(TripGuidance::lastProgress)
    private var activeRoutes by guided(TripGuidance::activeRoutes)
    private var offRoute by guided(TripGuidance::offRoute)
    private var rerouting by guided(TripGuidance::rerouting)
    private var arrived by guided(TripGuidance::arrived)
    private var fasterRouteMinSavingS by guided(TripGuidance::fasterRouteMinimumSaving)
    private val declinedAlternativeIds get() = this.guidance.declinedAlternatives
    private val fasterRouteSaving get() = this.guidance.fasterRouteSaving

    private fun <T> guided(field: KMutableProperty1<TripGuidance, T>) =
        object : ReadWriteProperty<TurnByTurn, T> {
            override fun getValue(thisRef: TurnByTurn, property: KProperty<*>): T = field.get(thisRef.guidance)
            override fun setValue(thisRef: TurnByTurn, property: KProperty<*>, value: T) =
                field.set(thisRef.guidance, value)
        }

    /// This view shows the shared trip.
    private var attachedToTrip = false

    /// The shared trip runs and is not on this view: what the navigator
    /// says is not for it.
    private val notMine get() = TripSession.isGuiding && !this.attachedToTrip

    /// Which hold of the shared trip on the navigator this view set its
    /// own up after; see [ensureOwnNavigator].
    private var setUpAfterHold = 0

    /// The speed in the last fix handed to the navigator, in metres a
    /// second. The navigator's own can lag it by a fix or two.
    private var lastRawSpeed = 0f
    private var cameraState: String? = null
    private var hostPadding: EdgeInsets? = null
    private var fasterRouteOnMap: String? = null

    /// Where each other way's tag sits, by route id, for a tap
    /// (`takeAlternativeAt`); the faster way on offer's green tag too.
    private var alternativeTipTargets: List<Pair<Point, String>> = emptyList()
    private var fasterTipTarget: Pair<Point, String>? = null
    private var nightMode = false

    /** Route line, puck, stop pins and the door view. */
    val mapLook: MapLook by lazy { MapLook(ctx, bind.navigationView) }

    /**
     * Bindings to the example layout.
     */
    open val binding: NavigationActivityBinding = bind

    /**
     * Gets notified with location updates.
     *
     * Exposes raw updates coming directly from the location services
     * and the updates enhanced by the Navigation SDK (cleaned up and matched to the road).
     */
    private val locationObserver = object : LocationObserver {
        override fun onNewLocationMatcherResult(locationMatcherResult: LocationMatcherResult) {
            this@TurnByTurn.lastLocation = locationMatcherResult.enhancedLocation
            this@TurnByTurn.guidance.speedLimitKmph = locationMatcherResult.speedLimit?.speedKmph
            this@TurnByTurn.mapLook.onLocation(locationMatcherResult.enhancedLocation)
            // Last, once everything this fix moves on the map is moving.
            this@TurnByTurn.mapLook.paceMap(
                locationMatcherResult.enhancedLocation,
                this@TurnByTurn.lastRawSpeed,
            )
        }

        override fun onNewRawLocation(rawLocation: Location) {
            // Made up or not, this is the speed the navigator was given.
            // A made-up fix says standing still, and that is what lets
            // the map rest while a lost driver is held in place.
            this@TurnByTurn.lastRawSpeed = if (rawLocation.hasSpeed()) rawLocation.speed else 0f
            // A fix the location engine made up to hold a lost driver in
            // place is not the phone speaking.
            if (rawLocation.extras?.getBoolean(SteadyLocationEngine.MADE_UP) == true) return
            this@TurnByTurn.guidance.lastRawFixAtMs = SystemClock.elapsedRealtime()
        }
    }

    private val bannerInstructionObserver = BannerInstructionsObserver { bannerInstructions ->
        if (this.notMine) return@BannerInstructionsObserver
        this.sendEvent(MapBoxEvents.BANNER_INSTRUCTION, bannerInstructions.primary().text())
    }

    private val voiceInstructionObserver = VoiceInstructionsObserver { voiceInstructions ->
        if (this.notMine) return@VoiceInstructionsObserver
        this.sendEvent(MapBoxEvents.SPEECH_ANNOUNCEMENT, voiceInstructions.announcement().toString())
    }

    private val offRouteObserver = OffRouteObserver { offRoute ->
        if (this.notMine) return@OffRouteObserver
        this.offRoute = offRoute
        if (offRoute) {
            this.sendEvent(MapBoxEvents.USER_OFF_ROUTE)
        }
        this.emitNavState()
    }

    private val routesObserver = RoutesObserver { routeUpdateResult ->
        if (this.notMine) return@RoutesObserver
        this.adoptRoutes(routeUpdateResult)
        this.activeRoutes = routeUpdateResult.navigationRoutes
        this.mapLook.setTrafficLights(this.trafficLightsOn(routeUpdateResult.navigationRoutes.firstOrNull()))
        if (routeUpdateResult.navigationRoutes.isNotEmpty()) {
            this.sendEvent(MapBoxEvents.REROUTE_ALONG);
        }
        if (this.fasterAlternative() != null) {
            this.sendEvent(MapBoxEvents.FASTER_ROUTE_FOUND)
        }
        this.emitNavState()
    }

    private val rerouteStateObserver = RerouteController.RerouteStateObserver { state ->
        if (this.notMine) return@RerouteStateObserver
        this.rerouting = state is RerouteState.FetchingRoute
        if (state is RerouteState.Failed) {
            this.sendEvent(MapBoxEvents.FAILED_TO_REROUTE, state.message)
        }
        this.emitNavState()
    }

    /**
     * Reports the Drop-In camera mode to the host, and puts the host's
     * padding back whenever Drop-In recomputes its own.
     */
    private val cameraListener = object : NavigationViewListener() {
        override fun onFollowingCameraMode() = sendCameraState("following")
        override fun onOverviewCameraMode() = sendCameraState("overview")
        override fun onIdleCameraMode() = sendCameraState("free")
        override fun onCameraPaddingChanged(padding: EdgeInsets) {
            val wanted = this@TurnByTurn.hostPadding ?: return
            if (padding != cameraPadding(wanted)) this@TurnByTurn.applyHostPadding()
        }
    }

    private fun sendCameraState(state: String) {
        // The camera is about to move, whatever the driver is doing, and
        // a map resting at a stop has to draw it moving.
        this.mapLook.wakeMap()
        // The door view parks Drop-In's camera on purpose; to the host
        // the map is still following the driver.
        val reported = if (state == "free" && this.mapLook.isDoorView) "following" else state
        if (reported == this.cameraState) return
        this.cameraState = reported
        this.sendEvent(MapBoxEvents.CAMERA_STATE, reported)
        this.mapLook.onCameraState(reported)
    }

    private fun applyHostPadding() {
        val padding = this.hostPadding ?: return
        this.mapLook.hostPadding = padding
        this.mapLook.cameraPadding = cameraPadding(padding)
        SharedApp.store.dispatch(CameraAction.UpdatePadding(cameraPadding(padding)))
    }

    /**
     * Drop-In's following camera centres the puck on the bottom edge of
     * its padding, which left half of it behind the host's sheet, and its
     * overview ran the route to the very edges of the screen. The camera
     * gets room on every side on top of what the host covers.
     */
    private fun cameraPadding(host: EdgeInsets): EdgeInsets {
        val density = this.context.resources.displayMetrics.density
        return EdgeInsets(
            host.top + CAMERA_TOP_MARGIN_DP * density,
            host.left + CAMERA_SIDE_MARGIN_DP * density,
            host.bottom + PUCK_CLEARANCE_DP * density,
            host.right + CAMERA_SIDE_MARGIN_DP * density,
        )
    }

    /**
     * Drop-In picks its day or night URI from the phone's dark mode. The
     * host decides instead (`setNightMode`), so both slots carry the
     * style it asked for.
     */
    private fun applyMapStyleUris() {
        val uri = if (this.nightMode) this.mapStyleUrlNight else this.mapStyleUrlDay
        if (uri == null) return
        this.binding.navigationView.customizeViewOptions {
            mapStyleUriDay = uri
            mapStyleUriNight = uri
        }
    }

    /** Draws the faster route on offer, or takes it off when the offer has gone. */
    private fun showFasterRouteOnMap(faster: NavigationRoute?) {
        if (faster?.id == this.fasterRouteOnMap) return
        this.fasterRouteOnMap = faster?.id
        val navigation = MapboxNavigationApp.current()
        val metadata = faster?.let { navigation?.getAlternativeMetadataFor(it) }
        val geometry = faster?.directionsRoute?.geometry()
        if (faster == null || metadata == null || geometry == null) {
            this.fasterTipTarget = null
            this.mapLook.setFasterRoute(null, 0, null)
            return
        }
        // Only where it leaves the route in use: the shared stretch stays
        // the colour of the route the driver is on.
        val whole = LineString.fromPolyline(geometry, 6)
        val fork = metadata.forkIntersectionOfAlternativeRoute.location
        val branch = TurfMisc.lineSlice(fork, whole.coordinates().last(), whole)
        val yours = this.activeRoutes.firstOrNull()?.directionsRoute?.geometry()?.let {
            val mine = LineString.fromPolyline(it, 6)
            val rest = TurfMisc.lineSlice(
                metadata.forkIntersectionOfPrimaryRoute.location, mine.coordinates().last(), mine)
            TurfMeasurement.along(
                rest, TurfMeasurement.length(rest, TurfConstants.UNIT_METERS) * 0.4, TurfConstants.UNIT_METERS)
        }
        val minutes = ((this.fasterRouteSaving ?: 0.0) / 60.0).roundToInt().coerceAtLeast(1)
        val length = TurfMeasurement.length(branch, TurfConstants.UNIT_METERS)
        this.fasterTipTarget = if (length > 0) {
            TurfMeasurement.along(branch, length * 0.4, TurfConstants.UNIT_METERS) to faster.id
        } else {
            null
        }
        this.mapLook.setFasterRoute(branch, minutes, yours)
    }

    /**
     * Tags every other way with what it costs or saves against the route
     * in use, just past where it leaves it (`MapLook.setAlternativeTags`):
     * like the street tag at a turn, on screen as the driver comes up to
     * the choice. The faster way on offer has its own green tag and is
     * left out.
     */
    private fun labelAlternatives(show: Boolean) {
        val navigation = MapboxNavigationApp.current()
        val routes = this.activeRoutes
        val tips = mutableListOf<Pair<Point, String>>()
        val targets = mutableListOf<Pair<Point, String>>()
        if (show && navigation != null && routes.size > 1) {
            val primaryDuration = routes.first().directionsRoute.duration()
            for (route in routes.drop(1)) {
                if (route.id == this.fasterRouteOnMap) continue
                val metadata = navigation.getAlternativeMetadataFor(route) ?: continue
                val geometry = route.directionsRoute.geometry() ?: continue
                val whole = LineString.fromPolyline(geometry, 6)
                val branch = TurfMisc.lineSlice(
                    metadata.forkIntersectionOfAlternativeRoute.location, whole.coordinates().last(), whole)
                val length = TurfMeasurement.length(branch, TurfConstants.UNIT_METERS)
                if (length <= 0) continue
                val at = TurfMeasurement.along(
                    branch, minOf(ALTERNATIVE_TAG_PAST_FORK_M, length * 0.4), TurfConstants.UNIT_METERS)
                val delta = metadata.infoFromStartOfPrimary.duration - primaryDuration
                tips.add(at to alternativeLabel(delta))
                targets.add(at to route.id)
            }
        }
        this.alternativeTipTargets = targets
        this.mapLook.setAlternativeTags(tips)
    }

    /** What another way costs or saves, to the minute. */
    private fun alternativeLabel(deltaSeconds: Double): String {
        val minutes = (abs(deltaSeconds) / 60.0).roundToInt()
        if (minutes < 1) return "Same time"
        return if (deltaSeconds < 0) "$minutes min faster" else "+$minutes min"
    }

    /**
     * A tap on the map while there is more than one way: the tag of
     * another way takes it, else the line of one within a fingertip (the
     * part that leaves the route in use). Anything else does nothing.
     */
    fun takeAlternativeAt(map: MapView, point: Point) {
        try {
            val mapboxMap = map.getMapboxMap()
            val density = map.resources.displayMetrics.density
            val tap = mapboxMap.pixelForCoordinate(point)
            // A tag is about a thumb wide and a finger tall.
            val tags = this.alternativeTipTargets + listOfNotNull(this.fasterTipTarget)
            for ((at, id) in tags) {
                val p = mapboxMap.pixelForCoordinate(at)
                if (abs(p.x - tap.x) < 60 * density && abs(p.y - tap.y) < 24 * density) {
                    this.takeAlternative(id)
                    return
                }
            }
            val navigation = MapboxNavigationApp.current() ?: return
            val reach = 24 * density
            var best: String? = null
            var bestDistance = reach.toDouble()
            for (route in this.activeRoutes.drop(1)) {
                val metadata = navigation.getAlternativeMetadataFor(route) ?: continue
                val geometry = route.directionsRoute.geometry() ?: continue
                val whole = LineString.fromPolyline(geometry, 6)
                val branch = TurfMisc.lineSlice(
                    metadata.forkIntersectionOfAlternativeRoute.location, whole.coordinates().last(), whole)
                val pixels = branch.coordinates().map { mapboxMap.pixelForCoordinate(it) }
                for (i in 0 until pixels.size - 1) {
                    val d = segmentDistance(tap.x, tap.y, pixels[i].x, pixels[i].y, pixels[i + 1].x, pixels[i + 1].y)
                    if (d < bestDistance) {
                        bestDistance = d
                        best = route.id
                    }
                }
            }
            best?.let { this.takeAlternative(it) }
        } catch (e: java.lang.Exception) {
            Log.w("TurnByTurn", "a tap on another way was not read: $e")
        }
    }

    private fun segmentDistance(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = bx - ax
        val dy = by - ay
        val lengthSquared = dx * dx + dy * dy
        val t = if (lengthSquared == 0.0) 0.0 else (((px - ax) * dx + (py - ay) * dy) / lengthSquared).coerceIn(0.0, 1.0)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    /**
     * Makes another way the route in use, in place — the trip, the door
     * view and the voice carry on — and tells the host (`route_switched`,
     * with the seconds it saves; negative when it takes longer).
     */
    private fun takeAlternative(routeId: String): Boolean {
        val navigation = MapboxNavigationApp.current() ?: return false
        val routes = this.activeRoutes
        val alternative = routes.drop(1).firstOrNull { it.id == routeId } ?: return false
        val metadata = navigation.getAlternativeMetadataFor(alternative)
        val saved = metadata?.let {
            (routes.first().directionsRoute.duration() - it.infoFromStartOfPrimary.duration).roundToInt()
        } ?: 0
        navigation.setNavigationRoutes(listOf(alternative) + routes.filter { it.id != routeId })
        this.sendEvent(MapBoxEvents.ROUTE_SWITCHED, "{\"secondsSaved\":$saved}")
        if (this.attachedToTrip) TripSession.publish(MapBoxEvents.ROUTE_SWITCHED, "{\"secondsSaved\":$saved}")
        return true
    }

    /**
     * The end of the route, marked on the last stretch and in the door
     * view with a pin that points at the stop: from the two points when
     * they are far enough apart to tell, otherwise from the side the
     * directions give for the arrival.
     */
    private fun markDestination(progress: RouteProgress) {
        val leg = progress.currentLegProgress
        val last = leg?.routeLeg?.steps()?.lastOrNull()?.maneuver()
        val arriving = leg?.upcomingStep?.maneuver()?.type() == "arrive" || this.mapLook.isDoorView
        if (last == null || !arriving) {
            this.mapLook.setDestinationPin(null, null)
            return
        }
        val road = last.location()
        val stop = this.mapLook.doorTarget
            ?: progress.navigationRoute.routeOptions.coordinatesList().lastOrNull()
        var bearing: Double? = null
        if (stop != null && TurfMeasurement.distance(road, stop, TurfConstants.UNIT_METERS) >= 4.0) {
            bearing = (TurfMeasurement.bearing(road, stop) + 360.0) % 360.0
        } else {
            val heading = last.bearingBefore()
            val side = last.modifier().orEmpty()
            if (heading != null && side.contains("left")) bearing = (heading + 270.0) % 360.0
            if (heading != null && side.contains("right")) bearing = (heading + 90.0) % 360.0
        }
        this.mapLook.setDestinationPin(road, bearing)
    }

    /** The street the next turn goes onto, tagged at the turn on the map. */
    private fun tagNextTurn(progress: RouteProgress) {
        val step = progress.currentLegProgress?.upcomingStep
        val maneuver = step?.maneuver()
        val street = progress.bannerInstructions?.primary()?.text()
        // Arriving is not a turn: the door view marks the stop itself.
        if (maneuver == null || maneuver.type() == "arrive") {
            this.mapLook.setTurnTag(null, null)
        } else {
            this.mapLook.setTurnTag(maneuver.location(), street ?: step.name())
        }
    }

    /// What the traffic tag was last worked out for, and when.
    private var trafficCheckedRoute: NavigationRoute? = null
    private var trafficCheckedLeg = -1
    private var trafficCheckedAtMs = 0L

    /**
     * Tags the first stretch of heavy traffic ahead with what it costs:
     * "+3 min · Heavy traffic". The red on the line says where; this
     * says how much, which is what makes a driver decide.
     *
     * Worked out again when the route or the leg changes (a refresh of
     * the traffic gives a new route object, so that counts) and every
     * half minute, not on every tick: the line is walked from the driver
     * to the stop each time.
     */
    private fun tagTraffic(progress: RouteProgress) {
        val route = progress.navigationRoute
        val leg = progress.currentLegProgress?.legIndex ?: -1
        val now = SystemClock.elapsedRealtime()
        if (route === this.trafficCheckedRoute && leg == this.trafficCheckedLeg &&
            now - this.trafficCheckedAtMs < TRAFFIC_RECHECK_MS) {
            return
        }
        this.trafficCheckedRoute = route
        this.trafficCheckedLeg = leg
        this.trafficCheckedAtMs = now
        var tag: Pair<Point, String>? = null
        try {
            tag = this.heavyTrafficAhead(progress)
        } finally {
            // Whatever went wrong, the tag from half a minute ago does
            // not stay up in its place.
            this.mapLook.setTrafficTag(tag?.first, tag?.second)
        }
    }

    /** Takes the traffic tag off and forgets what it was worked out for. */
    private fun clearTrafficTag() {
        this.trafficCheckedRoute = null
        this.trafficCheckedLeg = -1
        this.mapLook.setTrafficTag(null, null)
    }

    /**
     * Where the tag goes and what it says, or null for no tag.
     *
     * The delay is the leg's expected time over its typical time, so
     * there is a tag only where the directions give both, and only from
     * two minutes up. The stretch is the first run of heavy or severe
     * pieces from the driver onward that is at least 100 m long, and the
     * tag sits at the middle of it.
     */
    private fun heavyTrafficAhead(progress: RouteProgress): Pair<Point, String>? {
        val legProgress = progress.currentLegProgress ?: return null
        val directions = progress.navigationRoute.directionsRoute
        val legs = directions.legs() ?: return null
        val leg = legs.getOrNull(legProgress.legIndex) ?: return null
        val expected = leg.duration() ?: return null
        val typical = leg.durationTypical() ?: return null
        val minutes = ((expected - typical) / 60.0).roundToInt()
        if (minutes < TRAFFIC_TAG_MIN_MINUTES) return null
        val heavy = this.heavyPieces(leg) ?: return null

        // The congestion is given leg by leg, one level for each piece
        // of the leg's line; the line is given once, for the whole
        // route. So this leg's pieces start after those of the legs
        // before it, and every piece of every leg has to be accounted
        // for, or the two cannot be matched up and nothing is said.
        val geometry = directions.geometry() ?: return null
        val line = LineString.fromPolyline(geometry, 6).coordinates()
        var before = 0
        var pieces = 0
        for ((index, each) in legs.withIndex()) {
            val count = if (index == legProgress.legIndex) heavy.size else this.pieceCount(each) ?: return null
            if (index < legProgress.legIndex) before += count
            pieces += count
        }
        if (line.size != pieces + 1) return null

        val from = legProgress.geometryIndex.coerceIn(0, heavy.size)
        var start = -1
        var length = 0.0
        // One past the end, so a run that reaches the stop is closed too.
        for (index in from..heavy.size) {
            if (index < heavy.size && heavy[index]) {
                if (start < 0) {
                    start = index
                    length = 0.0
                }
                length += TurfMeasurement.distance(
                    line[before + index], line[before + index + 1], TurfConstants.UNIT_METERS)
                continue
            }
            if (start >= 0) {
                if (length >= TRAFFIC_TAG_MIN_RUN_M) {
                    val run = LineString.fromLngLats(line.subList(before + start, before + index + 1))
                    val middle = TurfMeasurement.along(run, length / 2, TurfConstants.UNIT_METERS)
                    return middle to "+$minutes min · Heavy traffic"
                }
                start = -1
            }
        }
        return null
    }

    /**
     * For each piece of [leg]'s line, whether the traffic on it is heavy
     * or worse. Null when the directions came without congestion.
     */
    private fun heavyPieces(leg: RouteLeg): List<Boolean>? {
        val annotation = leg.annotation() ?: return null
        val named: List<String?>? = annotation.congestion()
        if (named != null) return named.map { it == "heavy" || it == "severe" }
        // The navigation SDK asks for numbers in place of names, and a
        // piece nothing is known about comes as null.
        val numbered: List<Int?>? = annotation.congestionNumeric()
        return numbered?.map { it != null && it >= HEAVY_CONGESTION_FROM }
    }

    /** How many pieces [leg]'s line has, going by whichever of its lists is there. */
    private fun pieceCount(leg: RouteLeg): Int? {
        val annotation = leg.annotation() ?: return null
        return annotation.congestionNumeric()?.size
            ?: annotation.congestion()?.size
            ?: annotation.distance()?.size
    }

    /**
     * Takes the camera straight down as the next turn comes up, and back
     * once past it. What counts as a turn, and when, is in [TurnView].
     */
    private fun frameTurn(progress: RouteProgress) {
        val leg = progress.currentLegProgress
        val step = leg?.currentStepProgress
        val turn = leg?.upcomingStep?.maneuver()
        // Off the route there is no turn to trust.
        val guiding = !this.offRoute && !this.rerouting
        val choice = guiding && TurnView.needsChoice(turn?.type(), turn?.modifier())
        val ahead = ArrayList<Point>()
        if (choice && step != null) {
            // The road from the driver to the turn, and the first
            // stretch after it.
            val points = step.stepPoints.orEmpty()
            if (points.size >= 2) {
                val line = LineString.fromLngLats(points)
                val length = TurfMeasurement.length(line, TurfConstants.UNIT_METERS)
                val driven = step.distanceTraveled.toDouble().coerceIn(0.0, length)
                ahead.addAll(
                    TurfMisc.lineSliceAlong(line, driven, length, TurfConstants.UNIT_METERS).coordinates()
                )
            }
            val after = progress.upcomingStepPoints.orEmpty()
            if (after.size >= 2) {
                ahead.addAll(
                    TurfMisc.lineSliceAlong(
                        LineString.fromLngLats(after), 0.0, TurnView.FRAME_AFTER_METRES, TurfConstants.UNIT_METERS,
                    ).coordinates()
                )
            }
        }
        this.mapLook.frameTurn(
            stepKey = (leg?.legIndex ?: 0) * 10_000 + (step?.stepIndex ?: 0),
            needsChoice = choice,
            distanceToTurn = step?.distanceRemaining?.toDouble(),
            distanceIntoStep = if (guiding) step?.distanceTraveled?.toDouble() ?: Double.POSITIVE_INFINITY
            else Double.POSITIVE_INFINITY,
            location = this.lastLocation,
            ahead = ahead,
        )
    }

    /** Where the route in use passes a traffic light. */
    private fun trafficLightsOn(route: NavigationRoute?): List<Point> {
        val lights = ArrayList<Point>()
        route?.directionsRoute?.legs()?.forEach { leg ->
            leg.steps()?.forEach { step ->
                step.intersections()?.forEach { if (it.trafficSignal() == true) lights.add(it.location()) }
            }
        }
        return lights
    }

    /** The part of the route in use that the driver has not driven yet. */
    private fun routeStillAhead(): LineString? {
        val geometry = this.activeRoutes.firstOrNull()?.directionsRoute?.geometry() ?: return null
        val line = LineString.fromPolyline(geometry, 6)
        val travelled = (this.lastProgress?.distanceTraveled ?: 0f).toDouble()
        val length = TurfMeasurement.length(line, TurfConstants.UNIT_METERS)
        if (travelled <= 0.0 || travelled >= length) return line
        return TurfMisc.lineSliceAlong(line, travelled, length, TurfConstants.UNIT_METERS)
    }

    private fun fasterAlternative(): NavigationRoute? = this.guidance.fasterAlternative()

    /**
     * On foot for the last stretch (founder, 2026-10-19): walking
     * directions to the stop from where the driver is, or driving ones
     * again, put in place of the route in use. The trip carries on, so
     * the door view — camera, house numbers, the lit building — and the
     * voice go on without a flicker. A re-route on foot stays on foot:
     * the navigator re-routes with the route's own options. Walking takes
     * no toll exclusion (the Directions API refuses one for it).
     */
    private fun setTravelMode(walking: Boolean, result: MethodChannel.Result) {
        val navigation = MapboxNavigationApp.current()
        val here = this.lastLocation?.let { Point.fromLngLat(it.longitude, it.latitude) }
        val destination = this.activeRoutes.firstOrNull()?.routeOptions?.coordinatesList()?.lastOrNull()
        if (navigation == null || here == null || destination == null) {
            result.success(false)
            return
        }
        val options = RouteOptions.builder()
            .applyDefaultNavigationOptions(
                if (walking) DirectionsCriteria.PROFILE_WALKING else DirectionsCriteria.PROFILE_DRIVING_TRAFFIC
            )
            .applyLanguageAndVoiceUnitOptions(this.context)
            .coordinatesList(listOf(here, destination))
            .language(navigationLanguage)
            .alternatives(!walking && alternatives)
            .steps(true)
            .voiceUnits(navigationVoiceUnits)
            .bannerInstructions(bannerInstructionsEnabled)
            .voiceInstructions(voiceInstructionsEnabled)
        if (!walking) options.exclude(DirectionsCriteria.EXCLUDE_TOLL)
        navigation.requestRoutes(
            options.build(),
            object : NavigationRouterCallback {
                override fun onRoutesReady(routes: List<NavigationRoute>, routerOrigin: RouterOrigin) {
                    if (routes.isEmpty()) {
                        result.success(false)
                        return
                    }
                    // Ours, so the trip's safety nets treat it as this view's.
                    this@TurnByTurn.ownRouteIds.addAll(routes.map { it.id })
                    navigation.setNavigationRoutes(routes)
                    result.success(true)
                }

                override fun onFailure(reasons: List<RouterFailure>, routeOptions: RouteOptions) {
                    result.success(false)
                }

                override fun onCanceled(routeOptions: RouteOptions, routerOrigin: RouterOrigin) {
                    result.success(false)
                }
            },
        )
    }

    private fun acceptFasterRoute(): Boolean {
        val navigation = MapboxNavigationApp.current() ?: return false
        val alternative = this.fasterAlternative() ?: return false
        navigation.setNavigationRoutes(
            listOf(alternative) + this.activeRoutes.filter { it.id != alternative.id }
        )
        return true
    }

    /**
     * Sends the latest guidance state to the host: everything a custom
     * turn-by-turn UI needs, in one event.
     */
    private fun emitNavState() {
        if (this.isNavigationCanceled) return
        val progress = this.lastProgress ?: return
        val faster: NavigationRoute? = try {
            val (state, offered) = this.guidance.navState(progress, this.navigationVoiceUnits != DirectionsCriteria.IMPERIAL)
            this.sendEvent(MapBoxEvents.NAV_STATE, state.toString())
            offered
        } catch (_: java.lang.Exception) {
            // A state that fails to encode is skipped, never fatal.
            return
        }
        // What the map shows for this state is drawn once the state has
        // gone out. Drawn first, a route that would not slice took the
        // whole tick's state down with it.
        try {
            this.showFasterRouteOnMap(faster)
        } catch (e: java.lang.Exception) {
            this.logDrawingFailureOnce("the faster route", e)
        }
        try {
            this.labelAlternatives(!this.offRoute && !this.rerouting)
        } catch (e: java.lang.Exception) {
            this.logDrawingFailureOnce("the other ways' tags", e)
        }
        try {
            this.tagNextTurn(progress)
        } catch (e: java.lang.Exception) {
            this.logDrawingFailureOnce("the next turn's tag", e)
        }
        try {
            this.markDestination(progress)
        } catch (e: java.lang.Exception) {
            this.logDrawingFailureOnce("the pin at the stop", e)
        }
        try {
            this.frameTurn(progress)
        } catch (e: java.lang.Exception) {
            this.logDrawingFailureOnce("the bird's-eye view of the next turn", e)
        }
        try {
            this.tagTraffic(progress)
        } catch (e: java.lang.Exception) {
            this.logDrawingFailureOnce("the tag on heavy traffic", e)
        }
    }

    /// What has already failed to draw: a fault that comes back on every
    /// tick is logged the first time only.
    private val drawingFailuresLogged = mutableSetOf<String>()

    private fun logDrawingFailureOnce(what: String, error: java.lang.Exception) {
        if (this.drawingFailuresLogged.add(what)) Log.w("TurnByTurn", "$what was not drawn: $error")
    }

    /**
     * Gets notified with progress along the currently active route.
     */
    private val routeProgressObserver = RouteProgressObserver { routeProgress ->
        // Whichever route the navigator is carrying the driver along,
        // the location engine has to know when it runs through a tunnel.
        this.locationEngine?.inTunnel = routeProgress.inTunnel
        if (this.notMine) return@RouteProgressObserver
        // update flutter events
        if (!this.isNavigationCanceled && this.guidanceStarted &&
            routeProgress.navigationRoute.id !in this.leftoverRouteIds) {
            try {

                this.distanceRemaining = routeProgress.distanceRemaining
                this.durationRemaining = routeProgress.durationRemaining

                // Not built at all for a host that does not want it:
                // the building is the cost, not the sending.
                if (this.progressEvents) {
                    val progressEvent = MapBoxRouteProgressEvent(routeProgress)
                    this.sendEvent(progressEvent)
                }
                this.lastProgress = routeProgress
                this.emitNavState()
            } catch (_: java.lang.Exception) {
                // handle this error
            }
        }
    }

    private val arrivalObserver: ArrivalObserver = object : ArrivalObserver {
        override fun onFinalDestinationArrival(routeProgress: RouteProgress) {
            if (this@TurnByTurn.notMine) return
            this@TurnByTurn.arrived = true
            this@TurnByTurn.sendEvent(MapBoxEvents.ON_ARRIVAL)
            this@TurnByTurn.emitNavState()
        }

        override fun onNextRouteLegStart(routeLegProgress: RouteLegProgress) {
            // not impl
        }

        override fun onWaypointArrival(routeProgress: RouteProgress) {
            // not impl
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        Log.d("Embedded", "onActivityCreated not implemented")
    }

    override fun onActivityStarted(activity: Activity) {
        Log.d("Embedded", "onActivityStarted not implemented")
    }

    override fun onActivityResumed(activity: Activity) {
        Log.d("Embedded", "onActivityResumed not implemented")
    }

    override fun onActivityPaused(activity: Activity) {
        Log.d("Embedded", "onActivityPaused not implemented")
    }

    override fun onActivityStopped(activity: Activity) {
        Log.d("Embedded", "onActivityStopped not implemented")
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
        Log.d("Embedded", "onActivitySaveInstanceState not implemented")
    }

    override fun onActivityDestroyed(activity: Activity) {
        Log.d("Embedded", "onActivityDestroyed not implemented")
    }
}
