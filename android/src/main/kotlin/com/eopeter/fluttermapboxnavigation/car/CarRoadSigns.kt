package com.eopeter.fluttermapboxnavigation.car

import com.eopeter.fluttermapboxnavigation.MapArt
import com.eopeter.fluttermapboxnavigation.RouteLook
import com.mapbox.api.directions.v5.models.DirectionsRoute
import com.mapbox.geojson.Feature
import com.mapbox.geojson.FeatureCollection
import com.mapbox.geojson.Point
import com.mapbox.maps.Style
import com.mapbox.maps.extension.style.expressions.dsl.generated.get
import com.mapbox.maps.extension.style.expressions.dsl.generated.interpolate
import com.mapbox.maps.extension.style.layers.addLayer
import com.mapbox.maps.extension.style.layers.addLayerBelow
import com.mapbox.maps.extension.style.layers.generated.symbolLayer
import com.mapbox.maps.extension.style.sources.addSource
import com.mapbox.maps.extension.style.sources.generated.GeoJsonSource
import com.mapbox.maps.extension.style.sources.generated.geoJsonSource
import com.mapbox.maps.extension.style.sources.getSourceAs

/**
 * The traffic lights and stop signs along the route on the car's map.
 * Known only where the directions carry them.
 */
internal object CarRoadSigns {
    enum class Kind(val image: String) { LIGHT("car-road-signs-light"), STOP("car-road-signs-stop") }

    data class Sign(val kind: Kind, val at: Point)

    private const val ID = "car-road-signs"
    private const val IMAGE = "sign"

    /**
     * A turn is the last crossing of one step and the first of the next:
     * it is named once.
     */
    fun along(route: DirectionsRoute?): List<Sign> {
        val signs = ArrayList<Sign>()
        for (leg in route?.legs().orEmpty()) for (step in leg.steps().orEmpty()) {
            for (crossing in step.intersections().orEmpty()) {
                val kind = when {
                    crossing.trafficSignal() == true -> Kind.LIGHT
                    crossing.stopSign() == true -> Kind.STOP
                    else -> continue
                }
                val sign = Sign(kind, crossing.location())
                if (sign != signs.lastOrNull()) signs.add(sign)
            }
        }
        return signs
    }

    /** None takes them off. */
    fun draw(signs: List<Sign>, style: Style, art: MapArt, carArt: CarArt) {
        val features = FeatureCollection.fromFeatures(
            signs.map { sign ->
                Feature.fromGeometry(sign.at).also { it.addStringProperty(IMAGE, sign.kind.image) }
            }
        )
        style.getSourceAs<GeoJsonSource>(ID)?.let {
            it.featureCollection(features)
            return
        }
        if (signs.isEmpty()) return
        style.addImage(Kind.LIGHT.image, art.trafficLight())
        style.addImage(Kind.STOP.image, carArt.stopSign())
        style.addSource(geoJsonSource(ID) { featureCollection(features) })
        val layer = symbolLayer(ID, ID) {
            iconImage(get { literal(IMAGE) })
            // As on the phone: both lights of a crossing, over the road
            // names, smaller the further out the map is.
            iconAllowOverlap(true)
            iconIgnorePlacement(true)
            iconSize(
                interpolate {
                    linear()
                    zoom()
                    stop { literal(14.0); literal(0.45) }
                    stop { literal(16.0); literal(0.62) }
                    stop { literal(17.5); literal(0.8) }
                }
            )
            // A route's worth of them from far out is confetti.
            minZoom(13.5)
        }
        val puck = RouteLook.puckLayer(style)
        if (puck != null) style.addLayerBelow(layer, puck) else style.addLayer(layer)
    }
}
