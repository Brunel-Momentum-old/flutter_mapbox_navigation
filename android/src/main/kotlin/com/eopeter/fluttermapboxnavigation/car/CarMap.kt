package com.eopeter.fluttermapboxnavigation.car

import android.content.Context
import android.graphics.drawable.BitmapDrawable
import android.location.Location
import android.os.SystemClock
import android.util.Log
import com.eopeter.fluttermapboxnavigation.DriverMarker
import com.eopeter.fluttermapboxnavigation.MapArt
import com.eopeter.fluttermapboxnavigation.MapLook
import com.eopeter.fluttermapboxnavigation.RouteLook
import com.eopeter.fluttermapboxnavigation.TurnCamera
import com.eopeter.fluttermapboxnavigation.TurnRoad
import com.eopeter.fluttermapboxnavigation.car.CarStops.Companion.point
import com.mapbox.geojson.Point
import com.mapbox.maps.CameraOptions
import com.mapbox.maps.EdgeInsets
import com.mapbox.maps.MapSurface
import com.mapbox.maps.ScreenCoordinate
import com.mapbox.maps.Style
import com.mapbox.maps.extension.observable.eventdata.MapLoadingErrorEventData
import com.mapbox.maps.plugin.LocationPuck2D
import com.mapbox.maps.plugin.animation.MapAnimationOptions
import com.mapbox.maps.plugin.animation.camera
import com.mapbox.maps.plugin.delegates.listeners.OnMapLoadErrorListener
import com.mapbox.maps.plugin.delegates.listeners.OnStyleLoadedListener
import com.mapbox.maps.plugin.locationcomponent.OnIndicatorPositionChangedListener
import com.mapbox.maps.plugin.locationcomponent.location
import com.mapbox.navigation.base.route.NavigationRoute
import com.mapbox.navigation.base.trip.model.RouteProgress
import com.mapbox.navigation.ui.maps.NavigationStyles
import com.mapbox.navigation.ui.maps.camera.NavigationCamera
import com.mapbox.navigation.ui.maps.camera.data.MapboxNavigationViewportDataSource
import com.mapbox.navigation.ui.maps.location.NavigationLocationProvider
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * What is drawn on the car's map and where it looks. Made for one surface
 * and closed with it; [CarDriving] says what there is to show.
 */
internal class CarMap(private val context: Context, private val surface: MapSurface, private val width: Int, private val height: Int) {
    private enum class Camera {
        /** No trip: on the driver, north up. */
        RESTING,
        FOLLOWING,

        /** Close in on the last of the road. */
        DOOR,

        /** Where the driver has moved it. */
        MOVED,

        /** The whole route. */
        STOPS,
    }

    private val map = surface.getMapboxMap()
    private val density = context.resources.displayMetrics.density
    private val art = MapArt(context)
    private val carArt = CarArt(context)
    private val route = CarRoute(context, surface, art, carArt)
    private val doorLight = CarDoorLight(surface, art)
    private val stopPins = CarStops(surface, carArt)
    private val signs = CarMapSigns(surface, carArt, 8 * density)

    private val driver = NavigationLocationProvider()
    private val viewport = MapboxNavigationViewportDataSource(map)
    private val following = NavigationCamera(map, surface.camera, viewport)
    private val turnCamera = TurnCamera(viewport, map, { following.state }) { wake() }

    private var style: Style? = null
    private var camera: Camera? = null
    private var clear = EdgeInsets(0.0, 0.0, 0.0, 0.0)
    private var night: Boolean? = null
    private var marker = DriverMarker()

    private var driving = false
    private var place: Location? = null
    private var stop: Point? = null
    private var door = CarDoor()

    /** The driver's own zoom. The map goes on following them. */
    private var heldZoom: Double? = null
    private var moved = false
    private var stops: List<CarDriving.Stop>? = null
    private var stopsLine: List<Point> = emptyList()

    /** The number on the stop's door. */
    var doorNumber: String? = null

    private var fps = 0
    private var stillFixes = 0
    private var awakeUntilMs = 0L

    private val clearHeight get() = max(1.0, height - clear.top - clear.bottom)
    private val clearWidth get() = max(1.0, width - clear.left - clear.right)

