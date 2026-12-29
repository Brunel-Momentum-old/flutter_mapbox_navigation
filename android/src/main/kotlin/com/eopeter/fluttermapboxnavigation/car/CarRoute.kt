package com.eopeter.fluttermapboxnavigation.car

import android.content.Context
import com.eopeter.fluttermapboxnavigation.MapArt
import com.eopeter.fluttermapboxnavigation.RouteLook
import com.eopeter.fluttermapboxnavigation.directionToStop
import com.mapbox.geojson.Point
import com.mapbox.maps.MapSurface
import com.mapbox.maps.Style
import com.mapbox.maps.extension.style.layers.properties.generated.IconRotationAlignment
import com.mapbox.maps.plugin.annotation.AnnotationConfig
import com.mapbox.maps.plugin.annotation.annotations
import com.mapbox.maps.plugin.annotation.generated.PointAnnotationManager
import com.mapbox.maps.plugin.annotation.generated.PointAnnotationOptions
import com.mapbox.maps.plugin.annotation.generated.createPointAnnotationManager
import com.mapbox.navigation.base.route.NavigationRoute
import com.mapbox.navigation.base.trip.model.RouteProgress
import com.mapbox.navigation.ui.maps.route.arrow.api.MapboxRouteArrowApi
import com.mapbox.navigation.ui.maps.route.arrow.api.MapboxRouteArrowView
import com.mapbox.navigation.ui.maps.route.arrow.model.RouteArrowOptions
import com.mapbox.navigation.ui.maps.route.line.api.MapboxRouteLineApi
import com.mapbox.navigation.ui.maps.route.line.api.MapboxRouteLineView

/**
 * The route on the car's map: its line, the arrow at the next turn, the
 * lights and stop signs on the way and the pins where it ends.
 */
internal class CarRoute(private val context: Context, private val surface: MapSurface, private val art: MapArt, private val carArt: CarArt) {
    private var lineApi: MapboxRouteLineApi? = null
    private var lineView: MapboxRouteLineView? = null
    private val arrows = MapboxRouteArrowApi()
    private var arrowView: MapboxRouteArrowView? = null
    private var pins: PointAnnotationManager? = null
    private var style: Style? = null

    private var route: NavigationRoute? = null
    private var stop: Point? = null
    private var progress: RouteProgress? = null

    /** The line alone: the whole route's own pins are up. */
    var plain = false
        set(value) {
            if (value == field) return
            field = value
            drawExtras()
        }

    fun onStyle(style: Style, night: Boolean) {
        this.style = style
        stopDrawing()
        val options = RouteLook.options(
            context, RouteLook.resources(night), RouteLook.anchor(style) ?: RouteLook.PUCK_LAYER,
        )
        lineApi = MapboxRouteLineApi(options)
        lineView = MapboxRouteLineView(options).also { it.initializeLayers(style) }
        arrowView = MapboxRouteArrowView(RouteArrowOptions.Builder(context).build())
        drawLine()
        drawExtras()
    }

    /** Null for no trip. */
    fun set(route: NavigationRoute?, stop: Point?, progress: RouteProgress?) {
        this.route = route
        this.stop = stop
        this.progress = progress
        drawLine()
        drawExtras()
    }

    fun tick(progress: RouteProgress) {
        this.progress = progress
        val style = style ?: return
        lineApi?.updateWithRouteProgress(progress) { update ->
            // Worked out in the background: the style may have gone.
            if (this.style === style) lineView?.renderRouteLineUpdate(style, update)
        }
        drawArrow()
    }

    /** The driver's marker is at [at]: the line behind it fades. */
    fun travelled(at: Point) {
        val style = style ?: return
        val update = lineApi?.updateTraveledRouteLine(at) ?: return
        lineView?.renderRouteLineUpdate(style, update)
    }

    private fun drawLine() {
        val style = style ?: return
        val legIndex = progress?.currentLegProgress?.legIndex ?: 0
        lineApi?.setNavigationRoutes(listOfNotNull(route), legIndex) { drawn ->
            if (this.style === style) lineView?.renderRouteDrawData(style, drawn)
        }
    }

    private fun drawExtras() {
        val style = style ?: return
        CarRoadSigns.draw(
            if (plain) emptyList() else CarRoadSigns.along(route?.directionsRoute), style, art, carArt,
        )
        drawPins(style)
        drawArrow()
    }

    private fun drawArrow() {
        val style = style ?: return
        val now = progress
        if (now == null || route == null || plain) {
            arrowView?.render(style, arrows.clearArrows())
        } else {
            arrowView?.renderManeuverUpdate(style, arrows.addUpcomingManeuverArrow(now))
        }
    }

    /**
     * The end of the road, with an arrow pointing at the stop, and a dot
     * for each stop on the way.
     */
    private fun drawPins(style: Style) {
        pins?.let(surface.annotations::removeAnnotationManager)
        pins = null
        if (plain) return
        val ends = route?.directionsRoute?.legs().orEmpty().mapNotNull { it.steps()?.lastOrNull()?.maneuver() }
        val last = ends.lastOrNull() ?: return
        val direction = directionToStop(last, stop)
        // Under the driver's marker, which ends up in the same place.
        val under = RouteLook.puckLayer(style)?.let { AnnotationConfig(belowLayerId = it) }
        pins = surface.annotations.createPointAnnotationManager(under).also {
            it.iconRotationAlignment = IconRotationAlignment.MAP
            it.iconAllowOverlap = true
            it.iconIgnorePlacement = true
            for (between in ends.dropLast(1)) {
                it.create(
                    PointAnnotationOptions().withPoint(between.location()).withIconImage(art.destinationPin(pointing = false))
                )
            }
            it.create(
                PointAnnotationOptions().withPoint(last.location())
                    .withIconImage(art.destinationPin(pointing = direction != null))
                    .withIconRotate(direction ?: 0.0)
            )
        }
    }

    private fun stopDrawing() {
        lineApi?.cancel()
        lineView?.cancel()
    }

    fun close() {
        stopDrawing()
        style = null
    }

    /** The style is on its way out. */
    fun styleGone() {
        style = null
    }
}
