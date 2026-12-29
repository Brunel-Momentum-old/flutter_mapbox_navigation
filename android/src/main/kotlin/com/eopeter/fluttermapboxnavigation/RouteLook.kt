package com.eopeter.fluttermapboxnavigation

import android.content.Context
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.CASING_DAY
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.CASING_NIGHT
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.ROUTE
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.TRAFFIC_HEAVY
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.TRAFFIC_MODERATE
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.TRAFFIC_SEVERE
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.TRAVELLED_DAY
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.TRAVELLED_NIGHT
import com.mapbox.maps.Style
import com.mapbox.navigation.ui.maps.route.line.model.MapboxRouteLineOptions
import com.mapbox.navigation.ui.maps.route.line.model.RouteLineColorResources
import com.mapbox.navigation.ui.maps.route.line.model.RouteLineResources

/** How the route line looks and where it goes, on the phone and in the car. */
internal object RouteLook {
    /**
     * The least time between two updates of where the route line
     * turns from travelled to still ahead, in nanoseconds: four a
     * second. The SDK's own is sixteen a second (62.5 ms), and each
     * one is a change to the line's layers that the map then has to
     * draw.
     */
    const val TRAVELLED_LINE_UPDATE_NS = 250_000_000L

    // The layer the SDK draws the driver's marker in.
    const val PUCK_LAYER = "mapbox-location-indicator-layer"

    // The layer the SDK draws the 3D truck in, when that is the marker.
    const val MODEL_PUCK_LAYER = "mapbox-location-model-layer"
    const val MODEL_PUCK_SOURCE = "mapbox-location-model-source"

    // The route line goes under the first of these the style has: under
    // street names where it can, and under the puck whatever happens.
    // Left to itself it was drawn last, on top of the puck.
    private val ANCHORS = listOf(
        "road-label-navigation",
        "road-label",
        "road-label-simple",
        PUCK_LAYER,
        MODEL_PUCK_LAYER,
    )

    /** The layer in [style] the route line goes under. */
    fun anchor(style: Style): String? = ANCHORS.firstOrNull { style.styleLayerExists(it) }

    /** The layer the driver's marker is drawn in, whichever it is. */
    fun puckLayer(style: Style): String? =
        listOf(PUCK_LAYER, MODEL_PUCK_LAYER).firstOrNull { style.styleLayerExists(it) }

    /** The route line's colours, for the day map or the night one. */
    fun resources(night: Boolean): RouteLineResources {
        val travelled = if (night) TRAVELLED_NIGHT else TRAVELLED_DAY
        val colors = RouteLineColorResources.Builder()
            .routeDefaultColor(ROUTE)
            .routeUnknownCongestionColor(ROUTE)
            .routeLowCongestionColor(ROUTE)
            .routeModerateCongestionColor(TRAFFIC_MODERATE)
            .routeHeavyCongestionColor(TRAFFIC_HEAVY)
            .routeSevereCongestionColor(TRAFFIC_SEVERE)
            .routeCasingColor(if (night) CASING_NIGHT else CASING_DAY)
            .routeLineTraveledColor(travelled)
            // One faded line with no edge of its own, as on iOS.
            .routeLineTraveledCasingColor(travelled)
            .build()
        return RouteLineResources.Builder()
            .routeLineColorResources(colors)
            .originWaypointIcon(R.drawable.host_no_waypoint)
            .destinationWaypointIcon(R.drawable.host_no_waypoint)
            .build()
    }

    fun options(context: Context, resources: RouteLineResources?, anchor: String): MapboxRouteLineOptions {
        val builder = MapboxRouteLineOptions.Builder(context)
        resources?.let { builder.withRouteLineResources(it) }
        return builder
            .withRouteLineBelowLayerId(anchor)
            .withVanishingRouteLineEnabled(true)
            .vanishingRouteLineUpdateInterval(TRAVELLED_LINE_UPDATE_NS)
            .build()
    }
}
