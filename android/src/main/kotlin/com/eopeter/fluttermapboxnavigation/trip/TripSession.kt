package com.eopeter.fluttermapboxnavigation.trip

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.eopeter.fluttermapboxnavigation.SteadyLocationEngine
import com.eopeter.fluttermapboxnavigation.TurnByTurn
import com.eopeter.fluttermapboxnavigation.models.MapBoxEvents
import com.eopeter.fluttermapboxnavigation.utilities.PluginUtilities
import com.mapbox.android.core.location.LocationEngineProvider
import com.mapbox.api.directions.v5.models.RouteOptions
import com.mapbox.navigation.base.ExperimentalPreviewMapboxNavigationAPI
import com.mapbox.navigation.base.options.NavigationOptions
import com.mapbox.navigation.base.route.NavigationRoute
import com.mapbox.navigation.base.route.NavigationRouterCallback
import com.mapbox.navigation.base.route.RouterFailure
import com.mapbox.navigation.base.route.RouterOrigin
import com.mapbox.navigation.core.MapboxNavigation
import com.mapbox.navigation.core.lifecycle.MapboxNavigationApp
import com.mapbox.navigation.core.lifecycle.MapboxNavigationObserver
import com.mapbox.navigation.core.trip.session.TripSessionState
import com.mapbox.navigation.ui.app.internal.SharedApp
import com.mapbox.navigation.ui.app.internal.audioguidance.AudioAction
import com.mapbox.navigation.ui.voice.api.MapboxAudioGuidance
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArraySet

/** Why a shared trip did not start. */
data class TripError(
    /**
     * "invalid_request", "location_not_allowed", "route_failed",
     * "superseded" (another trip was asked for) or "cancelled".
     */
    val code: String,
    val message: String,
)

/**
 * The one turn-by-turn trip the phone and the car can both show.
 *
 * It belongs to the process, not to a page: it starts, runs and ends with
 * no activity, no map and the phone locked. The phone's page and the car
 * attach to it and leave it as they please.
 *
 * There is never a second trip beside it: the SDK has one navigator. A
 * trip a page starts for itself, the way pages always have, is still that
 * page's and ends with it; this only keeps note of it, so that whichever
 * starts later ends the one before.
 *
 * Main thread only.
 */
object TripSession {
    enum class State(val word: String) {
        IDLE("idle"), BUILDING("building"), ACTIVE("active"), ENDED("ended"), FAILED("failed")
    }

    /** For the car: what a page hears by its own observers. */
    internal interface Listener {
        /** The state, the trip or its destination changed. */
        fun onTripChanged() {}

        /** Where the navigator has the driver. */
        fun onTripMoved() {}

        /** The trip moved on, or something is newly known about it. */
        fun onTripTick() {}

        /** The route in use, or the ways beside it. */
        fun onTripRoutes() {}
    }

    internal class PageAttachment(val request: TripRequest, val guidance: TripGuidance)

    private class Pending(
        val request: TripRequest,
        val done: (TripError?) -> Unit,
        /** The navigator's session ran before this start needed it. */
        val sessionRan: Boolean,
        var routeRequest: Long? = null,
    )

    /**
     * [State.BUILDING] also while a running trip is about to be replaced;
     * see [isGuiding].
     */
    val state: State
        get() = when {
            pending != null -> State.BUILDING
            trip != null -> State.ACTIVE
            else -> outcome
        }

    /** A shared trip is running, whether or not its successor is being built. */
    val isGuiding: Boolean get() = trip != null

    /** New for every trip. */
    val tripId: String? get() = trip?.id

    /** What was last asked for. Outlives the trip. */
    var request: TripRequest? = null
        private set

    /** Set while [state] is [State.FAILED]. */
    var failure: TripError? = null
        private set

    val isShownOnPhone: Boolean get() = page != null