    private val styleLoaded = OnStyleLoadedListener { map.getStyle(::onStyle) }

    private val markerMoved = OnIndicatorPositionChangedListener { if (driving) route.travelled(it) }

    /** The model would not load: the pin, never no marker. */
    private val modelFailed = object : OnMapLoadErrorListener {
        override fun onMapLoadError(eventData: MapLoadingErrorEventData) {
            val message = eventData.message
            val aboutModel = eventData.sourceId == RouteLook.MODEL_PUCK_SOURCE ||
                message.contains("gltf", ignoreCase = true) || message.contains("model", ignoreCase = true)
            if (!marker.showsTruck || !aboutModel) return
            Log.w("CarMap", "truck marker failed to load ($message); using the pin")
            setMarker(marker.copy(truck = false))
        }
    }

    init {
        // Heading up, with the driver's marker in one place, as on the phone.
        viewport.options.followingFrameOptions.apply {
            bearingSmoothing.enabled = false
            pitchNearManeuvers.enabled = false
            maximizeViewableGeometryWhenPitchZero = false
        }
        surface.location.setLocationProvider(driver)
        surface.location.addOnIndicatorPositionChangedListener(markerMoved)
        applyMarker()
        map.addOnStyleLoadedListener(styleLoaded)
        map.addOnMapLoadErrorListener(modelFailed)
        setFps(MapLook.MOVING_FPS)
        placeAll()
    }

    fun close() {
        map.removeOnStyleLoadedListener(styleLoaded)
        map.removeOnMapLoadErrorListener(modelFailed)
        surface.location.removeOnIndicatorPositionChangedListener(markerMoved)
        following.requestNavigationCameraToIdle()
        doorLight.close()
        route.close()
        style = null
    }

    // Look.

    fun setNight(night: Boolean) {
        if (night == this.night) return
        this.night = night
        style = null
        route.styleGone()
        signs.setNight(night)
        wake()
        map.loadStyleUri(if (night) NavigationStyles.NAVIGATION_NIGHT_STYLE else NavigationStyles.NAVIGATION_DAY_STYLE)
    }

    private fun onStyle(style: Style) {
        this.style = style
        wake()
        doorLight.styleChanged()
        route.onStyle(style, night == true)
        drawStops()
    }

    fun setMarker(next: DriverMarker) {
        if (next == marker) return
        marker = next
        wake()
        applyMarker()
    }

    private fun applyMarker() {
        val puck = marker.puck3D() ?: LocationPuck2D(bearingImage = BitmapDrawable(context.resources, art.puck()))
        surface.location.updateSettings {
            enabled = true
            locationPuck = puck
        }
    }

    /** What the car's own panels leave free. */
    fun keepClear(clear: EdgeInsets) {
        if (clear == this.clear) return
        this.clear = clear
        placeAll()
        wake()
        look(again = true)
    }

    private fun placeAll() {
        signs.place(clear, width)
        // The driver low on the screen, with room under them for the
        // map maker's name.
        viewport.followingPadding = EdgeInsets(
            clear.top + 12 * density, clear.left, clear.bottom + clearHeight * BELOW_DRIVER, clear.right,
        )
        viewport.evaluate()
    }

    fun showLimit(limit: SpeedLimit?, over: Boolean) = signs.show(limit.takeIf { driving && stops == null }, over)

    // The driver.

    /** The driver's place while no trip says so. */
    fun rest(at: Location) {
        if (driving) return
        val first = place == null
        place = at
        driver.changePosition(at)
        viewport.onLocationChanged(at)
        viewport.evaluate()
        if (camera == Camera.RESTING) restCamera(if (first) 0 else 1000)
        pace(moving = false)
    }

    fun move(to: Location, keyPoints: List<Location>) {
        val last = place
        val still = last != null && to.distanceTo(last) < STILL_M
        place = to
        driver.changePosition(to, keyPoints)
        viewport.onLocationChanged(to)
        viewport.evaluate()
        stillFixes = if (still) stillFixes + 1 else 0
        pace(moving = stillFixes < STILL_FIXES_BEFORE_REST)
    }

    // A trip.

