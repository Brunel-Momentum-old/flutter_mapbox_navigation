package com.eopeter.fluttermapboxnavigation.trip

import android.location.Location
import android.os.SystemClock
import com.mapbox.navigation.base.route.NavigationRoute
import com.mapbox.navigation.base.trip.model.RouteProgress
import com.mapbox.navigation.core.lifecycle.MapboxNavigationApp
import org.json.JSONArray
import org.json.JSONObject

/**
 * What is known about one running trip, with no map or page involved.
 *
 * A page's own trip keeps one of these. The shared trip's belongs to
 * [TripSession], and a page that attaches uses that one, so nothing is
 * forgotten when it closes.
 */
internal class TripGuidance {
    var lastLocation: Location? = null

    /** The way the navigator has the driver going from the last one to it. */
    var lastKeyPoints: List<Location> = emptyList()

    /** When the phone last reported a position, on the uptime clock. */
    var lastRawFixAtMs: Long? = null
    var lastProgress: RouteProgress? = null
    var activeRoutes: List<NavigationRoute> = emptyList()
    var offRoute = false
    var rerouting = false
    var arrived = false
    var speedLimitKmph: Int? = null
    val declinedAlternatives = mutableSetOf<String>()

    /** How much faster an alternative has to be before it is offered. */
    var fasterRouteMinimumSaving = DEFAULT_FASTER_ROUTE_MIN_SAVING_S

    /** What [fasterAlternative] last found, in seconds. */
    var fasterRouteSaving: Double? = null
        private set

    /** The alternative worth offering right now, if any. */
    fun fasterAlternative(): NavigationRoute? {
        val navigation = MapboxNavigationApp.current() ?: return null
        val routes = activeRoutes
        if (routes.size < 2) return null
        val primaryDuration = routes.first().directionsRoute.duration()
        var best: NavigationRoute? = null
        var bestSaving = fasterRouteMinimumSaving
        for (route in routes.drop(1)) {
            if (declinedAlternatives.contains(route.id)) continue
            val metadata = navigation.getAlternativeMetadataFor(route) ?: continue
            val saving = primaryDuration - metadata.infoFromStartOfPrimary.duration
            if (saving >= bestSaving) {
                best = route
                bestSaving = saving
            }
        }
        fasterRouteSaving = if (best == null) null else bestSaving
        return best
    }

    /**
     * Everything a custom turn-by-turn UI needs, in one message, and the
     * faster route it offers.
     */
    fun navState(progress: RouteProgress, metric: Boolean): Pair<JSONObject, NavigationRoute?> {
        val state = JSONObject()
        state.put("distanceRemaining", progress.distanceRemaining.toDouble())
        state.put("durationRemaining", progress.durationRemaining)
        state.put(
            "etaEpochMs",
            System.currentTimeMillis() + (progress.durationRemaining * 1000).toLong()
        )
        state.put("offRoute", offRoute)
        state.put("rerouting", rerouting)
        // The navigator keeps ticking when fixes stop, so the host
        // needs to be told how old the last real one is.
        lastRawFixAtMs?.let {
            state.put("fixAgeSeconds", (SystemClock.elapsedRealtime() - it) / 1000.0)
        }
        state.put("arrived", arrived)
        // Not said when either half is unknown: 0 means "on the way to
        // the destination", and the host acts on it.
        val legCount = progress.navigationRoute.directionsRoute.legs()?.size
        val legIndex = progress.currentLegProgress?.legIndex
        if (legCount != null && legIndex != null) {
            state.put("legsRemaining", maxOf(legCount - 1 - legIndex, 0))
        }

        progress.currentLegProgress?.currentStepProgress?.let {
            state.put("distanceToManeuver", it.distanceRemaining.toDouble())
        }

        val banner = progress.bannerInstructions
        if (banner != null) {
            val maneuver = JSONObject()
            banner.primary().type()?.let { maneuver.put("type", it) }
            banner.primary().modifier()?.let { maneuver.put("modifier", it) }
            maneuver.put("text", banner.primary().text())
            banner.secondary()?.text()?.takeIf { it.isNotEmpty() }
                ?.let { maneuver.put("secondaryText", it) }
            state.put("maneuver", maneuver)

            val sub = banner.sub()
            if (sub != null) {
                val lanes = JSONArray()
                for (component in sub.components() ?: emptyList()) {
                    if (component.type() != "lane") continue
                    val lane = JSONObject()
                    lane.put("indications", JSONArray(component.directions() ?: emptyList<String>()))
                    lane.put("valid", component.active() ?: false)
                    component.activeDirection()?.let { lane.put("active", it) }
                    lanes.put(lane)
                }
                if (lanes.length() > 0) {
                    state.put("lanes", lanes)
                } else {
                    val then = JSONObject()
                    sub.type()?.let { then.put("type", it) }
                    sub.modifier()?.let { then.put("modifier", it) }
                    then.put("text", sub.text())
                    state.put("then", then)
                }
            }
        }

        speedLimitKmph?.let { kmph ->
            state.put(
                "speedLimit",
                if (metric) kmph else Math.round(kmph / 1.609344 / 5.0).toInt() * 5
            )
            state.put("speedLimitUnit", if (metric) "km/h" else "mph")
        }

        lastLocation?.let {
            state.put("latitude", it.latitude)
            state.put("longitude", it.longitude)
            if (it.hasBearing()) state.put("bearing", it.bearing.toDouble())
            if (it.hasSpeed()) state.put("speed", it.speed.toDouble())
        }

        val offered = if (!offRoute && !rerouting) fasterAlternative() else null
        if (offered != null) {
            fasterRouteSaving?.let {
                state.put("fasterRoute", JSONObject().put("savingSeconds", it))
            }
        }
        return state to offered
    }
}