    /**
     * The last say on the navigation notification before it is shown, for
     * example to extend it for a car. Set before a trip starts.
     */
    var onNotification: ((NotificationCompat.Builder) -> Unit)? = null

    internal val guidance: TripGuidance? get() = trip?.guidance

    /** The navigator is the shared trip's, running or being built. */
    internal val holdsNavigator: Boolean get() = owner != null

    /** How many times it has been. */
    internal var holds = 0
        private set

    /** What the driver last chose; null before they have. */
    internal var muted: Boolean? = null
        private set

    /** What the trip now running asked for, whatever is being built. */
    internal val runningRequest: TripRequest? get() = trip?.request

    /** See [simulate]. */
    internal var simulatesAll = false
    /** As it is now, whoever chose it. */
    internal val isMuted: Boolean get() = muted ?: SharedApp.store.state.value.audio.isMuted

    private var trip: SharedTrip? = null
    private var pending: Pending? = null
    private var outcome = State.IDLE
    private var owner: TripLifecycleOwner? = null
    private var watching = false

    /** The page showing the shared trip. */
    private var page: TurnByTurn? = null

    /** The page to put on the next trip, while the last one goes. */
    private var pageMovingOver: TurnByTurn? = null

    /** A page with a trip of its own. Weak: the page decides how long it lives. */
    private var ownTripPage: WeakReference<TurnByTurn>? = null

    private val channels = LinkedHashSet<TripChannel>()
    private val listeners = CopyOnWriteArraySet<Listener>()

    // Start and end.

    /**
     * Builds a route and starts guiding along it. A trip already running
     * carries on until the new route is there, and stays if none comes.
     * [done] gets null once guidance runs.
     */
    fun start(context: Context, request: TripRequest, done: (TripError?) -> Unit = {}) {
        @Suppress("NAME_SHADOWING")
        val request = if (simulatesAll) request.copy(simulatesRoute = true) else request
        val app = context.applicationContext
        cancelPending("superseded", "Another trip was asked for")
        if (request.waypoints.size < 2) {
            fail(TripError("invalid_request", "A trip needs a start and a destination"), done)
            return
        }
        // With no page there is nobody to put the question to, and a trip
        // with no positions would sit at its first instruction for ever.
        if (!request.simulatesRoute && !locationAllowed(app)) {
            fail(TripError("location_not_allowed", "The app may not use the phone's location"), done)
            return
        }

        val ran = MapboxNavigationApp.current()?.getTripSessionState() == TripSessionState.STARTED
        val navigation = try {
            holdNavigator(app)
        } catch (e: Exception) {
            Log.w(TAG, "no navigator: $e")
            null
        }
        if (navigation == null) {
            fail(TripError("route_failed", "The navigator could not be set up"), done)
            return
        }
        val starting = Pending(request, done, ran)
        pending = starting
        this.request = request
        failure = null
        changed()

        starting.routeRequest = navigation.requestRoutes(
            request.routeOptions(app),
            object : NavigationRouterCallback {
                override fun onRoutesReady(routes: List<NavigationRoute>, routerOrigin: RouterOrigin) {
                    if (pending !== starting) return
                    if (routes.isEmpty()) routeFailed("No route found") else begin(starting, routes)
                }

                override fun onFailure(reasons: List<RouterFailure>, routeOptions: RouteOptions) {
                    if (pending === starting) routeFailed(reasons.firstOrNull()?.message ?: "No route found")
                }

                override fun onCanceled(routeOptions: RouteOptions, routerOrigin: RouterOrigin) {
                    if (pending === starting) routeFailed("The route was called off")
                }

                private fun routeFailed(why: String) {
                    pending = null
                    letGoUnlessGuiding(keepSession = starting.sessionRan)
                    fail(TripError("route_failed", why), starting.done)
                }
            },
        )
    }