    fun beginTrip(route: NavigationRoute?, progress: RouteProgress?, at: Location?, stop: Point?) {
        driving = true
        this.stop = stop
        door = CarDoor()
        heldZoom = null
        moved = false
        turnCamera.drop()
        route?.let(viewport::onRouteChanged)
        progress?.let(viewport::onRouteProgressChanged)
        (at ?: place)?.let { move(it, emptyList()) }
        this.route.set(route, stop, progress)
        look(again = true)
    }

    fun changeRoute(route: NavigationRoute, progress: RouteProgress?) {
        if (!driving) return
        viewport.onRouteChanged(route)
        viewport.evaluate()
        this.route.set(route, stop, progress?.takeIf { it.navigationRoute.id == route.id })
        wake()
    }

    /** [guiding]: on the route, with a position to trust. */
    fun tick(progress: RouteProgress, guiding: Boolean) {
        if (!driving) return
        viewport.onRouteProgressChanged(progress)
        viewport.evaluate()
        route.tick(progress)
        val legs = progress.navigationRoute.directionsRoute.legs()?.size ?: 1
        door.update(progress.distanceRemaining.toDouble(), (progress.currentLegProgress?.legIndex ?: 0) == legs - 1)
        look()
        if (heldZoom == null) {
            turnCamera.frame(
                TurnRoad.of(progress, guiding), place, hidden = camera == Camera.DOOR,
                aheadDp = clearHeight * (1 - BELOW_DRIVER) / density - 12, halfWidthDp = clearWidth / density / 2,
            )
        }
        if (camera == Camera.DOOR) showDoor()
    }

    fun endTrip() {
        if (!driving) return
        driving = false
        stop = null
        door = CarDoor()
        heldZoom = null
        moved = false
        turnCamera.drop()
        viewport.clearRouteData()
        viewport.evaluate()
        route.set(null, null, null)
        signs.show(null, over = false)
        look()
    }

    // The whole route.

    /** Null takes it off again. A trip goes on behind it. */
    fun showStops(stops: List<CarDriving.Stop>?, line: List<Point>) {
        if (stops == this.stops && line == stopsLine) return
        val refit = stops?.map { it.number } != this.stops?.map { it.number }
        if (stops == null || this.stops == null) moved = false
        this.stops = stops
        stopsLine = line
        route.plain = stops != null
        if (stops != null) signs.show(null, over = false)
        drawStops()
        wake()
        look(again = refit)
    }

    private fun drawStops() {
        if (style == null) return
        val stops = stops
        if (stops == null) stopPins.clear() else stopPins.draw(stops, stopsLine)
    }

    private fun fitStops() {
        val stops = stops ?: return
        val open = stops.filter { it.state != CarStops.DONE }.ifEmpty { stops }.map { it.point }
        val points = open + listOfNotNull(place?.let { Point.fromLngLat(it.longitude, it.latitude) })
        if (points.isEmpty()) return
        val edge = 24 * density
        val padding = EdgeInsets(clear.top + edge, clear.left + edge, clear.bottom + edge, clear.right + edge)
        val fitted = map.cameraForCoordinates(points, padding, 0.0, 0.0)
        ease(fitted.toBuilder().zoom(min(fitted.zoom ?: STOPS_CLOSEST, STOPS_CLOSEST)).build(), 600)
    }

    // The camera.

    /** Puts the camera where it belongs; [again] also when it is there. */
    private fun look(again: Boolean = false) {
        val next = when {
            stops != null -> Camera.STOPS
            moved -> Camera.MOVED
            !driving -> Camera.RESTING
            door.isOn && heldZoom == null && place != null && stop != null -> Camera.DOOR
            else -> Camera.FOLLOWING
        }
        if (next == camera && !again) return
        val last = camera
        camera = next
        if (last == Camera.DOOR && next != Camera.DOOR) doorLight.clear()
        if (next == Camera.FOLLOWING) {
            following.requestNavigationCameraToFollowing({ maxDuration(1500) }, { maxDuration(1000) })
            return
        }
        following.requestNavigationCameraToIdle()
        when (next) {
            Camera.RESTING -> restCamera(1000)
            // The driver's own look at it stays.
            Camera.STOPS -> if (!moved) fitStops()
            Camera.DOOR -> showDoor()
            else -> Unit
        }
    }

