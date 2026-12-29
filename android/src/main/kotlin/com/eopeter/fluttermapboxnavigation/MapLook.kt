package com.eopeter.fluttermapboxnavigation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.location.Location
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.TRAFFIC_HEAVY
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.GREEN
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.BUILDING_FILL
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.LEFT_ROUTE
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.TIP
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.TIP_GREEN
import com.mapbox.android.gestures.MoveGestureDetector
import com.mapbox.android.gestures.RotateGestureDetector
import com.mapbox.android.gestures.ShoveGestureDetector
import com.mapbox.android.gestures.StandardScaleGestureDetector
import com.mapbox.geojson.Feature
import com.mapbox.geojson.FeatureCollection
import com.mapbox.geojson.LineString
import com.mapbox.geojson.Point
import com.mapbox.maps.CameraOptions
import com.mapbox.maps.EdgeInsets
import com.mapbox.bindgen.Value
import com.mapbox.maps.MapView
import com.mapbox.maps.Style
import com.mapbox.maps.plugin.delegates.listeners.OnStyleLoadedListener
import com.mapbox.maps.plugin.delegates.listeners.OnMapLoadErrorListener
import com.mapbox.maps.extension.observable.eventdata.MapLoadingErrorEventData
import com.mapbox.maps.extension.style.expressions.dsl.generated.get
import com.mapbox.maps.extension.style.expressions.dsl.generated.interpolate
import com.mapbox.maps.extension.style.layers.addLayer
import com.mapbox.maps.extension.style.layers.addLayerBelow
import com.mapbox.maps.extension.style.layers.generated.lineLayer
import com.mapbox.maps.extension.style.layers.properties.generated.LineCap
import com.mapbox.maps.extension.style.sources.addSource
import com.mapbox.maps.extension.style.sources.generated.GeoJsonSource
import com.mapbox.maps.extension.style.sources.generated.geoJsonSource
import com.mapbox.maps.extension.style.sources.getSourceAs
import com.mapbox.maps.extension.style.layers.generated.symbolLayer
import com.mapbox.maps.plugin.LocationPuck2D
import com.mapbox.maps.plugin.animation.MapAnimationOptions
import com.mapbox.maps.plugin.animation.camera
import com.mapbox.maps.plugin.annotation.AnnotationConfig
import com.mapbox.maps.plugin.annotation.annotations
import com.mapbox.maps.plugin.attribution.attribution
import com.mapbox.maps.plugin.gestures.OnFlingListener
import com.mapbox.maps.plugin.gestures.OnMoveListener
import com.mapbox.maps.plugin.gestures.OnRotateListener
import com.mapbox.maps.plugin.gestures.OnScaleListener
import com.mapbox.maps.plugin.gestures.OnShoveListener
import com.mapbox.maps.plugin.gestures.gestures
import com.mapbox.maps.plugin.logo.logo
import com.mapbox.maps.plugin.annotation.generated.PointAnnotationManager
import com.mapbox.maps.plugin.annotation.generated.PointAnnotationOptions
import com.mapbox.maps.plugin.annotation.generated.PolygonAnnotationManager
import com.mapbox.maps.plugin.annotation.generated.PolygonAnnotationOptions
import com.mapbox.maps.plugin.annotation.generated.createPointAnnotationManager
import com.mapbox.maps.plugin.annotation.generated.createPolygonAnnotationManager
import com.mapbox.maps.extension.style.layers.properties.generated.IconAnchor
import com.mapbox.maps.extension.style.layers.properties.generated.IconRotationAlignment
import com.mapbox.navigation.dropin.NavigationView
import com.mapbox.navigation.ui.maps.camera.NavigationCamera
import com.mapbox.navigation.ui.maps.camera.data.MapboxNavigationViewportDataSource
import com.mapbox.navigation.ui.maps.camera.lifecycle.NavigationBasicGesturesHandler
import com.mapbox.navigation.ui.maps.camera.state.NavigationCameraState
import com.mapbox.navigation.ui.maps.building.api.MapboxBuildingsApi
import com.mapbox.navigation.ui.maps.building.model.MapboxBuildingHighlightOptions
import com.mapbox.navigation.ui.maps.building.view.MapboxBuildingView
import com.mapbox.navigation.ui.maps.puck.LocationPuckOptions
import com.mapbox.navigation.ui.maps.route.line.model.RouteLineResources
import com.mapbox.turf.TurfConstants
import com.mapbox.turf.TurfMeasurement
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * The host app's look for the embedded map — route line, puck, numbered
 * stop pins in overview — and the door view: a close, low camera pushed
 * toward the stop's side of the street with the destination marked.
 */
class MapLook(private val context: Context, private val navigationView: NavigationView) {

    companion object {

        /**
         * Frames a second while the driver is moving, or something on
         * the map is changing. Left alone the map draws at the display's
         * rate, 90 or 120 a second on most phones, for the whole trip.
         * Guidance does not need it and the battery pays for it. This is
         * what Mapbox's own navigation on iOS draws at on battery.
         */
        const val MOVING_FPS = 30

        /**
         * Stopped, with nothing on the map changing. The picture is the
         * same at any rate, so this only sets how soon a change shows.
         */
        private const val RESTING_FPS = 10

        /**
         * Fixes without movement before the map rests. A van at a stop
         * sign is moving again before this.
         */
        private const val STILL_FIXES_BEFORE_REST = 3

        /** Less than this many metres between two fixes is not movement. */
        private const val STILL_M = 0.5f

        /**
         * How long the map keeps the moving rate after something changed
         * on it with the driver stopped: the sheet moved, the door view
         * came up, the driver touched it.
         */
        private const val AWAKE_FOR_MS = 3000L

        private const val LEFT_ROUTE_ID = "host-left-route"
        private const val TRAFFIC_LIGHT_ID = "host-traffic-lights"
        private const val FASTER_ROUTE_ID = "host-faster-route"
        private const val FASTER_ROUTE_CASING_ID = "host-faster-route-casing"

        // Every layer the SDK draws a route with starts with this.
        private const val ROUTE_LAYER_PREFIX = "mapbox-layerGroup-"

        /** Clear of the host's Sound and Route buttons on the right. */
        private const val ORNAMENT_RIGHT_DP = 96f

    }

