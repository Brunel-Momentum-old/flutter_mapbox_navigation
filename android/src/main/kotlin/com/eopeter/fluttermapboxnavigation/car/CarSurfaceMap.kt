package com.eopeter.fluttermapboxnavigation.car

import android.content.Context
import android.content.res.Configuration
import android.view.Surface
import com.mapbox.maps.ContextMode
import com.mapbox.maps.EdgeInsets
import com.mapbox.maps.MapInitOptions
import com.mapbox.maps.MapSurface
import com.mapbox.maps.MapboxMap

/**
 * A Mapbox map on a surface somebody else owns, such as the one Android
 * Auto hands an app for the car's screen. There is no view: the SDK's
 * [MapSurface] draws into it. Main thread only.
 */
class CarSurfaceMap(private val context: Context) {
    private var map: MapSurface? = null
    private var onMap: ((MapboxMap?) -> Unit)? = null

    var width = 0
        private set
    var height = 0
        private set

    /** For the surface's own screen: sizes in dp come out right on it. */
    var surfaceContext: Context = context
        private set

    /** The part of the screen with nothing of the car's own over it. */
    var clear = EdgeInsets(0.0, 0.0, 0.0, 0.0)
        private set

    val mapboxMap: MapboxMap? get() = map?.getMapboxMap()

    val surfaceMap: MapSurface? get() = map

    /** Told the map when there is one, and null when it is gone. */
    fun watch(told: ((MapboxMap?) -> Unit)?) {
        onMap = told
        told?.invoke(mapboxMap)
    }

    /** Whatever was open before is closed. [dpi] is the phone's when 0. */
    fun open(surface: Surface, width: Int, height: Int, dpi: Int = 0) {
        close()
        if (width <= 0 || height <= 0 || !surface.isValid) return
        this.width = width
        this.height = height
        surfaceContext = if (dpi <= 0) context else context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { densityDpi = dpi }
        )
        clear = EdgeInsets(0.0, 0.0, 0.0, 0.0)
        val options = MapInitOptions(surfaceContext)
        // A bare surface has no views for the map maker's name, and the map
        // only draws pictures of ours itself in this mode.
        options.mapOptions = MapInitOptions.getDefaultMapOptions(surfaceContext).toBuilder()
            .contextMode(ContextMode.SHARED).build()
        val made = MapSurface(surfaceContext, surface, options)
        map = made
        made.surfaceCreated()
        made.surfaceChanged(width, height)
        made.onStart()
        onMap?.invoke(made.getMapboxMap())
    }

    /** The surface is the owner's: it is let go of, not released. */
    fun close() {
        val old = map ?: return
        // While it can still be asked things.
        onMap?.invoke(null)
        map = null
        width = 0
        height = 0
        old.onStop()
        old.surfaceDestroyed()
        old.onDestroy()
    }

    /** [left], [top], [right] and [bottom] as edges on the screen. */
    fun keepClear(left: Int, top: Int, right: Int, bottom: Int) {
        // Also left over from a screen of another size.
        if (map == null || right <= left || bottom <= top || left >= width || top >= height) return
        clear = EdgeInsets(
            top.coerceAtLeast(0).toDouble(),
            left.coerceAtLeast(0).toDouble(),
            (height - bottom).coerceAtLeast(0).toDouble(),
            (width - right).coerceAtLeast(0).toDouble(),
        )
    }
}
