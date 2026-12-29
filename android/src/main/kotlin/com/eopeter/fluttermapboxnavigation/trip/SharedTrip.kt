package com.eopeter.fluttermapboxnavigation.trip

import android.location.Location
import android.os.Bundle
import android.os.SystemClock
import com.eopeter.fluttermapboxnavigation.SteadyLocationEngine
import com.eopeter.fluttermapboxnavigation.models.MapBoxEvents
import com.mapbox.navigation.base.ExperimentalPreviewMapboxNavigationAPI
import com.mapbox.navigation.base.route.NavigationRoute
import com.mapbox.navigation.base.trip.model.RouteLegProgress
import com.mapbox.navigation.base.trip.model.RouteProgress
import com.mapbox.navigation.core.MapboxNavigation
import com.mapbox.navigation.core.arrival.ArrivalObserver
import com.mapbox.navigation.core.directions.session.RoutesObserver
import com.mapbox.navigation.core.replay.route.ReplayRouteSession
import com.mapbox.navigation.core.replay.route.ReplayRouteSessionOptions
import com.mapbox.navigation.core.reroute.RerouteController
import com.mapbox.navigation.core.reroute.RerouteState
import com.mapbox.navigation.core.trip.session.LocationMatcherResult
import com.mapbox.navigation.core.trip.session.LocationObserver
import com.mapbox.navigation.core.trip.session.OffRouteObserver
import com.mapbox.navigation.core.trip.session.RouteProgressObserver
import com.mapbox.navigation.core.trip.session.TripSessionState
import com.mapbox.navigation.core.trip.session.TripSessionStateObserver
import java.util.UUID

/**
 * One running shared trip: the routes on the navigator and what is known
 * about them. Everything it hears it passes to [TripSession].
 */
