package com.eopeter.fluttermapboxnavigation.car

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.eopeter.fluttermapboxnavigation.DriverMarker
import com.eopeter.fluttermapboxnavigation.trip.TripSession
import com.mapbox.geojson.Point
import com.mapbox.turf.TurfConstants
import com.mapbox.turf.TurfMeasurement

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
        /** Off the route as well: there is no turn to show until it is over. */
        val rerouting: Boolean = false,
        val gpsLost: Boolean = false,
        val muted: Boolean = false,
    )

    data class Stop(val number: Int, val latitude: Double, val longitude: Double, val state: String)

    var state: State = State()
        private set

    /** Told every change of [state]. Set for as long as a car is connected. */
    var onState: ((State) -> Unit)? = null
        set(value) {
            field = value
            connectionChanged()
        }

    private var surfaces: CarSurfaceMap? = null
    private var map: CarMap? = null
    private var idle: CarIdleLocation? = null
    private var context: Context? = null

    // What the host has said, kept for the next surface and the next trip.
    private var dark = false
    private var clear: IntArray? = null
    private var marker: Map<*, *>? = null
    private var destination: Point? = null
    private var destinationNumber: String? = null
    private var stops: List<Stop>? = null
    private var stopsLine: List<Point> = emptyList()

    private var following = false
    private var tripId: String? = null
    private var joinedAtMs = 0L
    private var gps = CarGps()
    private var speeding = CarSpeeding()
    private var voice = CarVoice()
    private var beep: CarSpeedSound? = null

    // The surface.

    /** The surface stays the caller's, to let go of after [closeSurface]. */
    fun openSurface(context: Context, surface: Surface, width: Int, height: Int, dpi: Int) {
        val app = context.applicationContext ?: context
        this.context = app
        val surfaces = surfaces ?: CarSurfaceMap(app).also { surfaces = it }
        try {
            closeSurface()
            surfaces.open(surface, width, height, dpi)
            clear?.let { (left, top, right, bottom) -> surfaces.keepClear(left, top, right, bottom) }
            val made = surfaces.surfaceMap ?: return
            map = CarMap(surfaces.surfaceContext, made, width, height)
        } catch (e: Exception) {
            // The turns still go on the car's own cards.
            Log.e(TAG, "no map on the car's screen", e)
            map = null
            surfaces.close()
        }
        map?.let {
            it.setMarker(DriverMarker.from(app, marker))
            it.keepClear(surfaces.clear)
            it.setNight(dark)
            it.showStops(stops, stopsLine)
        }
        idle = CarIdleLocation(app) { at -> map?.rest(at) }
        tripId = null
        connectionChanged()
        follow()
    }

    fun closeSurface() {
        idle?.set(false)
        idle = null
        map?.close()
        map = null
        surfaces?.close()
        connectionChanged()
    }

    /** The edges of what the car's own panels leave free. */
    fun keepClear(left: Int, top: Int, right: Int, bottom: Int) {
        clear = intArrayOf(left, top, right, bottom)
        val surfaces = surfaces ?: return
        surfaces.keepClear(left, top, right, bottom)
        map?.keepClear(surfaces.clear)
    }

    /** The car asks for a light or a dark map. */
    fun setDark(dark: Boolean) {
        this.dark = dark
        map?.setNight(dark)
    }

    // What the host knows and a trip does not carry.

    /** As `setMarker` on a page: `lib/mapbox/truck_marker.dart`. */
    fun setMarker(marker: Map<*, *>?) {
        this.marker = marker
        val context = context ?: return
        map?.setMarker(DriverMarker.from(context, marker))
    }

    /** `SpeedWarning.toMap()` in the host. */
    fun setSpeedWarning(values: Map<*, *>?) {
        speeding.settings = CarSpeeding.Settings.from(values)
    }

    /** The stop driven to: its house turns green near the door. */
    fun setDestination(latitude: Double?, longitude: Double?, number: String?) {
        destination = if (latitude == null || longitude == null) null else Point.fromLngLat(longitude, latitude)
        destinationNumber = number
        applyDestination()
    }

    /** The end of the trip that is running. */
    private val tripEnd: Point?
        get() = TripSession.runningRequest?.waypoints?.lastOrNull()?.let { it.point }

    private fun applyDestination() {
        // By place: never the last stop's number on the way to the next.
        val end = tripEnd
        val told = destination
        val same = end != null && told != null &&
            TurfMeasurement.distance(end, told, TurfConstants.UNIT_METERS) < SAME_PLACE_M
        map?.doorNumber = destinationNumber?.trim().takeIf { same }
    }

    /** The whole route instead of the drive; null goes back. [line] is
     *  latitude, longitude, latitude, … */
    fun showStops(stops: List<Stop>?, line: List<Double>) {
        this.stops = stops
        stopsLine = line.chunked(2).filter { it.size == 2 }.map { Point.fromLngLat(it[1], it[0]) }
        map?.showStops(stops, stopsLine)
        refresh()
    }

    /** For every trip, on the phone too. */
    fun setMuted(muted: Boolean) = TripSession.setMuted(muted)

    // The driver's fingers.

    /** As the car says it: how far the finger has come since the last time,
     *  more than zero when it went left or up. */
    fun pan(dx: Float, dy: Float) {
        map?.pan(dx, dy)
    }

    /** [factor] 2 is one zoom level closer, around [x], [y] on the surface.
     *  While following the driver it keeps on doing that. */
    fun zoom(x: Float, y: Float, factor: Float) {
        map?.zoom(x, y, factor)
    }

    /** Follows the driver again after [pan] or [zoom]. */
    fun recenter() {
        map?.recenter()
    }

    /** The car's host asks for a drive that runs by itself. */
    fun simulate() = TripSession.simulate()

    // The trip.

    /** Follows the shared trip only while there is a car to show it on. */
    private fun connectionChanged() {
        val wanted = onState != null || map != null
        if (wanted == following) return
        following = wanted
        if (wanted) {
            TripSession.add(trip)
            follow()
        } else {
            TripSession.remove(trip)
            TripSession.simulatesAll = false
            clock.removeCallbacksAndMessages(null)
            beep?.stop()
            letGoOfTrip()
            state = State()
        }
    }

    private val trip = object : TripSession.Listener {
        override fun onTripChanged() = follow()

        override fun onTripMoved() {
            val guidance = TripSession.guidance ?: return
            if (TripSession.tripId != tripId) return
            draw { map -> guidance.lastLocation?.let { map.move(it, guidance.lastKeyPoints) } }
        }

        override fun onTripTick() {
            if (TripSession.tripId != tripId) return follow()
            val guidance = TripSession.guidance ?: return
            val guiding = !guidance.offRoute && !guidance.rerouting && !gps.lost
            draw { map -> guidance.lastProgress?.let { map.tick(it, guiding) } }
            refresh()
        }

        override fun onTripRoutes() {
            val guidance = TripSession.guidance ?: return
            if (TripSession.tripId != tripId) return
            draw { map -> guidance.activeRoutes.firstOrNull()?.let { map.changeRoute(it, guidance.lastProgress) } }
        }
    }

    /**
     * What is thrown in answer to the navigator takes the app down with it,
     * and the trip and its voice: a picture is not worth that.
     */
    private inline fun draw(what: (CarMap) -> Unit) {
        try {
            map?.let(what)
        } catch (e: Exception) {
            Log.w(TAG, "the car's map missed a change", e)
        }
    }

    // A lost signal brings no ticks to notice it by.
    private val clock = Handler(Looper.getMainLooper())
    private val clockTick = object : Runnable {
        override fun run() {
            refresh()
            clock.postDelayed(this, CLOCK_MS)
        }
    }

    /** Brings the car in step with the shared trip. */
    private fun follow() {
        if (!following) return
        val guidance = TripSession.guidance
        val id = TripSession.tripId
        if (id != tripId) {
            letGoOfTrip()
            if (id != null && guidance != null) {
                tripId = id
                joinedAtMs = SystemClock.elapsedRealtime()
                idle?.set(false)
                map?.beginTrip(
                    guidance.activeRoutes.firstOrNull(), guidance.lastProgress, guidance.lastLocation, tripEnd,
                )
                clock.postDelayed(clockTick, CLOCK_MS)
            }
        }
        applyDestination()
        refresh()
    }

    private fun letGoOfTrip() {
        clock.removeCallbacks(clockTick)
        tripId = null
        gps = CarGps()
        speeding = CarSpeeding(speeding.settings)
        voice = CarVoice()
        map?.endTrip()
    }

    /** [state] from the trip as it is now, the speed sign and the beep. */
    private fun refresh() {
        if (!following) return
        // Each time: the driver may have only just allowed it.
        if (tripId == null) idle?.set(true)
        val now = read()
        if (now == state) return
        state = now
        onState?.invoke(now)
    }

    private fun read(): State {
        val muted = TripSession.isMuted
        val guidance = TripSession.guidance
        val request = TripSession.runningRequest
        if (guidance == null || request == null || tripId == null) {
            if (TripSession.state != TripSession.State.BUILDING) return State(muted = muted)
            return State(Phase.LOADING, destinationName = TripSession.request?.destinationName, muted = muted)
        }
        val progress = guidance.lastProgress
            ?: return State(Phase.LOADING, destinationName = request.destinationName, muted = muted)
        val nowMs = SystemClock.elapsedRealtime()
        gps.update((nowMs - (guidance.lastRawFixAtMs ?: joinedAtMs)) / 1000.0)
        val rerouting = guidance.rerouting || guidance.offRoute
        val known = !guidance.arrived && !gps.lost && !rerouting

        val limit = if (known) SpeedLimit.of(guidance.speedLimitKmph, request.metric) else null
        val speed = guidance.lastLocation?.takeIf { it.hasSpeed() }?.speed?.toDouble()
        if (speeding.update(speed, limit, voice.isTalking(nowMs), nowMs / 1000.0) && !muted) beep()
        map?.showLimit(limit, speeding.isOver)

        val leg = progress.currentLegProgress
        val step = leg?.currentStepProgress
        val legs = progress.navigationRoute.directionsRoute.legs()?.size ?: 1
        val banner = progress.bannerInstructions
        return State(
            phase = if (guidance.arrived) Phase.ARRIVED else Phase.DRIVING,
            destinationName = request.destinationName,
            viaName = CarTurns.via(request, legs - 1 - (leg?.legIndex ?: 0)),
            turn = if (known) CarTurns.next(banner, leg?.upcomingStep) else null,
            metersToTurn = if (known) step?.distanceRemaining?.toDouble() else null,
            secondsToTurn = if (known) step?.durationRemaining else null,
            then = if (known) CarTurns.then(banner) else null,
            lanes = if (known) CarTurns.lanes(banner) else emptyList(),
            metersLeft = if (known) progress.distanceRemaining.toDouble() else null,
            secondsLeft = if (known) progress.durationRemaining else null,
            rerouting = rerouting,
            gpsLost = gps.lost,
            muted = muted,
        )
    }

    private fun beep() {
        val context = context ?: return
        (beep ?: CarSpeedSound(context).also { beep = it }).play()
    }

    private const val TAG = "CarDriving"
    private const val CLOCK_MS = 2000L

    /** Nearer than this the host's stop is the end of the trip. */
    private const val SAME_PLACE_M = 60.0
}