    /**
     * Ends the trip, or calls off the one being built. The phone's page,
     * if it shows the trip, tells its host `navigation_finished`.
     */
    fun end() {
        val sessionRan = pending?.sessionRan ?: false
        val wasPending = pending != null
        cancelPending("cancelled", "The trip was ended before it began")
        if (trip == null) {
            if (wasPending) {
                letGoUnlessGuiding(keepSession = sessionRan)
                tellPageMovingOverItEnded()
                outcome = State.ENDED
                changed()
            }
            return
        }
        stopTrip { it.sharedTripEnded() }
        outcome = State.ENDED
        letGoUnlessGuiding(keepSession = false)
        changed()
    }

    private fun begin(start: Pending, routes: List<NavigationRoute>) {
        // The page stays on screen and moves over to the new trip.
        page?.let { pageMovingOver = it }
        ownTripPage?.get()?.tripTakenOver()
        ownTripPage = null
        stopTrip { it.leaveTrip() }
        val navigation = MapboxNavigationApp.current()
        // Any of those may have called this start off.
        if (pending !== start) return
        pending = null
        if (navigation == null) {
            fail(TripError("route_failed", "The navigator is gone"), start.done)
            return
        }
        // A page's own trip stops the session as it goes.
        startSession(navigation)
        val next = SharedTrip(start.request, routes, navigation)
        trip = next
        applyMuted()
        next.start { problem ->
            if (trip !== next) {
                start.done(TripError("cancelled", "The trip was ended before it began"))
            } else if (problem != null) {
                stopTrip { it.sharedTripEnded() }
                letGoUnlessGuiding(keepSession = false)
                fail(TripError("route_failed", problem), start.done)
            } else {
                val shownOn = pageMovingOver
                pageMovingOver = null
                shownOn?.joinTrip()
                changed()
                start.done(null)
            }
        }
    }

    private fun stopTrip(tell: (TurnByTurn) -> Unit) {
        val last = trip ?: return
        // Cleared first: the page may call back in here.
        trip = null
        last.stop()
        val shownOn = page
        page = null
        shownOn?.let(tell)
    }

    private fun cancelPending(code: String, message: String) {
        val last = pending ?: return
        pending = null
        last.routeRequest?.let { MapboxNavigationApp.current()?.cancelRouteRequest(it) }
        // The trip it was to replace is the one that is asked for again.
        trip?.let { request = it.request }
        last.done(TripError(code, message))
    }

    private fun fail(error: TripError, done: (TripError?) -> Unit) {
        val running = trip
        if (running != null) {
            request = running.request
        } else {
            tellPageMovingOverItEnded()
            outcome = State.FAILED
            failure = error
        }
        changed()
        done(error)
    }

    private fun locationAllowed(context: Context) =
        listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    // The navigator. It lives as long as something with a lifecycle is
    // attached to it, which until now was always an activity.

    private fun holdNavigator(context: Context): MapboxNavigation? {
        watchNavigator()
        SharedApp.setup()
        MapboxAudioGuidance.getRegisteredInstance()
        val steady = MapboxNavigationApp.current()?.navigationOptions?.locationEngine is SteadyLocationEngine
        if (!MapboxNavigationApp.isSetup() || (!steady && owner == null)) {
            MapboxNavigationApp.setup(
                NavigationOptions.Builder(context)
                    .accessToken(PluginUtilities.getResourceFromContext(context, "mapbox_access_token"))
                    .locationEngine(SteadyLocationEngine(LocationEngineProvider.getBestLocationEngine(context)))
                    .build()
            )
        }
        if (owner == null) {
            val made = TripLifecycleOwner()
            owner = made
            holds += 1
            MapboxNavigationApp.attach(made)
            made.resume()
        }
        val navigation = MapboxNavigationApp.current() ?: return null
        startSession(navigation)
        return navigation
    }

    private fun letGoUnlessGuiding(keepSession: Boolean) {
        if (trip != null || pending != null) return
        val held = owner ?: return
        owner = null
        if (!keepSession) MapboxNavigationApp.current()?.stopTripSession()
        held.destroy()
        MapboxNavigationApp.detach(held)
    }

