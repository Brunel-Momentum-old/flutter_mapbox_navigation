package com.eopeter.fluttermapboxnavigation.car

import android.graphics.Color
import com.eopeter.fluttermapboxnavigation.HouseNumbers
import com.eopeter.fluttermapboxnavigation.MapArt
import com.eopeter.fluttermapboxnavigation.RouteLook
import com.mapbox.geojson.Point
import com.mapbox.maps.LayerPosition
import com.mapbox.maps.MapSurface
import com.mapbox.maps.Style
import com.mapbox.maps.extension.style.layers.properties.generated.IconAnchor
import com.mapbox.maps.plugin.annotation.AnnotationConfig
import com.mapbox.maps.plugin.annotation.annotations
import com.mapbox.maps.plugin.annotation.generated.PointAnnotationManager
import com.mapbox.maps.plugin.annotation.generated.PointAnnotationOptions
import com.mapbox.maps.plugin.annotation.generated.PolygonAnnotationManager
import com.mapbox.maps.plugin.annotation.generated.PolygonAnnotationOptions
import com.mapbox.maps.plugin.annotation.generated.createPointAnnotationManager
import com.mapbox.maps.plugin.annotation.generated.createPolygonAnnotationManager
import com.mapbox.navigation.ui.maps.building.api.MapboxBuildingsApi
import com.mapbox.navigation.ui.maps.building.model.MapboxBuildingHighlightOptions
import com.mapbox.navigation.ui.maps.building.view.MapboxBuildingView

/**
 * The stop's house in green, with its number over it. The map only knows
 * the buildings on screen, so it is asked again until it has this one.
 */
internal class CarDoorLight(private val surface: MapSurface, private val art: MapArt) {
    private val buildings = MapboxBuildingsApi(surface.getMapboxMap())
    private val view = MapboxBuildingView()
    private val houseNumbers = HouseNumbers()

    // The phone's pale green is lost among the car map's colours.
    private val green = MapboxBuildingHighlightOptions.Builder()
        .fillExtrusionColor(Color.parseColor("#3FA468"))
        .fillExtrusionOpacity(0.95)
        .build()

    private var numbers: PointAnnotationManager? = null
    private var rings: PolygonAnnotationManager? = null
    private var marked: Triple<Point, String?, Boolean>? = null
    private var isOn = false
    private var lit = false
    private var tries = 0

    /** Every tick at the door. */
    fun show(style: Style, night: Boolean, stop: Point, number: String?) {
        isOn = true
        houseNumbers.draw(style, night, number.orEmpty(), stop)
        if (lit || tries >= MOST_TRIES) return
        // Not on screen yet: the map would only say it has no such house.
        val at = surface.getMapboxMap().pixelForCoordinate(stop)
        if (at.x < 0 || at.y < 0) {
            mark(stop, number, ring = false)
            return
        }
        tries += 1
        val attempt = tries
        buildings.queryBuildingToHighlight(stop) { found ->
            if (!isOn) return@queryBuildingToHighlight
            val houses = found.value?.buildings.orEmpty()
            if (houses.isNotEmpty()) {
                lit = true
                surface.getMapboxMap().getStyle {
                    view.highlightBuilding(it, houses, green)
                    underDriver(it)
                    houseNumbers.raise(it)
                }
            }
            mark(stop, number, ring = houses.isEmpty() && attempt >= TRIES_BEFORE_RING)
        }
    }

    /**
     * The number on the house, and a green spot where the map has no
     * building to light.
     */
    private fun mark(stop: Point, number: String?, ring: Boolean) {
        val wanted = Triple(stop, number, ring)
        if (wanted == marked) return
        unmark()
        marked = wanted
        if (ring) {
            // On the ground: not over the driver beside it.
            val under = surface.getMapboxMap().getStyle()?.let(RouteLook::puckLayer)?.let { AnnotationConfig(belowLayerId = it) }
            rings = surface.annotations.createPolygonAnnotationManager(under).also {
                it.create(
                    PolygonAnnotationOptions().withPoints(listOf(MapArt.circle(stop, 15.0)))
                        .withFillColor(MapArt.BUILDING_FILL).withFillOpacity(0.55).withFillOutlineColor(MapArt.GREEN)
                )
            }
        }
        if (number.isNullOrBlank()) return
        numbers = surface.annotations.createPointAnnotationManager().also {
            it.iconAllowOverlap = true
            it.create(
                // Over the house, not on it: its green is what to look for.
                PointAnnotationOptions().withPoint(stop).withIconImage(art.doorBadge(number))
                    .withIconAnchor(IconAnchor.BOTTOM).withIconOffset(listOf(0.0, -6.0))
            )
        }
    }

    private fun unmark() {
        numbers?.let(surface.annotations::removeAnnotationManager)
        rings?.let(surface.annotations::removeAnnotationManager)
        numbers = null
        rings = null
        marked = null
    }

    fun clear() {
        if (!isOn) return
        isOn = false
        lit = false
        tries = 0
        buildings.cancel()
        unmark()
        surface.getMapboxMap().getStyle {
            view.removeBuildingHighlight(it, green)
            underDriver(it)
            houseNumbers.remove(it)
        }
    }

    /** The map goes with it. */
    fun close() {
        isOn = false
        buildings.cancel()
    }

    /** A new style has dropped it all: looked for again from the next tick. */
    fun styleChanged() {
        houseNumbers.forget()
        unmark()
        lit = false
        tries = 0
    }

    private companion object {
        const val MOST_TRIES = 30
        const val TRIES_BEFORE_RING = 4
    }

    /**
     * The SDK adds the lit house on top of everything, when it takes the
     * light off as well, and leaves it there.
     * Over the driver's marker, the next trip's line is drawn over it too.
     */
    private fun underDriver(style: Style) {
        val puck = RouteLook.puckLayer(style) ?: return
        val lit = HouseNumbers.BUILDING_HIGHLIGHT_LAYER
        if (style.styleLayerExists(lit)) style.moveStyleLayer(lit, LayerPosition(null, puck, null))
    }
}
