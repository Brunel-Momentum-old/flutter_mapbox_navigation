package com.eopeter.fluttermapboxnavigation

import android.location.Location
import android.os.SystemClock
import android.util.Log
import com.mapbox.geojson.LineString
import com.mapbox.geojson.Point
import com.mapbox.maps.MapboxMap
import com.mapbox.navigation.base.trip.model.RouteProgress
import com.mapbox.navigation.ui.maps.camera.data.MapboxNavigationViewportDataSource
import com.mapbox.navigation.ui.maps.camera.state.NavigationCameraState
import com.mapbox.turf.TurfConstants
import com.mapbox.turf.TurfMeasurement
import com.mapbox.turf.TurfMisc
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The step being driven, as far as the camera cares.
 *
 * [needsChoice] is whether it ends in a turn the driver has to pick a way
 * at, with a route that can be trusted. [distanceToTurn] and
 * [distanceIntoStep] are in metres. [ahead] is the road from the driver to
 * the turn and the first stretch after it.
 */
internal class TurnRoad(
    val stepKey: Int,
    val needsChoice: Boolean,
    val distanceToTurn: Double?,
    val distanceIntoStep: Double,
    val ahead: List<Point>,
) {
    companion object {
        /** Off the route there is no turn to trust: not [guiding]. */
        fun of(progress: RouteProgress, guiding: Boolean): TurnRoad {
            val leg = progress.currentLegProgress
            val step = leg?.currentStepProgress
            val turn = leg?.upcomingStep?.maneuver()
            val choice = guiding && TurnView.needsChoice(turn?.type(), turn?.modifier())
            val ahead = ArrayList<Point>()
            if (choice && step != null) {
                // The road from the driver to the turn, and the first
                // stretch after it.
                val points = step.stepPoints.orEmpty()
                if (points.size >= 2) {
                    val line = LineString.fromLngLats(points)
                    val length = TurfMeasurement.length(line, TurfConstants.UNIT_METERS)
                    val driven = step.distanceTraveled.toDouble().coerceIn(0.0, length)
                    // At the very end of the step nothing is left to slice,
                    // and Turf throws.
                    if (driven < length) {
                        ahead.addAll(
                            TurfMisc.lineSliceAlong(line, driven, length, TurfConstants.UNIT_METERS).coordinates()
                        )
                    }
                }
                val after = progress.upcomingStepPoints.orEmpty()
                if (after.size >= 2) {
                    ahead.addAll(
                        TurfMisc.lineSliceAlong(
                            LineString.fromLngLats(after), 0.0, TurnView.FRAME_AFTER_METRES, TurfConstants.UNIT_METERS,
                        ).coordinates()
                    )
                }
            }
            return TurnRoad(
                stepKey = (leg?.legIndex ?: 0) * 10_000 + (step?.stepIndex ?: 0),
                needsChoice = choice,
                distanceToTurn = step?.distanceRemaining?.toDouble(),
                distanceIntoStep = if (guiding) step?.distanceTraveled?.toDouble() ?: Double.POSITIVE_INFINITY
                else Double.POSITIVE_INFINITY,
                ahead = ahead,
            )
        }
    }
}

/**
 * Takes the following camera straight down as a turn comes up, and back to
 * its tilt once past it. When and how close is decided in [TurnView]; this
 * moves the camera.
 *
 * The SDK's following camera goes on placing the driver and turning the
 * map: only its tilt and its zoom are overridden, and only from the moment
 * the view starts to come up until it is fully back. The SDK moves the
 * camera to whatever it is given over the second between two ticks, so a
 * target that changes a little each tick is a smooth move on screen.
 */