    private val density = context.resources.displayMetrics.density
    private val art = MapArt(context)
    private var mapView: MapView? = null
    private var pinManager: PointAnnotationManager? = null
    private var doorPointManager: PointAnnotationManager? = null
    private var doorPolygonManager: PolygonAnnotationManager? = null
    private val buildingView = MapboxBuildingView()
    private var buildingsApi: MapboxBuildingsApi? = null
    private val highlightOptions = MapboxBuildingHighlightOptions.Builder()
        .fillExtrusionColor(BUILDING_FILL)
        .fillExtrusionOpacity(0.9)
        .build()

    private var pins: List<Map<*, *>> = emptyList()
    private var overview = false

    private var doorEnabled = false
    private var doorSide: String? = null
    private var doorPoint: Point? = null
    private var doorLabel: String? = null
    private var footprintFound = false
    private var highlightAttempts = 0

    /** Padding the host UI covers, in pixels. */
    var hostPadding: EdgeInsets? = null
        set(value) {
            // The camera moves to suit: the host's sheet going up or
            // down, as often as not with the driver stopped.
            if (value != field) wakeMap()
            field = value
            placeOrnaments()
        }

    /** Dark map in use: labels this class adds switch to light on dark. */
    var night = false
        set(value) {
            if (value == field) return
            wakeMap()
            field = value
            // The route line takes the colours of the map it lies on,
            // and the house numbers their ink.
            if (routeLineResources != null) {
                routeLineResources = RouteLook.resources(night)
                navigationView.customizeViewOptions { routeLineOptions = RouteLook.options(context, routeLineResources, routeLineAnchor) }
            }
            mapView?.getMapboxMap()?.getStyle { applyFasterRoute(it) }
        }

    /**
     * What the following camera keeps clear, in pixels: the host's
     * padding and the room Drop-In's camera is given on top of it. The
     * driver's marker sits at the bottom edge of it.
     */
    var cameraPadding: EdgeInsets? = null

    private var routeLineAnchor = "road-label-simple"
    private val styleLoaded = OnStyleLoadedListener {
        mapView?.getMapboxMap()?.getStyle { onStyle(it) }
    }

    val isDoorView: Boolean get() = doorEnabled

    /** Where the host says the stop is, while the door view is on. */
    val doorTarget: Point? get() = doorPoint