    private fun ease(options: CameraOptions, ms: Long) {
        surface.camera.easeTo(options, MapAnimationOptions.mapAnimationOptions { duration(ms) })
    }

    private fun restCamera(ms: Long) {
        val at = place ?: return
        ease(
            CameraOptions.Builder().center(Point.fromLngLat(at.longitude, at.latitude))
                .padding(clear).zoom(RESTING_ZOOM).bearing(0.0).pitch(0.0).build(),
            ms,
        )
    }

    /** The driver low on the screen and the stop above them, its house in green. */
    private fun showDoor() {
        val at = place ?: return
        val stop = stop ?: return
        val metres = FloatArray(1)
        Location.distanceBetween(at.latitude, at.longitude, stop.latitude(), stop.longitude(), metres)
        // Less the number over the house, and the edge of the map.
        val ahead = clearHeight * 0.8 / density - 48
        ease(
            CameraOptions.Builder().center(Point.fromLngLat(at.longitude, at.latitude))
                .padding(EdgeInsets(clear.top + clearHeight * 0.6, clear.left, clear.bottom, clear.right))
                .zoom(CarDoor.zoom(metres[0].toDouble(), ahead, at.latitude))
                .pitch(20.0)
                .apply { if (at.hasBearing()) bearing(at.bearing.toDouble()) }
                .build(),
            1000,
        )
        style?.let { doorLight.show(it, night == true, stop, doorNumber) }
    }

    /** By as much as the driver's finger has gone since: left and up are more than zero. */
    fun pan(dx: Float, dy: Float) {
        wake()
        if (!moved) {
            moved = true
            look()
        }
        surface.camera.moveBy(ScreenCoordinate(-dx.toDouble(), -dy.toDouble()), null)
    }

    fun zoom(x: Float, y: Float, factor: Float) {
        if (factor <= 0 || !factor.isFinite()) return
        wake()
        val steps = ln(factor.toDouble()) / ln(2.0)
        val now = map.cameraState.zoom
        if (driving && stops == null && !moved) {
            // The driver's zoom, not the turn's or the door's.
            if (heldZoom == null) turnCamera.drop()
            val zoom = ((heldZoom ?: now) + steps).coerceIn(FARTHEST, CLOSEST)
            heldZoom = zoom
            viewport.followingZoomPropertyOverride(zoom)
            viewport.evaluate()
            look()
            return
        }
        if (!moved) {
            moved = true
            look()
        }
        val options = CameraOptions.Builder().anchor(ScreenCoordinate(x.toDouble(), y.toDouble()))
            .zoom((now + steps).coerceIn(STOPS_FARTHEST, CLOSEST)).build()
        // A button's whole step is eased to; fingers are followed.
        if (abs(steps) >= 0.5) ease(options, 300) else map.setCamera(options)
    }

    /** Where it goes by itself again. */
    fun recenter() {
        wake()
        moved = false
        if (heldZoom != null) {
            heldZoom = null
            viewport.followingZoomPropertyOverride(null)
            viewport.evaluate()
        }
        look(again = true)
    }

    // How often it draws: as on the phone, less when nothing moves.

    private fun wake() {
        awakeUntilMs = SystemClock.elapsedRealtime() + AWAKE_FOR_MS
        setFps(MapLook.MOVING_FPS)
    }

    private fun pace(moving: Boolean) {
        val awake = SystemClock.elapsedRealtime() < awakeUntilMs
        setFps(if (moving || awake) MapLook.MOVING_FPS else RESTING_FPS)
    }

    private fun setFps(fps: Int) {
        if (fps == this.fps) return
        this.fps = fps
        surface.setMaximumFps(fps)
    }

    private companion object {
        /** The share of the clear map under the driver's marker. */
        const val BELOW_DRIVER = 0.2
        const val RESTING_ZOOM = 14.5
        const val STOPS_CLOSEST = 15.5
        const val STOPS_FARTHEST = 8.0
        const val FARTHEST = 11.0
        const val CLOSEST = 18.0
        const val RESTING_FPS = 10
        const val AWAKE_FOR_MS = 3000L
        const val STILL_M = 0.5f
        const val STILL_FIXES_BEFORE_REST = 3
    }
}
