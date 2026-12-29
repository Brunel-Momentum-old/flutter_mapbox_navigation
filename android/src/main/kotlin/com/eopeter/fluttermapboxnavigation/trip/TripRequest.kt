package com.eopeter.fluttermapboxnavigation.trip

import android.content.Context
import com.eopeter.fluttermapboxnavigation.models.Waypoint
import com.eopeter.fluttermapboxnavigation.models.WaypointSet
import com.mapbox.api.directions.v5.DirectionsCriteria
import com.mapbox.api.directions.v5.models.RouteOptions
import com.mapbox.navigation.base.extensions.applyDefaultNavigationOptions
import com.mapbox.navigation.base.extensions.applyLanguageAndVoiceUnitOptions

/** How much faster an alternative has to be before it is offered. */
internal const val DEFAULT_FASTER_ROUTE_MIN_SAVING_S = 120.0

/** The traffic profile takes three stops at most. */
private const val TRAFFIC_PROFILE_MAX_WAYPOINTS = 3

/**
 * Where a shared trip goes, and how. The defaults are the ones a page
 * starts with.
 */
data class TripRequest(
    /** The start first, the destination last. At least two. */
    val waypoints: List<Waypoint>,
    /** The host's own id for the destination, handed back as it came. */
    val destinationId: String? = null,
    val destinationName: String? = waypoints.lastOrNull()?.name,
    /** "drivingWithTraffic", "driving", "cycling" or "walking". */
    val mode: String = "drivingWithTraffic",
    /** "metric" or "imperial". */
    val units: String = "metric",
    val language: String = "en",
    val alternatives: Boolean = true,
    val allowsUTurnAtWaypoints: Boolean? = null,
    /** Drives the route by itself, for trying a trip out at a desk. */
    val simulatesRoute: Boolean = false,
    /** Seconds an alternative has to save before it is offered. */
    val fasterRouteMinimumSaving: Double = DEFAULT_FASTER_ROUTE_MIN_SAVING_S,
) {
    companion object {
        /**
         * Reads what `MapBoxTrip.start` sends. Null when the stops cannot
         * be read.
         */
        fun from(arguments: Map<*, *>?): TripRequest? {
            val keepOrder = arguments?.get("isOptimized") as? Boolean ?: false
            val waypoints = waypoints(arguments?.get("wayPoints") as? Map<*, *>, keepOrder) ?: return null
            return TripRequest(
                waypoints = waypoints,
                destinationId = arguments?.get("destinationId") as? String,
                destinationName = arguments?.get("destinationName") as? String ?: waypoints.lastOrNull()?.name,
                mode = arguments?.get("mode") as? String
                    ?: if (waypoints.size > TRAFFIC_PROFILE_MAX_WAYPOINTS) "driving" else "drivingWithTraffic",
                units = arguments?.get("units") as? String ?: "metric",
                language = arguments?.get("language") as? String ?: "en",
                alternatives = arguments?.get("alternatives") as? Boolean ?: true,
                allowsUTurnAtWaypoints = arguments?.get("allowsUTurnAtWayPoints") as? Boolean,
                simulatesRoute = arguments?.get("simulateRoute") as? Boolean ?: false,
                fasterRouteMinimumSaving = (arguments?.get("fasterRouteMinimumSaving") as? Number)?.toDouble()
                    ?: DEFAULT_FASTER_ROUTE_MIN_SAVING_S,
            )
        }

        /** The stops the Dart side sent, or null when any of them is unusable. */
        private fun waypoints(points: Map<*, *>?, keepOrder: Boolean): List<Waypoint>? {
            if (points == null) return null
            val stops = points.values.map { value ->
                val point = value as? Map<*, *> ?: return null
                val name = point["Name"] as? String ?: return null
                val latitude = (point["Latitude"] as? Number)?.toDouble() ?: return null
                val longitude = (point["Longitude"] as? Number)?.toDouble() ?: return null
                val silent = point["IsSilent"] as? Boolean ?: false
                val order = (point["Order"] as? Number)?.toInt() ?: 0
                order to Waypoint(name, longitude, latitude, silent)
            }
            return (if (keepOrder) stops else stops.sortedBy { it.first }).map { it.second }
        }
    }

    val metric: Boolean get() = units != "imperial"

    val profile: String
        get() = when (mode) {
            "walking" -> DirectionsCriteria.PROFILE_WALKING
            "cycling" -> DirectionsCriteria.PROFILE_CYCLING
            "driving" -> DirectionsCriteria.PROFILE_DRIVING
            else -> DirectionsCriteria.PROFILE_DRIVING_TRAFFIC
        }

    fun routeOptions(context: Context): RouteOptions {
        val stops = WaypointSet()
        waypoints.forEach { stops.add(it) }
        val options = RouteOptions.builder()
            .applyDefaultNavigationOptions(profile)
            .applyLanguageAndVoiceUnitOptions(context)
            .coordinatesList(stops.coordinatesList())
            .waypointIndicesList(stops.waypointsIndices())
            .waypointNamesList(stops.waypointsNames())
            .language(language)
            .alternatives(alternatives)
            .steps(true)
            .voiceUnits(if (metric) DirectionsCriteria.METRIC else DirectionsCriteria.IMPERIAL)
            .bannerInstructions(true)
            .voiceInstructions(true)
        // Walking refuses any road class to leave out.
        if (mode != "walking") options.exclude(DirectionsCriteria.EXCLUDE_TOLL)
        allowsUTurnAtWaypoints?.let { options.continueStraight(!it) }
        return options.build()
    }
}
