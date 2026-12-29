package com.eopeter.fluttermapboxnavigation

import com.mapbox.api.directions.v5.models.StepManeuver
import com.mapbox.geojson.Point
import com.mapbox.turf.TurfConstants
import com.mapbox.turf.TurfMeasurement

/**
 * The compass direction from the end of the road to [stop]: from the two
 * points when they are far enough apart to tell, otherwise from the side
 * the directions give for the arrival. Null when nothing says.
 */
internal fun directionToStop(arrival: StepManeuver, stop: Point?): Double? {
    val road = arrival.location()
    if (stop != null && TurfMeasurement.distance(road, stop, TurfConstants.UNIT_METERS) >= 4.0) {
        return (TurfMeasurement.bearing(road, stop) + 360.0) % 360.0
    }
    val heading = arrival.bearingBefore() ?: return null
    val side = arrival.modifier().orEmpty()
    return when {
        side.contains("right") -> (heading + 90.0) % 360.0
        side.contains("left") -> (heading + 270.0) % 360.0
        else -> null
    }
}
