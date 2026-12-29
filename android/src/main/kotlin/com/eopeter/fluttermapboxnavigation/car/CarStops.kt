package com.eopeter.fluttermapboxnavigation.car

import com.eopeter.fluttermapboxnavigation.MapArt
import com.mapbox.geojson.Point
import com.mapbox.maps.MapSurface
import com.mapbox.maps.plugin.annotation.annotations
import com.mapbox.maps.plugin.annotation.generated.PointAnnotationManager
import com.mapbox.maps.plugin.annotation.generated.PointAnnotationOptions
import com.mapbox.maps.plugin.annotation.generated.PolylineAnnotationManager
import com.mapbox.maps.plugin.annotation.generated.PolylineAnnotationOptions
import com.mapbox.maps.plugin.annotation.generated.createPointAnnotationManager
import com.mapbox.maps.plugin.annotation.generated.createPolylineAnnotationManager

/** Every stop of the driver's route on the car's map, and the line between. */
internal class CarStops(private val surface: MapSurface, private val art: CarArt) {
    private var pins: PointAnnotationManager? = null
    private var lines: PolylineAnnotationManager? = null

    fun draw(stops: List<CarDriving.Stop>, line: List<Point>) {
        clear()
        if (line.size > 1) {
            lines = surface.annotations.createPolylineAnnotationManager().also {
                it.create(
                    PolylineAnnotationOptions().withPoints(line)
                        .withLineColor(MapArt.ROUTE).withLineWidth(4.0).withLineOpacity(0.75)
                )
            }
        }
        pins = surface.annotations.createPointAnnotationManager().also {
            it.iconAllowOverlap = true
            it.iconIgnorePlacement = true
            // The next one on top of any it shares a corner with.
            it.create(
                stops.sortedWith(compareBy({ stop -> rank(stop.state) }, { stop -> -stop.number }))
                    .mapIndexed { index, stop ->
                        PointAnnotationOptions().withPoint(stop.point)
                            .withIconImage(art.stop(stop.number, stop.state))
                            .withSymbolSortKey(index.toDouble())
                    }
            )
        }
    }

    fun clear() {
        pins?.let(surface.annotations::removeAnnotationManager)
        lines?.let(surface.annotations::removeAnnotationManager)
        pins = null
        lines = null
    }

    companion object {
        const val NEXT = "next"
        const val DONE = "done"

        private fun rank(state: String) = when (state) {
            DONE -> 0
            NEXT -> 2
            else -> 1
        }

        val CarDriving.Stop.point: Point get() = Point.fromLngLat(longitude, latitude)
    }
}