@OptIn(ExperimentalPreviewMapboxNavigationAPI::class)
internal class SharedTrip(
    val request: TripRequest,
    private val routes: List<NavigationRoute>,
    val navigation: MapboxNavigation,
) {
    val id: String = UUID.randomUUID().toString()
    val guidance = TripGuidance().also {
        it.activeRoutes = routes
        it.fasterRouteMinimumSaving = request.fasterRouteMinimumSaving
    }

    private var replay: ReplayRouteSession? = null
    private var stopped = false
    private var answer: ((String?) -> Unit)? = null

    /** The navigator has this trip's route, and not the last one's. */
    private var routeSet = false
    private val leftoverRouteIds = navigation.getNavigationRoutes().map { it.id }.toSet()
    private val engine get() = navigation.navigationOptions.locationEngine as? SteadyLocationEngine

    /** [done] gets what went wrong, or null. */
    fun start(done: (String?) -> Unit) {
        answer = done
        // Off with the last route before anything is asked of the session.
        if (leftoverRouteIds.isNotEmpty()) navigation.setNavigationRoutes(emptyList())
        navigation.registerLocationObserver(locations)
        navigation.registerRoutesObserver(routesObserver)
        navigation.registerRouteProgressObserver(progress)
        navigation.registerOffRouteObserver(offRoute)
        navigation.registerArrivalObserver(arrivals)
        navigation.getRerouteController()?.registerRerouteStateObserver(reroutes)
        val simulated = request.simulatesRoute
        if (simulated) startReplay()
        val setRoutes = {
            if (stopped) {
                answer("The trip was ended")
            } else {
                routeSet = true
                navigation.setNavigationRoutes(routes, 0) { result ->
                    if (!stopped) navigation.registerTripSessionStateObserver(session)
                    answer(result.error?.message)
                }
            }
        }
        // The navigator keeps the position the last trip ended at, and
        // would start this one from there. A replay resets it itself.
        if (simulated) setRoutes() else navigation.resetTripSession { setRoutes() }
    }

    private fun answer(problem: String?) {
        val done = answer
        answer = null
        done?.invoke(problem)
    }

    fun stop() {
        stopped = true
        navigation.unregisterTripSessionStateObserver(session)
        navigation.unregisterLocationObserver(locations)
        navigation.unregisterRoutesObserver(routesObserver)
        navigation.unregisterRouteProgressObserver(progress)
        navigation.unregisterOffRouteObserver(offRoute)
        navigation.unregisterArrivalObserver(arrivals)
        navigation.getRerouteController()?.unregisterRerouteStateObserver(reroutes)
        navigation.setNavigationRoutes(emptyList())
        engine?.inTunnel = false
        replay?.let {
            it.onDetached(navigation)
            // Back to the phone's own position for whoever is next.
            navigation.stopTripSession()
        }
        replay = null
        answer("The trip was ended")
    }

    fun simulate() {
        if (!stopped && replay == null) startReplay()
    }

    private fun startReplay() {
        TripSession.startReplaySession(navigation)
        replay = ReplayRouteSession().also {
            it.setOptions(ReplayRouteSessionOptions.Builder().locationResetEnabled(false).build())
            it.onAttached(navigation)
        }
    }

    fun acceptFasterRoute(done: (Boolean) -> Unit) {
        val faster = guidance.fasterAlternative()
        if (faster == null) {
            done(false)
            return
        }
        navigation.setNavigationRoutes(
            listOf(faster) + guidance.activeRoutes.filter { it.id != faster.id }, 0,
        ) { done(it.isValue) }
    }

    private val locations = object : LocationObserver {
        override fun onNewLocationMatcherResult(locationMatcherResult: LocationMatcherResult) {
            guidance.lastLocation = locationMatcherResult.enhancedLocation
            guidance.lastKeyPoints = locationMatcherResult.keyPoints
            guidance.speedLimitKmph = locationMatcherResult.speedLimit?.speedKmph
            TripSession.moved()
        }

        override fun onNewRawLocation(rawLocation: Location) {
            val extras: Bundle? = rawLocation.extras
            if (extras?.getBoolean(SteadyLocationEngine.MADE_UP) == true) return
            guidance.lastRawFixAtMs = SystemClock.elapsedRealtime()
        }
    }

    private val routesObserver = RoutesObserver { update ->
        val now = update.navigationRoutes
        // The one before it, still on its way out.
        if (!routeSet || now.isEmpty()) return@RoutesObserver
        val changedWay = now.first().id != guidance.activeRoutes.firstOrNull()?.id
        guidance.activeRoutes = now
        // Past the door for a parking spot: a new way there, not arrived yet.
        if (changedWay) guidance.arrived = false
        if (changedWay) TripSession.publish(MapBoxEvents.REROUTE_ALONG)
        if (guidance.fasterAlternative() != null) TripSession.publish(MapBoxEvents.FASTER_ROUTE_FOUND)
        TripSession.routesChanged()
        TripSession.ticked()
    }

    private val progress = RouteProgressObserver { progress ->
        if (!routeSet || progress.navigationRoute.id in leftoverRouteIds) return@RouteProgressObserver
        engine?.inTunnel = progress.inTunnel
        guidance.lastProgress = progress
        TripSession.applyMuted()
        TripSession.ticked()
    }

    private val offRoute = OffRouteObserver { off ->
        if (!routeSet) return@OffRouteObserver
        val was = guidance.offRoute
        guidance.offRoute = off
        if (off && !was) TripSession.publish(MapBoxEvents.USER_OFF_ROUTE)
        TripSession.ticked()
    }

    private val reroutes = RerouteController.RerouteStateObserver { state ->
        guidance.rerouting = state is RerouteState.FetchingRoute
        if (state is RerouteState.Failed) TripSession.publish(MapBoxEvents.FAILED_TO_REROUTE, state.message)
        TripSession.ticked()
    }

    private val arrivals = object : ArrivalObserver {
        override fun onFinalDestinationArrival(routeProgress: RouteProgress) {
            guidance.arrived = true
            TripSession.publish(MapBoxEvents.ON_ARRIVAL, "true")
            TripSession.ticked()
        }

        override fun onNextRouteLegStart(routeLegProgress: RouteLegProgress) = Unit

        override fun onWaypointArrival(routeProgress: RouteProgress) {
            TripSession.publish(MapBoxEvents.ON_ARRIVAL, "true")
        }
    }

    /** The button on the SDK's notification stops the session and tells nobody. */
    private val session = TripSessionStateObserver { state ->
        if (state == TripSessionState.STOPPED && !stopped) TripSession.end()
    }
}
