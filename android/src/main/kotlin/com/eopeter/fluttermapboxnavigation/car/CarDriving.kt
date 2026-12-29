package com.eopeter.fluttermapboxnavigation.car

import android.content.Context
import android.view.Surface

/**
 * The shared trip on a car's screen: the host app owns the screen and its
 * templates, this draws the map and says what to put on them. It knows
 * nothing of Android Auto itself. Main thread only.
 */
object CarDriving {
    enum class Phase { NO_TRIP, LOADING, DRIVING, ARRIVED }

    /** One turn. [type] and [modifier] are Mapbox's own words. */
    data class Turn(
        val type: String,
        val modifier: String?,
        /** Of the way out of a roundabout. */
        val degrees: Double?,
        val exit: Int?,
        val text: String,
        val road: String?,
        val drivingSide: String,
    )

    /** [directions] are Mapbox's own words; [active] is the one to take. */
    data class Lane(val directions: List<String>, val active: String?)

    data class State(
        val phase: Phase = Phase.NO_TRIP,
        val destinationName: String? = null,
        /** A stop added on the way there, while it is still ahead. */
        val viaName: String? = null,
        val turn: Turn? = null,
        val metersToTurn: Double? = null,
        val secondsToTurn: Double? = null,
        val then: Turn? = null,
        val lanes: List<Lane> = emptyList(),
        val metersLeft: Double? = null,
        val secondsLeft: Double? = null,
        val rerouting: Boolean = false,
        val gpsLost: Boolean = false,
        val muted: Boolean = false,
    )

    data class Stop(val number: Int, val latitude: Double, val longitude: Double, val state: String)

    var state: State = State()
        private set

    /** Told every change of [state]. */
    var onState: ((State) -> Unit)? = null

    fun openSurface(context: Context, surface: Surface, width: Int, height: Int, dpi: Int) {}

    fun closeSurface() {}

    /** The edges of what the car's own panels leave free. */
    fun keepClear(left: Int, top: Int, right: Int, bottom: Int) {}

    /** The car asks for a light or a dark map. */
    fun setDark(dark: Boolean) {}

    /** As `setMarker` on a page: `lib/mapbox/truck_marker.dart`. */
    fun setMarker(marker: Map<*, *>?) {}

    /** `SpeedWarning.toMap()` in the host. */
    fun setSpeedWarning(values: Map<*, *>?) {}

    /** The stop driven to: its house turns green near the door. */
    fun setDestination(latitude: Double?, longitude: Double?, number: String?) {}

    /** The whole route instead of the drive; null goes back. [line] is
     *  latitude, longitude, latitude, … */
    fun showStops(stops: List<Stop>?, line: List<Double>) {}

    fun setMuted(muted: Boolean) {}

    fun pan(dx: Float, dy: Float) {}

    fun zoom(x: Float, y: Float, factor: Float) {}

    /** Follows the driver again after [pan] or [zoom]. */
    fun recenter() {}

    /** The car's host asks for a drive that runs by itself. */
    fun simulate() {}
}