    /**
     * Hears of the navigator before the SDK's own trip starter, which
     * would start the session with a foreground service whether or not the
     * system allows one now, and take the app down when it does not.
     */
    internal fun watchNavigator() {
        if (watching) return
        watching = true
        MapboxNavigationApp.registerObserver(object : MapboxNavigationObserver {
            override fun onAttached(mapboxNavigation: MapboxNavigation) {
                if (holdsNavigator) startSession(mapboxNavigation)
            }

            override fun onDetached(mapboxNavigation: MapboxNavigation) {
                // Somebody else set the navigator up afresh.
                if (trip?.navigation === mapboxNavigation || pending != null) end()
            }
        })
    }

    @OptIn(ExperimentalPreviewMapboxNavigationAPI::class)
    @SuppressLint("MissingPermission")
    private fun startSession(navigation: MapboxNavigation) {
        val context = navigation.navigationOptions.applicationContext
        if (navigation.getTripSessionState() == TripSessionState.STARTED || !locationAllowed(context)) return
        extendNotification(navigation)
        navigation.startTripSession(mayRunInForeground(context))
    }

    @OptIn(ExperimentalPreviewMapboxNavigationAPI::class)
    internal fun startReplaySession(navigation: MapboxNavigation) {
        if (navigation.getTripSessionState() == TripSessionState.STARTED) return
        val context = navigation.navigationOptions.applicationContext
        extendNotification(navigation)
        navigation.startReplayTripSession(locationAllowed(context) && mayRunInForeground(context))
    }

    private fun extendNotification(navigation: MapboxNavigation) =
        navigation.setTripNotificationInterceptor { builder ->
            builder.setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            onNotification?.invoke(builder)
            builder
        }