    /** Route line colours and the puck. Call before guidance starts. */
    fun applyStyle() {
        routeLineResources = RouteLook.resources(night)
        navigationView.customizeViewOptions {
            routeLineOptions = RouteLook.options(context, routeLineResources, routeLineAnchor)
            enableBuildingHighlightOnArrival = false
        }
        applyMarker()
        navigationView.customizeViewStyles {
            // The stop is marked with the host's own numbered pin, so
            // Drop-In's stock marker is swapped for nothing.
            destinationMarkerAnnotationOptions = PointAnnotationOptions()
                .withIconImage(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
        }
    }

    // ---- the driver's marker: pin or truck (TruckPuck.kt) --------------

    private var marker = DriverMarker()

    /** The host chose a marker: applied to the map now and kept for later. */
    fun setMarker(next: DriverMarker) {
        if (next == marker) return
        marker = next
        wakeMap()
        applyMarker()
    }

    private fun pinPuck() = LocationPuck2D(
        bearingImage = BitmapDrawable(context.resources, art.puck())
    )

    /**
     * Hands Drop-In the marker. Whatever goes wrong with the truck, the
     * driver gets the pin: never an exception out of here, never no marker.
     */
    private fun applyMarker() {
        val puck = marker.puck3D() ?: pinPuck()
        try {
            navigationView.customizeViewStyles {
                locationPuckOptions = LocationPuckOptions.Builder(context)
                    .defaultPuck(puck)
                    .build()
            }
        } catch (t: Throwable) {
            Log.w("MapLook", "marker could not be set; using the pin", t)
            if (puck is LocationPuck2D) return
            marker = marker.copy(truck = false)
            try {
                navigationView.customizeViewStyles {
                    locationPuckOptions = LocationPuckOptions.Builder(context)
                        .defaultPuck(pinPuck())
                        .build()
                }
            } catch (t2: Throwable) {
                Log.w("MapLook", "pin could not be set either", t2)
            }
        }
    }

    /** The model would not load: the pin, never no marker. */
    private val modelLoadError = object : OnMapLoadErrorListener {
        override fun onMapLoadError(eventData: MapLoadingErrorEventData) {
            if (!marker.showsTruck) return
            val message = eventData.message
            val aboutModel = eventData.sourceId == RouteLook.MODEL_PUCK_SOURCE ||
                message.contains("gltf", ignoreCase = true) ||
                message.contains("model", ignoreCase = true)
            if (!aboutModel) return
            Log.w("MapLook", "truck marker failed to load ($message); using the pin")
            marker = marker.copy(truck = false)
            applyMarker()
        }
    }

    private var routeLineResources: RouteLineResources? = null

    /** Runs for the style in place and for every style loaded after it. */
    private fun onStyle(style: Style) {
        // Day to night or back. The new style can arrive well after it
        // was asked for, so it is this that wakes the map for it.
        wakeMap()
        val anchor = RouteLook.anchor(style)
        if (anchor != null && anchor != routeLineAnchor) {
            routeLineAnchor = anchor
            navigationView.customizeViewOptions { routeLineOptions = RouteLook.options(context, routeLineResources, routeLineAnchor) }
        }
        // A new style drops the layers this class added.
        houseNumbers.forget()
        if (doorEnabled) addHouseNumbers()
        if (routeLook != "normal") applyRouteLook(style)
        applyTrafficLights(style)
        applyFasterRoute(style)
    }

    fun onMapAttached(view: MapView) {
        mapView?.getMapboxMap()?.removeOnMapLoadErrorListener(modelLoadError)
        view.getMapboxMap().addOnMapLoadErrorListener(modelLoadError)
        mapView = view
        buildingsApi = MapboxBuildingsApi(view.getMapboxMap())
        pinManager = null
        doorPointManager = null
        doorPolygonManager = null
        tagManager = null
        shownTurnTag = ""
        shownTrafficTag = ""
        shownFasterTips = ""
        shownAlternativeTips = ""
        destinationPinManager = null
        shownDestinationPin = ""
        // A new map has a camera of its own, to be found and tuned again.
        followCameraTuned = false
        followCamera = null
        turnCamera = null
        houseNumbers.forget()
        watchTouches(view)
        // Whatever rate this map was made with, it starts at the moving
        // one, and what the last map was set to says nothing about it.
        mapFps = 0
        resetPace()
        placeOrnaments()
        view.getMapboxMap().addOnStyleLoadedListener(styleLoaded)
        view.getMapboxMap().getStyle { onStyle(it) }
        refreshPins()
    }

    /**
     * The Mapbox wordmark and the attribution button have to stay in
     * view. Left alone they sat at the bottom edge, under the host's
     * sheet; they go just above it, left of the host's tool column.
     */
    private fun placeOrnaments() {
        val view = mapView ?: return
        val bottom = (hostPadding?.bottom ?: 0.0).toFloat()
        view.logo.updateSettings {
            position = Gravity.BOTTOM or Gravity.END
            marginRight = art.dp(ORNAMENT_RIGHT_DP)
            marginBottom = bottom + art.dp(6f)
        }
        view.attribution.updateSettings {
            position = Gravity.BOTTOM or Gravity.END
            marginRight = art.dp(ORNAMENT_RIGHT_DP)
            marginBottom = bottom + art.dp(32f)
        }
    }

    fun onMapDetached() {
        mapView?.getMapboxMap()?.removeOnStyleLoadedListener(styleLoaded)
        mapView?.getMapboxMap()?.removeOnMapLoadErrorListener(modelLoadError)
        // A map let go of while resting is not left at the resting rate.
        resetPace()
        mapView?.let { stopWatchingTouches(it) }
        buildingsApi?.cancel()
        buildingsApi = null
        mapView = null
        pinManager = null
        doorPointManager = null
        doorPolygonManager = null
        followCamera = null
        turnCamera = null
    }

    // ---- route look ---------------------------------------------------

    private var routeLook = "normal"
    private var leftRoute: LineString? = null

    /**
     * "normal", "faded" or "left" (see `NavRouteLook` on the Dart side).
     * [ahead] is the part of the old route still ahead of the driver, for
     * "left".
     */
    fun setRouteLook(look: String, ahead: LineString?) {
        if (look == routeLook) return
        routeLook = look
        leftRoute = ahead
        mapView?.getMapboxMap()?.getStyle { applyRouteLook(it) }
    }

    private fun applyRouteLook(style: Style) {
        val opacity = when (routeLook) {
            "faded" -> 0.55
            "left" -> 0.0
            else -> 1.0
        }
        // The SDK keeps its route layers and redraws into them, so an
        // opacity set here stays until it is set back.
        for (layer in style.styleLayers) {
            if (layer.id.startsWith(ROUTE_LAYER_PREFIX)) {
                style.setStyleLayerProperty(layer.id, "line-opacity", Value(opacity))
            }
        }
        if (style.styleLayerExists(LEFT_ROUTE_ID)) style.removeStyleLayer(LEFT_ROUTE_ID)
        if (style.styleSourceExists(LEFT_ROUTE_ID)) style.removeStyleSource(LEFT_ROUTE_ID)
        val ahead = leftRoute
        if (routeLook != "left" || ahead == null) return
        style.addSource(geoJsonSource(LEFT_ROUTE_ID) { geometry(ahead) })
        val layer = lineLayer(LEFT_ROUTE_ID, LEFT_ROUTE_ID) {
            lineColor(LEFT_ROUTE)
            lineWidth(8.0)
            lineCap(LineCap.ROUND)
            lineDasharray(listOf(0.5, 1.5))
        }
        val anchor = RouteLook.anchor(style)
        if (anchor != null) style.addLayerBelow(layer, anchor) else style.addLayer(layer)
    }

    // ---- stop pins ----------------------------------------------------

    fun setStopPins(next: List<Map<*, *>>) {
        pins = next
        refreshPins()
    }

    fun onCameraState(state: String) {
        overview = state == "overview"
        refreshPins()
        refreshTags()
        refreshDestinationPin()
    }

    // ---- traffic lights -----------------------------------------------

    private var trafficLights: List<Point> = emptyList()

    /** Where the route in use passes a traffic light. */
    fun setTrafficLights(points: List<Point>) {
        if (points == trafficLights) return
        trafficLights = points
        mapView?.getMapboxMap()?.getStyle { applyTrafficLights(it) }
    }

    private fun applyTrafficLights(style: Style) {
        val lights = FeatureCollection.fromFeatures(trafficLights.map { Feature.fromGeometry(it) })
        style.getSourceAs<GeoJsonSource>(TRAFFIC_LIGHT_ID)?.let {
            it.featureCollection(lights)
            return
        }
        if (trafficLights.isEmpty()) return
        style.addImage(TRAFFIC_LIGHT_ID, art.trafficLight())
        style.addSource(geoJsonSource(TRAFFIC_LIGHT_ID) { featureCollection(lights) })
        val layer = symbolLayer(TRAFFIC_LIGHT_ID, TRAFFIC_LIGHT_ID) {
            iconImage(TRAFFIC_LIGHT_ID)
            iconAllowOverlap(true)
            // Taking no room from the street names, and smaller the
            // further out the camera is: the two lights of one crossing,
            // some 20 m apart, sit side by side at the driving view
            // instead of on top of each other (founder, 2026-10-19).
            iconIgnorePlacement(true)
            iconSize(
                interpolate {
                    linear()
                    zoom()
                    stop { literal(15.5); literal(0.62) }
                    stop { literal(17.5); literal(0.85) }
                    stop { literal(19.0); literal(1.0) }
                }
            )
            // Only close enough to matter: a route's worth of lights
            // at city zoom is confetti.
            minZoom(15.5)
        }
        // Under the driver's marker where there is one. Added last, a
        // light was drawn over the driver waiting at it.
        val puck = RouteLook.puckLayer(style)
        if (puck != null) style.addLayerBelow(layer, puck) else style.addLayer(layer)
    }

    // ---- tags on the map: the next turn, and a faster route -----------

    private var tagManager: PointAnnotationManager? = null
    private var turnTag: Pair<Point, String>? = null
    private var shownTurnTag = ""
    private var fasterRoute: LineString? = null
    private var fasterTips: List<Pair<Point, String>> = emptyList()
    private var shownFasterTips = ""
    /** Every other way, tagged with what it costs or saves. */
    private var alternativeTips: List<Pair<Point, String>> = emptyList()
    private var shownAlternativeTips = ""

    /** The street the next turn goes onto, tagged at the turn. Null for none. */
    fun setTurnTag(point: Point?, street: String?) {
        turnTag = if (point == null || street.isNullOrBlank()) null else point to street
        refreshTags()
    }

    private var trafficTag: Pair<Point, String>? = null
    private var shownTrafficTag = ""

    /**
     * Heavy traffic ahead on the route, tagged in the middle of it with
     * what it costs ("+3 min · Heavy traffic"). Null for none.
     */
    fun setTrafficTag(point: Point?, text: String?) {
        trafficTag = if (point == null || text.isNullOrBlank()) null else point to text
        refreshTags()
    }

    private var destinationPinManager: PointAnnotationManager? = null
    private var destinationPin: Pair<Point, Double?>? = null
    private var shownDestinationPin = ""

    /**
     * Marks the end of the route with a pin whose arrow points at the
     * stop. The route ends on the road; the stop is a house or a door to
     * one side of it, and which side is the first thing the driver needs
     * to know as they pull up. [bearing] is the compass direction from
     * [road] to the stop, null when nothing says. A null [road] takes the
     * pin off.
     */
    fun setDestinationPin(road: Point?, bearing: Double?) {
        destinationPin = road?.let { it to bearing }
        refreshDestinationPin()
    }

    private fun refreshDestinationPin() {
        val view = mapView ?: return
        // The overview has the numbered pins.
        val pin = destinationPin?.takeIf { !overview }
        val key = pin?.let {
            "${it.first.latitude()},${it.first.longitude()},${it.second?.let { b -> Math.round(b) } ?: "-"}"
        }.orEmpty()
        if (key == shownDestinationPin) return
        shownDestinationPin = key
        val manager = destinationPinManager ?: run {
            // Under the driver's own marker: stopped at the end of the
            // route the two are in the same place, and the marker is the
            // one that has to show. On top, the pin hid it.
            val underMarker = view.getMapboxMap().getStyle()
                ?.let { RouteLook.puckLayer(it) }
                ?.let { AnnotationConfig(belowLayerId = it) }
            view.annotations.createPointAnnotationManager(underMarker).also {
                // The arrow is a direction on the ground: it turns with
                // the map, and no label may hide it.
                it.iconRotationAlignment = IconRotationAlignment.MAP
                it.iconAllowOverlap = true
                it.iconIgnorePlacement = true
                destinationPinManager = it
            }
        }
        manager.deleteAll()
        if (pin == null) return
        manager.create(
            PointAnnotationOptions().withPoint(pin.first)
                .withIconImage(art.destinationPin(pointing = pin.second != null))
                .withIconRotate(pin.second ?: 0.0)
        )
    }

    /**
     * A faster route on offer: the part of it that leaves the route in
     * use, in green, with "N min faster" on it and "Yours" on the route
     * in use. Null takes it off again.
     */
    fun setFasterRoute(branch: LineString?, minutes: Int, yours: Point?) {
        fasterRoute = branch
        fasterTips = if (branch == null) emptyList() else listOfNotNull(
            pointAlong(branch, 0.4)?.let { it to "$minutes min faster" },
            yours?.let { it to "Yours" },
        )
        mapView?.getMapboxMap()?.getStyle { applyFasterRoute(it) }
        refreshTags()
    }

    private fun applyFasterRoute(style: Style) {
        for (id in listOf(FASTER_ROUTE_ID, FASTER_ROUTE_CASING_ID)) {
            if (style.styleLayerExists(id)) style.removeStyleLayer(id)
        }
        if (style.styleSourceExists(FASTER_ROUTE_ID)) style.removeStyleSource(FASTER_ROUTE_ID)
        val branch = fasterRoute ?: return
        style.addSource(geoJsonSource(FASTER_ROUTE_ID) { geometry(branch) })
        val anchor = RouteLook.anchor(style)
        val casing = lineLayer(FASTER_ROUTE_CASING_ID, FASTER_ROUTE_ID) {
            lineColor(if (night) TIP_GREEN else Color.WHITE)
            lineWidth(12.0)
            lineCap(LineCap.ROUND)
        }
        val line = lineLayer(FASTER_ROUTE_ID, FASTER_ROUTE_ID) {
            lineColor(GREEN)
            lineWidth(7.0)
            lineCap(LineCap.ROUND)
        }
        if (anchor != null) {
            style.addLayerBelow(casing, anchor)
            style.addLayerBelow(line, anchor)
        } else {
            style.addLayer(casing)
            style.addLayer(line)
        }
    }

    /**
     * Every other way the route could go, each tagged with what it costs
     * or saves against the route in use ("+3 min", "2 min faster", "Same
     * time"), in the look of the street tag at a turn (founder,
     * 2026-10-19). A tap on a tag, or on the line, takes that way
     * (`TurnByTurn.takeAlternativeAt`).
     */
    fun setAlternativeTags(tips: List<Pair<Point, String>>) {
        alternativeTips = tips
        refreshTags()
    }

    /** One manager for both kinds of tag, so they stack predictably. */
    private fun refreshTags() {
        val view = mapView ?: return
        // The door view has the stop's own marking; the turn tag would
        // sit on top of it. The faster route's tags are for the overview
        // the host switches to when it offers one, and stay in any view.
        val turn = turnTag?.takeIf { !doorEnabled && !overview && fasterRoute == null }
        val turnKey = turn?.let { "${it.first.latitude()},${it.first.longitude()},${it.second}" }.orEmpty()
        // Traffic is a thing of the road, not of the door; and a faster
        // route on offer says the same with a way out attached.
        val traffic = trafficTag?.takeIf { !doorEnabled && fasterRoute == null }
        val trafficKey = traffic?.let { "${it.first.latitude()},${it.first.longitude()},${it.second}" }.orEmpty()
        val tipsKey = fasterTips.joinToString(";") { "${it.first.latitude()},${it.first.longitude()},${it.second}" }
        // The other ways' tags are for the road, not the door.
        val alternatives = if (doorEnabled) emptyList() else alternativeTips
        val alternativesKey = alternatives.joinToString(";") {
            "${it.first.latitude()},${it.first.longitude()},${it.second}"
        }
        if (turnKey == shownTurnTag && trafficKey == shownTrafficTag && tipsKey == shownFasterTips &&
            alternativesKey == shownAlternativeTips
        ) return
        shownTurnTag = turnKey
        shownTrafficTag = trafficKey
        shownFasterTips = tipsKey
        shownAlternativeTips = alternativesKey
        val manager = tagManager ?: view.annotations.createPointAnnotationManager().also { tagManager = it }
        manager.deleteAll()
        if (turn != null) {
            manager.create(
                PointAnnotationOptions().withPoint(turn.first)
                    .withIconImage(art.tag(turn.second, TIP, pointer = true))
                    .withIconAnchor(IconAnchor.BOTTOM)
                    .withIconOffset(listOf(0.0, -8.0))
            )
        }
        if (traffic != null) {
            // In the red the route line has for heavy traffic, and sat
            // on the line: it marks a stretch, not a point.
            manager.create(
                PointAnnotationOptions().withPoint(traffic.first)
                    .withIconImage(art.tag(traffic.second, TRAFFIC_HEAVY, pointer = false))
            )
        }
        for ((point, text) in fasterTips) {
            manager.create(
                PointAnnotationOptions().withPoint(point)
                    .withIconImage(art.tag(text, if (text == "Yours") TIP else TIP_GREEN, pointer = false))
                    .withSymbolSortKey(if (text == "Yours") 0.0 else 1.0)
            )
        }
        for ((point, text) in alternatives) {
            manager.create(
                PointAnnotationOptions().withPoint(point)
                    .withIconImage(art.tag(text, TIP, pointer = false))
                    .withSymbolSortKey(2.0)
            )
        }
    }

    /** The point [fraction] of the way along [line]. */
    private fun pointAlong(line: LineString, fraction: Double): Point? {
        val coordinates = line.coordinates()
        if (coordinates.size < 2) return coordinates.firstOrNull()
        val length = TurfMeasurement.length(line, TurfConstants.UNIT_METERS)
        return TurfMeasurement.along(line, length * fraction, TurfConstants.UNIT_METERS)
    }

    private fun refreshPins() {
        val view = mapView ?: return
        val manager = pinManager ?: view.annotations.createPointAnnotationManager().also {
            pinManager = it
        }
        manager.deleteAll()
        for (pin in pins) {
            val lat = pin["latitude"] as? Double ?: continue
            val lng = pin["longitude"] as? Double ?: continue
            val label = pin["label"] as? String ?: ""
            val current = pin["current"] as? Boolean ?: false
            val partner = pin["kind"] == "partner"
            // Later stops belong to the overview. The stop being driven
            // to stays marked until the door view takes over, and the
            // other driver's position is worth seeing all the way in.
            if (!partner && !overview && !(current && !doorEnabled)) continue
            // Stops can share a spot (pickup and sort at the depot): the
            // one being driven to goes on top, the other driver above all.
            val options = PointAnnotationOptions()
                .withPoint(Point.fromLngLat(lng, lat))
                .withSymbolSortKey(if (partner) 2.0 else if (current) 1.0 else 0.0)
            manager.create(
                if (partner) {
                    options.withIconImage(art.partner(label)).withIconAnchor(IconAnchor.TOP)
                        .withIconOffset(listOf(0.0, -18.0))
                } else {
                    options.withIconImage(art.pin(label, current))
                }
            )
        }
    }

    // ---- door view ----------------------------------------------------

    fun setDoorView(enabled: Boolean, side: String?, latitude: Double?, longitude: Double?, label: String?) {
        // Coming up, changing or going away, the camera moves for it,
        // and the driver has usually just stopped.
        wakeMap()
        if (!enabled) {
            leaveDoorView()
            return
        }
        val entering = !doorEnabled
        doorEnabled = true
        doorSide = side
        doorLabel = label
        val point = if (latitude != null && longitude != null) Point.fromLngLat(longitude, latitude) else null
        if (point != doorPoint) {
            footprintFound = false
            highlightAttempts = 0
        }
        doorPoint = point
        // Every time: the number left out of the map's own is the stop's.
        addHouseNumbers()
        if (entering) {
            dropTurnView()
            refreshPins()
            refreshTags()
        }
    }

    fun leaveDoorView() {
        if (!doorEnabled) return
        doorEnabled = false
        wakeMap()
        // The building's marking goes with the view. Coming back for the
        // same stop has to look for the building again, or it marks
        // nothing.
        footprintFound = false
        highlightAttempts = 0
        mapView?.getMapboxMap()?.getStyle { buildingView.removeBuildingHighlight(it, highlightOptions) }
        doorPointManager?.deleteAll()
        doorPolygonManager?.deleteAll()
        refreshPins()
        refreshTags()
    }

    // ---- heading up ---------------------------------------------------

    private var followCameraTuned = false

    /**
     * Heading up, always, with the driver's marker in one place.
     *
     * By default the camera looks towards the next turn, up to 45 degrees
     * off the way the driver is going, so on a curving road the marker's
     * arrow swung round while the map stayed put; and near a turn it
     * flattened and slid over to frame the turn, taking the marker off its
     * spot. Drop-In keeps the camera's settings to itself, so they are
     * reached through the objects that hold them, found by type (names do
     * not survive a release build). If the SDK ever moves them this does
     * nothing and the camera behaves as the SDK ships it.
     */
    private fun tuneFollowCamera() {
        if (followCameraTuned) return
        val view = mapView ?: return
        try {
            val plugin: Any = view.camera
            val handler = valuesIn(plugin).filterIsInstance<Iterable<*>>()
                .flatMap { it.toList() }
                .firstOrNull { it is NavigationBasicGesturesHandler } ?: return
            val camera = valuesIn(handler).firstOrNull { it is NavigationCamera } ?: return
            val viewport = valuesIn(camera).filterIsInstance<MapboxNavigationViewportDataSource>()
                .firstOrNull() ?: return
            viewport.options.followingFrameOptions.bearingSmoothing.enabled = false
            viewport.options.followingFrameOptions.pitchNearManeuvers.enabled = false
            // Looking straight down, the SDK stops following the driver
            // and frames the road ahead instead. The bird's-eye view at
            // a turn keeps the marker where it is ([frameTurn]).
            viewport.options.followingFrameOptions.maximizeViewableGeometryWhenPitchZero = false
            viewport.evaluate()
            followCameraTuned = true
            // Kept, so that the view at a turn and pacing the map do not
            // have to go looking for them again on every tick.
            followCamera = camera as? NavigationCamera
            turnCamera = TurnCamera(viewport, view.getMapboxMap(), { followCamera?.state }) { wakeMap() }
        } catch (e: Exception) {
            followCameraTuned = true
            Log.w("MapLook", "follow camera left as the SDK ships it: $e")
        }
    }

    // ---- bird's-eye view at a turn ------------------------------------

    // On the following camera found by [tuneFollowCamera], for the map
    // now attached.
    private var turnCamera: TurnCamera? = null

    /** See [TurnCamera.frame]. Runs on every progress tick. */
    internal fun frameTurn(road: TurnRoad, location: Location?) {
        val view = mapView ?: return
        val padding = cameraPadding ?: hostPadding ?: EdgeInsets(0.0, 0.0, 0.0, 0.0)
        turnCamera?.frame(
            road, location,
            // The door view has the camera to itself.
            hidden = doorEnabled,
            aheadDp = max(120.0, (view.height - padding.top - padding.bottom) / density),
            halfWidthDp = (view.width - padding.left - padding.right) / density / 2,
        )
    }

    /** See [TurnCamera.drop]. */
    fun dropTurnView() {
        turnCamera?.drop()
    }

    // ---- how often the map draws --------------------------------------

    // The SDK's camera, kept from the same search as [turnCamera]:
    // it knows when it is part-way between following and overview.
    private var followCamera: NavigationCamera? = null
    private var stillFixes = 0
    private var lastPacedFix: Location? = null
    private var awakeUntilMs = 0L

    // The rate the map was last set to. 0 for a map not set yet.
    private var mapFps = 0
    private var pacingFailed = false

    /**
     * Sets how often the map draws, for the fix just handled: the moving
     * rate while the van moves, the resting rate once it has stood still
     * for a few fixes. A van waiting at a stop or at a light shows the
     * same picture from one fix to the next, and the battery pays for
     * every frame of it. The first fix that moves brings the moving rate
     * straight back.
     *
     * [location] is where the navigator has the driver. [phoneSpeed] is
     * the phone's own reading, in metres a second: the navigator can
     * take a fix or two to move off after the phone has.
     */
    fun paceMap(location: Location, phoneSpeed: Float) {
        try {
            val last = lastPacedFix
            val moved = last == null || location.distanceTo(last) > STILL_M
            val speed = max(if (location.hasSpeed()) location.speed else 0f, phoneSpeed)
            lastPacedFix = location
            stillFixes = if (moved || speed >= LocationSteadier.MOVING_SPEED) 0 else stillFixes + 1
            val resting = stillFixes >= STILL_FIXES_BEFORE_REST &&
                !cameraBetweenModes() &&
                SystemClock.elapsedRealtime() >= awakeUntilMs
            setMapFps(if (resting) RESTING_FPS else MOVING_FPS)
        } catch (e: Exception) {
            stopPacing("map not paced to the driver", e)
        }
    }

    /**
     * Something is about to change on the map, perhaps with the driver
     * stopped: the moving rate from now until it has had time to finish.
     */
    fun wakeMap() {
        awakeUntilMs = SystemClock.elapsedRealtime() + AWAKE_FOR_MS
        setMapFps(MOVING_FPS)
    }

    /**
     * Back to the moving rate with nothing remembered of the fixes
     * before. For a trip starting, and for a map coming or going.
     */
    fun resetPace() {
        stillFixes = 0
        lastPacedFix = null
        awakeUntilMs = 0L
        setMapFps(MOVING_FPS)
    }

    /**
     * Part-way between following and overview the camera is moving,
     * whatever the driver is doing.
     */
    private fun cameraBetweenModes(): Boolean {
        val state = followCamera?.state
        return state == NavigationCameraState.TRANSITION_TO_FOLLOWING ||
            state == NavigationCameraState.TRANSITION_TO_OVERVIEW
    }

    private fun setMapFps(fps: Int) {
        if (fps == mapFps || pacingFailed) return
        val view = mapView ?: return
        try {
            view.setMaximumFps(fps)
            mapFps = fps
        } catch (e: Exception) {
            stopPacing("map frame rate not set", e)
        }
    }

    /**
     * Pacing that has failed once is not tried again. The map is put back
     * to the moving rate, if it will go, and stays there: a map that
     * draws more than it needs is better than one stuck at the resting
     * rate under a moving van.
     */
    private fun stopPacing(what: String, e: Exception) {
        if (pacingFailed) return
        pacingFailed = true
        Log.w("MapLook", "$what, the map keeps its moving rate: $e")
        try {
            mapView?.setMaximumFps(MOVING_FPS)
        } catch (_: Exception) {
            // It keeps whatever rate it has.
        }
    }

    // A touch on the map changes the picture with the driver stopped.
    // Each of these wakes the map through to the end of the gesture, and
    // the awake time after it covers the glide that follows.
    private val moveListener = object : OnMoveListener {
        override fun onMoveBegin(detector: MoveGestureDetector) = wakeMap()

        override fun onMove(detector: MoveGestureDetector): Boolean {
            wakeMap()
            // Not handled here: the map still has to move.
            return false
        }

        override fun onMoveEnd(detector: MoveGestureDetector) = wakeMap()
    }

    private val scaleListener = object : OnScaleListener {
        override fun onScaleBegin(detector: StandardScaleGestureDetector) = wakeMap()
        override fun onScale(detector: StandardScaleGestureDetector) = wakeMap()
        override fun onScaleEnd(detector: StandardScaleGestureDetector) = wakeMap()
    }

    private val rotateListener = object : OnRotateListener {
        override fun onRotateBegin(detector: RotateGestureDetector) = wakeMap()
        override fun onRotate(detector: RotateGestureDetector) = wakeMap()
        override fun onRotateEnd(detector: RotateGestureDetector) = wakeMap()
    }

    // Two fingers dragged up or down, which tilts the map.
    private val shoveListener = object : OnShoveListener {
        override fun onShoveBegin(detector: ShoveGestureDetector) = wakeMap()
        override fun onShove(detector: ShoveGestureDetector) = wakeMap()
        override fun onShoveEnd(detector: ShoveGestureDetector) = wakeMap()
    }

    private val flingListener = object : OnFlingListener {
        override fun onFling() = wakeMap()
    }

    private fun watchTouches(view: MapView) {
        try {
            val gestures = view.gestures
            gestures.addOnMoveListener(moveListener)
            gestures.addOnScaleListener(scaleListener)
            gestures.addOnRotateListener(rotateListener)
            gestures.addOnShoveListener(shoveListener)
            gestures.addOnFlingListener(flingListener)
        } catch (e: Exception) {
            // Unwatched, a touch would find the map at the resting rate
            // and drag it about in jerks. So it does not rest at all.
            stopPacing("touches on the map not watched", e)
        }
    }

    private fun stopWatchingTouches(view: MapView) {
        try {
            val gestures = view.gestures
            gestures.removeOnMoveListener(moveListener)
            gestures.removeOnScaleListener(scaleListener)
            gestures.removeOnRotateListener(rotateListener)
            gestures.removeOnShoveListener(shoveListener)
            gestures.removeOnFlingListener(flingListener)
        } catch (_: Exception) {
            // The map is on its way out with its listeners.
        }
    }

    /** The values of every field [target] declares, however private. */
    private fun valuesIn(target: Any): List<Any> {
        val values = ArrayList<Any>()
        var type: Class<*>? = target.javaClass
        while (type != null && type != Any::class.java) {
            for (field in type.declaredFields) {
                try {
                    field.isAccessible = true
                    field.get(target)?.let { values.add(it) }
                } catch (_: Exception) {
                    // A field that will not be read is not the one wanted.
                }
            }
            type = type.superclass
        }
        return values
    }

    /** Runs on every location update. */
    fun onLocation(location: Location) {
        tuneFollowCamera()
        if (!doorEnabled) return
        // The overview the driver asked for stays up until they
        // re-centre. Moving the camera back to the door on every fix
        // took it away again within a second. The building is not looked
        // for meanwhile either: from that far out it cannot be found, and
        // the tries are few.
        if (overview) return
        val view = mapView ?: return
        val padding = hostPadding ?: EdgeInsets(0.0, 0.0, 0.0, 0.0)
        val height = view.height.toDouble()
        val width = view.width.toDouble()
        val clearHeight = max(120.0 * density, height - padding.top - padding.bottom)

        // Close enough to read house numbers, far enough that the stop
        // is on screen.
        var zoom = 18.6
        val destination = doorPoint
        if (destination != null) {
            val results = FloatArray(1)
            Location.distanceBetween(
                location.latitude, location.longitude,
                destination.latitude(), destination.longitude(), results
            )
            val metresPerDp = (results[0] + 20.0) / ((clearHeight / density) * 0.62)
            val fitted = ln(78271.484 * cos(location.latitude * PI / 180) / max(metresPerDp, 0.01)) / ln(2.0)
            zoom = min(18.8, max(16.6, fitted))
        }

        // The stop's side of the street gets most of the width.
        val shift = width * 0.3
        val camera = CameraOptions.Builder()
            .center(Point.fromLngLat(location.longitude, location.latitude))
            .zoom(zoom)
            .pitch(20.0)
            .padding(
                EdgeInsets(
                    padding.top + clearHeight * 0.38,
                    if (doorSide == "left") shift else 0.0,
                    padding.bottom,
                    if (doorSide == "right") shift else 0.0,
                )
            )
            .apply { if (location.hasBearing()) bearing(location.bearing.toDouble()) }
            .build()
        view.camera.easeTo(camera, MapAnimationOptions.mapAnimationOptions { duration(1000L) })

        if (destination != null && !footprintFound && highlightAttempts < 12) {
            highlightAttempts += 1
            val attempt = highlightAttempts
            buildingsApi?.queryBuildingToHighlight(destination) { expected ->
                val buildings = expected.value?.buildings ?: emptyList()
                if (!doorEnabled) return@queryBuildingToHighlight
                if (buildings.isNotEmpty()) {
                    footprintFound = true
                    view.getMapboxMap().getStyle {
                        buildingView.highlightBuilding(it, buildings, highlightOptions)
                        // The lit building goes on top of everything
                        // there is, the house numbers included.
                        houseNumbers.raise(it)
                    }
                }
                // No footprint under the pin once it has had time to
                // come on screen: mark the spot instead of the building.
                // Once the building itself is lit up, nothing is drawn
                // over it: a number tag on top hid the very house the
                // driver is looking for. The number itself is always
                // there, though: as a small badge on the building once
                // it is lit, since the map's own number for it cannot be
                // counted on (see [HouseNumbers]).
                showDoorMarker(destination, ring = buildings.isEmpty() && attempt >= 4, tag = buildings.isEmpty())
            }
        }
    }

    private fun showDoorMarker(point: Point, ring: Boolean, tag: Boolean) {
        val view = mapView ?: return
        val polygons = doorPolygonManager ?: view.annotations.createPolygonAnnotationManager().also {
            doorPolygonManager = it
        }
        val points = doorPointManager ?: view.annotations.createPointAnnotationManager().also {
            // The stop's own number: no other label may push it off.
            it.iconAllowOverlap = true
            doorPointManager = it
        }
        polygons.deleteAll()
        if (ring) {
            polygons.create(
                PolygonAnnotationOptions()
                    .withPoints(listOf(MapArt.circle(point, 15.0)))
                    .withFillColor(BUILDING_FILL)
                    .withFillOpacity(0.55)
                    .withFillOutlineColor(GREEN)
            )
        }
        points.deleteAll()
        val label = doorLabel?.trim().orEmpty()
        if (tag) {
            points.create(
                PointAnnotationOptions()
                    .withPoint(point)
                    .withIconImage(art.door(label))
                    .withIconAnchor(IconAnchor.BOTTOM)
            )
        } else if (label.isNotEmpty()) {
            // The building is lit: its number sits on it, small enough
            // to leave the building in view.
            points.create(PointAnnotationOptions().withPoint(point).withIconImage(art.doorBadge(label)))
        }
    }

    private val houseNumbers = HouseNumbers()

    private fun addHouseNumbers() {
        mapView?.getMapboxMap()?.getStyle { houseNumbers.draw(it, night, doorLabel?.trim().orEmpty(), doorPoint) }
    }
}