internal class TurnCamera(
    private val viewport: MapboxNavigationViewportDataSource,
    private val map: MapboxMap,
    private val cameraState: () -> NavigationCameraState?,
    /** The view comes up or goes. */
    private val onChange: () -> Unit,
) {
    private var failed = false
    private var turnView = TurnView.State()

    // The tilt and zoom the following camera is being held at, while
    // this class has them. Null while the SDK has its camera.
    private var turnPitch: Double? = null
    private var turnZoom: Double? = null
    private var turnZoomTarget: Double? = null
    private var turnViewAtMs = 0L

    /**
     * Runs on every progress tick. [hidden] while something else has the
     * camera. [aheadDp] is the height of clear map above the driver's
     * marker and [halfWidthDp] the width to either side.
     */
    fun frame(road: TurnRoad, location: Location?, hidden: Boolean, aheadDp: Double, halfWidthDp: Double) {
        if (failed) return
        try {
            val now = SystemClock.elapsedRealtime()
            val elapsed = if (turnViewAtMs == 0L) 1.0 else ((now - turnViewAtMs) / 1000.0).coerceIn(0.2, 1.5)
            turnViewAtMs = now

            val choice = road.needsChoice && !hidden
            val wasTopDown = turnView.topDown
            turnView = TurnView.next(
                turnView, road.stepKey, choice, road.distanceToTurn,
                if (hidden) Double.POSITIVE_INFINITY else road.distanceIntoStep,
            )
            if (turnView.topDown != wasTopDown) onChange()

            val tilt = viewport.options.followingFrameOptions.defaultPitch
            // The SDK has the camera and nothing is asked of it.
            if (!turnView.topDown && turnPitch == null) return

            val camera = map.cameraState
            var pitch = turnPitch ?: camera.pitch
            var zoom = turnZoom ?: camera.zoom
            val zoomTarget: Double
            if (turnView.topDown) {
                // While the turn is ahead the zoom follows it in.
                // Through the turn and just past it, it stays where it
                // was: what is ahead then is the whole of the next street.
                if (choice && turnView.stepKey == road.stepKey && location != null) {
                    fit(location, road.ahead, aheadDp, halfWidthDp)?.let { turnZoomTarget = it }
                }
                zoomTarget = turnZoomTarget ?: zoom
            } else {
                // Back to where the SDK's own zoom takes over without a jump.
                zoomTarget = min(zoom, TurnView.TILTED_CLOSEST_ZOOM)
            }
            val pitchTarget = if (turnView.topDown) 0.0 else tilt
            if (cameraState() == NavigationCameraState.FOLLOWING) {
                pitch = TurnView.step(pitch, pitchTarget, tilt / TurnView.EASE_SECONDS * elapsed)
                zoom = TurnView.step(zoom, zoomTarget, TurnView.ZOOM_PER_SECOND * elapsed)
            } else {
                // Nobody is watching the following camera (the overview,
                // a map the driver has moved, the door view): it is
                // simply where it should be when they come back to it.
                pitch = pitchTarget
                zoom = zoomTarget
            }

            if (!turnView.topDown && pitch == pitchTarget && zoom == zoomTarget) {
                // Fully back: the SDK has its camera again.
                drop()
                return
            }
            turnPitch = pitch
            turnZoom = zoom
            viewport.followingPitchPropertyOverride(pitch)
            viewport.followingZoomPropertyOverride(zoom)
            // The SDK reads these when it works the frame out, not when
            // they are set, so it is asked to do that now and not at its
            // next fix.
            viewport.evaluate()
        } catch (e: Exception) {
            failed = true
            Log.w("TurnCamera", "no bird's-eye view at turns: $e")
            try {
                drop()
            } catch (_: Exception) {
                // The camera keeps what it has.
            }
        }
    }

    /**
     * The bird's-eye zoom that has the driver, the turn and the first
     * stretch after it on the clear part of the map.
     */
    private fun fit(location: Location, ahead: List<Point>, aheadDp: Double, halfWidthDp: Double): Double? {
        if (ahead.isEmpty()) return null
        val heading = (if (location.hasBearing()) location.bearing.toDouble() else map.cameraState.bearing) * PI / 180
        val northMetres = 111_320.0
        val eastMetres = northMetres * cos(location.latitude * PI / 180)
        val points = ahead.map {
            val north = (it.latitude() - location.latitude) * northMetres
            val east = (it.longitude() - location.longitude) * eastMetres
            TurnView.Offset(
                ahead = east * sin(heading) + north * cos(heading),
                side = east * cos(heading) - north * sin(heading),
            )
        }
        return TurnView.fitZoom(points, aheadDp, halfWidthDp, location.latitude)
    }

    /**
     * Hands the camera back to the SDK at once: for a trip starting or
     * ending, and when the view has eased all the way back.
     */
    fun drop() {
        turnView = TurnView.State()
        turnPitch = null
        turnZoom = null
        turnZoomTarget = null
        turnViewAtMs = 0L
        try {
            viewport.followingPitchPropertyOverride(null)
            viewport.followingZoomPropertyOverride(null)
            viewport.evaluate()
        } catch (e: Exception) {
            Log.w("TurnCamera", "camera not handed back after a turn: $e")
        }
    }
}
