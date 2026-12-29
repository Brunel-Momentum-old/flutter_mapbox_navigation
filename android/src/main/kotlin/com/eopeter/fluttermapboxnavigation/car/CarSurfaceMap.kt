package com.eopeter.fluttermapboxnavigation.car

import android.content.Context
import android.view.Surface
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

    /** The same surface again only changes the size. */
    fun open(surface: Surface, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || !surface.isValid) return
        this.width = width
        this.height = height
        map?.let { old ->
            if (old.surface === surface) {
                old.surfaceChanged(width, height)
                return
            }
            close()
            this.width = width
            this.height = height
        }
        val made = MapSurface(context, surface, MapInitOptions(context))
        map = made
        made.surfaceCreated()
        made.surfaceChanged(width, height)
        made.onStart()
        onMap?.invoke(made.getMapboxMap())
    }

    /** The surface is the owner's: it is let go of, not released. */
    fun close() {
        val old = map ?: return
        map = null
        width = 0
        height = 0
        onMap?.invoke(null)
        old.onStop()
        old.surfaceDestroyed()
        old.onDestroy()
    }

    /** [left], [top], [right] and [bottom] as edges on the screen. */
    fun keepClear(left: Int, top: Int, right: Int, bottom: Int) {
        if (map == null || right <= left || bottom <= top) return
        clear = EdgeInsets(
            top.coerceAtLeast(0).toDouble(),
            left.coerceAtLeast(0).toDouble(),
            (height - bottom).coerceAtLeast(0).toDouble(),
            (width - right).coerceAtLeast(0).toDouble(),
        )
    }
}