    /**
     * Whether the system lets the SDK's foreground service start now. The
     * SDK does not ask, and the refusal is thrown where nobody can catch
     * it; so its service is started here first. Without one the trip runs
     * for as long as the system leaves the app running.
     */
    private fun mayRunInForeground(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= ANDROID_14 && !locationAllowedAlways(context)) {
            val process = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(process)
            if (process.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                Log.w(TAG, "no foreground service: location is only allowed while the app is open")
                return false
            }
        }
        val service = Intent().setComponent(ComponentName(context, SERVICE))
        return try {
            context.startService(service)
            true
        } catch (_: IllegalStateException) {
            try {
                ContextCompat.startForegroundService(context, service)
                true
            } catch (e: IllegalStateException) {
                Log.w(TAG, "no foreground service: $e")
                false
            }
        }
    }

    private fun locationAllowedAlways(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    // Showing the trip.

    internal fun attachPage(newPage: TurnByTurn): PageAttachment? {
        val running = trip ?: return null
        page?.let { if (it !== newPage) it.leaveTrip() }
        page = newPage
        changed()
        return PageAttachment(running.request, running.guidance)
    }

    internal fun pageLeft(leaving: TurnByTurn) {
        if (page !== leaving) return
        page = null
        changed()
    }

    /** Between two trips the page is on neither. */
    internal fun isMovingOver(page: TurnByTurn) = pageMovingOver === page

    internal fun stayBehind(page: TurnByTurn) {
        if (pageMovingOver === page) pageMovingOver = null
    }

    private fun tellPageMovingOverItEnded() {
        val waiting = pageMovingOver
        pageMovingOver = null
        waiting?.nextTripNeverCame()
    }

    internal fun add(listener: Listener) {
        listeners.add(listener)
    }

    internal fun remove(listener: Listener) {
        listeners.remove(listener)
    }

    // A page's own trip.

    /** Before a page starts guidance of its own. */
    internal fun pageWillStartTrip(starting: TurnByTurn) {
        stayBehind(starting)
        end()
        ownTripPage?.get()?.let { if (it !== starting) it.tripTakenOver() }
    }

    internal fun pageDidStartTrip(started: TurnByTurn) {
        ownTripPage = WeakReference(started)
    }

    internal fun pageTripFinished(finished: TurnByTurn) {
        if (ownTripPage?.get() === finished) ownTripPage = null
    }

    // The driver's choices.

    fun acceptFasterRoute(done: (Boolean) -> Unit = {}) {
        val running = trip
        if (running == null) done(false) else running.acceptFasterRoute(done)
    }

    fun declineFasterRoute() {
        val guidance = trip?.guidance ?: return
        val offer = guidance.fasterAlternative() ?: return
        guidance.declinedAlternatives.add(offer.id)
        ticked()
    }

    /** For every trip, whoever started it. */
    fun setMuted(muted: Boolean) {
        noteMuted(muted)
        applyMuted()
    }

    internal fun noteMuted(muted: Boolean) {
        this.muted = muted
        listeners.forEach { it.onTripChanged() }
    }

    /**
     * The SDK reads its own saved choice back whenever the navigator is
     * set up, which can come after the driver's.
     */
    internal fun applyMuted() {
        val wanted = muted ?: return
        if (SharedApp.store.state.value.audio.isMuted != wanted) {
            SharedApp.store.dispatch(if (wanted) AudioAction.Mute else AudioAction.Unmute)
        }
    }

    // Telling Dart, and the car.

    internal fun add(channel: TripChannel) {
        channels.add(channel)
    }

    internal fun remove(channel: TripChannel) {
        channels.remove(channel)
    }

    val status: Map<String, Any?>
        get() {
            val status = HashMap<String, Any?>()
            status["state"] = state.word
            status["guiding"] = isGuiding
            status["shownOnPhone"] = isShownOnPhone
            tripId?.let { status["tripId"] = it }
            request?.destinationId?.let { status["destinationId"] = it }
            request?.destinationName?.let { status["destinationName"] = it }
            trip?.guidance?.lastProgress?.let {
                status["distanceRemaining"] = it.distanceRemaining.toDouble()
                status["durationRemaining"] = it.durationRemaining
            }
            failure?.let {
                status["errorCode"] = it.code
                status["errorMessage"] = it.message
            }
            return status
        }

    private fun changed() {
        val json = JSONObject().put("eventType", "trip_state").put("data", JSONObject(status)).toString()
        channels.toList().forEach { it.send(json) }
        listeners.forEach { it.onTripChanged() }
    }

    /** The same events a page sends, in the same form. */
    internal fun publish(event: MapBoxEvents, data: String = "") {
        if (channels.none { it.isListening }) return
        val json = PluginUtilities.encode(event, data)
        channels.toList().forEach { it.send(json) }
    }

    internal fun moved() = listeners.forEach { it.onTripMoved() }

    internal fun routesChanged() = listeners.forEach { it.onTripRoutes() }

    /** Sends `nav_state` as it is now. */
    internal fun ticked() {
        val running = trip ?: return
        val progress = running.guidance.lastProgress
        if (progress != null && channels.any { it.isListening }) {
            try {
                val (state, _) = running.guidance.navState(progress, running.request.metric)
                publish(MapBoxEvents.NAV_STATE, state.toString())
            } catch (e: Exception) {
                // A state that fails to encode is skipped, never fatal.
                Log.w(TAG, "a state was not sent: $e")
            }
        }
        listeners.forEach { it.onTripTick() }
    }

    /**
     * From a car whose host asks for drives that run by themselves: this
     * trip, and every one after it until the car goes.
     */
    internal fun simulate() {
        simulatesAll = true
        request = request?.copy(simulatesRoute = true)
        trip?.simulate()
    }

    private const val TAG = "TripSession"
    private const val ANDROID_14 = 34
    private const val SERVICE = "com.mapbox.navigation.core.trip.service.NavigationNotificationService"
}
