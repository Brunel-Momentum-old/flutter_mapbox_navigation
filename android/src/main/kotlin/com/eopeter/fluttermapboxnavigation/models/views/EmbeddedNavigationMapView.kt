package com.eopeter.fluttermapboxnavigation.models.views

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import com.eopeter.fluttermapboxnavigation.MapLook
import com.eopeter.fluttermapboxnavigation.TurnByTurn
import com.eopeter.fluttermapboxnavigation.databinding.NavigationActivityBinding
import com.eopeter.fluttermapboxnavigation.models.MapBoxEvents
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.mapbox.geojson.Point
import com.mapbox.maps.MapInitOptions
import com.mapbox.maps.MapView
import com.mapbox.maps.ScreenCoordinate
import com.mapbox.maps.plugin.compass.compass
import com.mapbox.maps.plugin.gestures.OnMapClickListener
import com.mapbox.maps.plugin.gestures.gestures
import com.mapbox.navigation.core.lifecycle.MapboxNavigationApp
import com.mapbox.navigation.dropin.map.MapViewBinder
import com.mapbox.navigation.dropin.map.MapViewObserver
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.platform.PlatformView
import org.json.JSONObject

class EmbeddedNavigationMapView(
    context: Context,
    activity: Activity,
    binding: NavigationActivityBinding,
    binaryMessenger: BinaryMessenger,
    vId: Int,
    args: Any?,
    accessToken: String
) : PlatformView, TurnByTurn(context, activity, binding, accessToken) {
    private val viewId: Int = vId
    private val messenger: BinaryMessenger = binaryMessenger
    private val arguments = args as Map<*, *>
    override val madeWith: Map<*, *>? get() = this.arguments

    // ternFlutterHost — marker for patch_mapbox_avoid_tolls.sh
    private val host: FrameLayout = FrameLayout(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        addView(
            binding.root,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }
    private var dropInReady = false

    // Starting Drop-In sets the navigation SDK up afresh. A route asked
    // for before that was thrown away with the old instance and the screen
    // sat on its spinner, so calls wait here until Drop-In has started.
    private var dropInStarted = false
    private val heldCalls = ArrayList<Pair<MethodCall, MethodChannel.Result>>()
    private val neverHeld = setOf(
        "getPlatformVersion",
        "finishNavigation",
        "getDistanceRemaining",
        "getDurationRemaining",
    )

    override fun onMethodCall(methodCall: MethodCall, result: MethodChannel.Result) {
        if (!dropInStarted && methodCall.method !in neverHeld) {
            heldCalls.add(methodCall to result)
            return
        }
        if (!dropInStarted && methodCall.method == "finishNavigation") {
            releaseHeldCalls(run = false)
        }
        super.onMethodCall(methodCall, result)
    }

    private fun releaseHeldCalls(run: Boolean) {
        val calls = ArrayList(heldCalls)
        heldCalls.clear()
        for ((call, result) in calls) {
            if (run) super.onMethodCall(call, result) else result.success(false)
        }
    }

    override fun initFlutterChannelHandlers() {
        methodChannel = MethodChannel(messenger, "flutter_mapbox_navigation/${viewId}")
        eventChannel = EventChannel(messenger, "flutter_mapbox_navigation/${viewId}/events")
        super.initFlutterChannelHandlers()
    }

    open fun initialize() {
        initFlutterChannelHandlers()
        // The options the view was made with say whether the host wants
        // the progress event. The same options come again with the route
        // and can change it then.
        (this.arguments?.get("progressEvents") as? Boolean)?.let { progressEvents = it }
        host.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            if (!dropInReady && (right - left) >= 200 && (bottom - top) >= 200) {
                dropInReady = true
                host.post { startDropInWhenSized() }
            }
        }
        // If Flutter already sized the host before we registered, kick once.
        host.post {
            if (!dropInReady && host.width >= 200 && host.height >= 200) {
                dropInReady = true
                startDropInWhenSized()
            }
        }
    }

    private fun startDropInWhenSized() {
        initNavigation()

        // TextureView works inside Flutter platform views; SurfaceView stalls at 0x0.
        this.binding.navigationView.customizeViewBinders {
            mapViewBinder = object : MapViewBinder() {
                // A custom binder leaves the style alone by default, so
                // the map sat on MapView's built-in Streets style and
                // ignored mapStyleUrlDay / mapStyleUrlNight. Let Drop-In
                // load the style the host asked for.
                override val shouldLoadMapStyle: Boolean = true

                override fun getMapView(ctx: Context): MapView {
                    val options = MapInitOptions(
                        context = ctx,
                        resourceOptions = MapInitOptions.getDefaultResourceOptions(ctx),
                        textureView = true,
                    )
                    return MapView(ctx, options).apply {
                        compass.enabled = false
                        // Left alone the map draws at the display's rate,
                        // 90 or 120 a second on most phones, for the
                        // whole trip. Guidance does not need it and the
                        // battery pays for it. From here on MapLook sets
                        // the rate: this one moving, a lower one stopped.
                        setMaximumFps(MapLook.MOVING_FPS)
                        // A driver may take another way by tapping it
                        // (founder, 2026-10-19): its tag, or its line
                        // within a fingertip (`takeAlternativeAt`).
                        //
                        // The tap is read from the touches themselves, not
                        // from the map's click: inside the Flutter view
                        // the map gets a tap's touches but never calls its
                        // click listeners (seen on the emulator). The
                        // listener stays, and stays first, so Drop-In does
                        // not take a tapped alternative on its own, from
                        // further away, should clicks work on a phone.
                        val map = this
                        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
                        var downX = 0f
                        var downY = 0f
                        var downAt = 0L
                        var tapping = false
                        setOnTouchListener { _, e ->
                            when (e.actionMasked) {
                                MotionEvent.ACTION_DOWN -> {
                                    downX = e.x
                                    downY = e.y
                                    downAt = SystemClock.uptimeMillis()
                                    tapping = true
                                }
                                MotionEvent.ACTION_MOVE ->
                                    if (Math.abs(e.x - downX) > slop || Math.abs(e.y - downY) > slop) tapping = false
                                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tapping = false
                                MotionEvent.ACTION_UP -> {
                                    val quick = SystemClock.uptimeMillis() - downAt < ViewConfiguration.getLongPressTimeout()
                                    if (tapping && quick && moreThanOneRoute()) {
                                        val at = getMapboxMap().coordinateForPixel(
                                            ScreenCoordinate(e.x.toDouble(), e.y.toDouble())
                                        )
                                        takeAlternativeAt(map, at)
                                    }
                                    tapping = false
                                }
                            }
                            // The map still pans, zooms and tilts.
                            false
                        }
                        gestures.addOnMapClickListener { moreThanOneRoute() }
                    }
                }
            }
        }

        // Flutter owns top/bottom chrome — Drop-In padding breaks tiny first frames.
        this.binding.navigationView.customizeViewOptions {
            showManeuver = false
            showRoadName = false
            showTripProgress = false
            showInfoPanelInFreeDrive = false
            isInfoPanelHideable = true
            infoPanelForcedState = BottomSheetBehavior.STATE_HIDDEN
            showEndNavigationButton = false
            showStartNavigationButton = false
            showRoutePreviewButton = false
            showActionButtons = false
            showSpeedLimit = false
            showMapScalebar = false
            showPoiName = false
            showArrivalText = false
        }

        if (!(this.arguments?.get("longPressDestinationEnabled") as? Boolean ?: true)) {
            this.binding.navigationView.customizeViewOptions {
                enableMapLongClickIntercept = false
            }
        }

        if ((this.arguments?.get("enableOnMapTapCallback") as? Boolean ?: false)) {
            this.binding.navigationView.registerMapObserver(onMapClick)
        }

        this.mapLook.applyStyle()
        this.binding.navigationView.registerMapObserver(mapLookObserver)

        dropInStarted = true
        releaseHeldCalls(run = true)
    }

    private val mapLookObserver = object : MapViewObserver() {
        override fun onAttached(mapView: MapView) {
            mapLook.onMapAttached(mapView)
        }

        override fun onDetached(mapView: MapView) {
            mapLook.onMapDetached()
        }
    }

    override fun getView(): View {
        return host
    }

    override fun dispose() {
        if ((this.arguments?.get("enableOnMapTapCallback") as? Boolean ?: false)) {
            this.binding.navigationView.unregisterMapObserver(onMapClick)
        }
        this.binding.navigationView.unregisterMapObserver(mapLookObserver)
        releaseHeldCalls(run = false)
        // The host ends a trip before it closes the screen. When it has
        // not, or its call arrives after this view has gone and finds
        // nobody to take it, the trip is ended here.
        finishTripLeftRunning()
        unregisterObservers()
        // Left set, the handlers kept this view within reach of the
        // engine for as long as the app ran. The event channel's is let
        // go of by a stand-in that stays to answer the Dart side's
        // cancel, which comes after this (see EventRelay). Its events go
        // to this view's own listener now, so nothing done here can
        // silence a newer view.
        methodChannel?.setMethodCallHandler(null)
        releaseEventChannel()
    }

    private fun moreThanOneRoute() =
        (MapboxNavigationApp.current()?.getNavigationRoutes()?.size ?: 0) > 1

    private val onMapClick = object : MapViewObserver(), OnMapClickListener {
        override fun onAttached(mapView: MapView) {
            mapView.gestures.addOnMapClickListener(this)
        }

        override fun onDetached(mapView: MapView) {
            mapView.gestures.removeOnMapClickListener(this)
        }

        override fun onMapClick(point: Point): Boolean {
            val waypoint = mapOf(
                "latitude" to point.latitude().toString(),
                "longitude" to point.longitude().toString(),
            )
            sendEvent(MapBoxEvents.ON_MAP_TAP, JSONObject(waypoint).toString())
            return false
        }
    }
}
