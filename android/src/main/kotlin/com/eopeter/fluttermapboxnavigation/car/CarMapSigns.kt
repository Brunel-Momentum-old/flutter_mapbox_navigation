package com.eopeter.fluttermapboxnavigation.car

import android.graphics.Bitmap
import com.mapbox.maps.EdgeInsets
import com.mapbox.maps.MapSurface
import com.mapbox.maps.MapboxExperimental
import com.mapbox.maps.renderer.widget.BitmapWidget
import com.mapbox.maps.renderer.widget.WidgetPosition
import com.mapbox.maps.renderer.widget.WidgetPosition.Horizontal
import com.mapbox.maps.renderer.widget.WidgetPosition.Vertical

/**
 * What stays put on the car's map: the speed limit top right and the map
 * maker's name bottom right, in the part the car's panels leave free. A
 * bare surface has no views, so the map draws them itself.
 */
@OptIn(MapboxExperimental::class)
internal class CarMapSigns(private val surface: MapSurface, private val art: CarArt, private val margin: Float) {
    private var clear = EdgeInsets(0.0, 0.0, 0.0, 0.0)
    private var width = 0
    private var night = false
    private var limit: SpeedLimit? = null
    private var over = false

    private var limitSign: BitmapWidget? = null
    private var maker: BitmapWidget? = null

    fun place(clear: EdgeInsets, width: Int) {
        if (maker != null && clear == this.clear && width == this.width) return
        this.clear = clear
        this.width = width
        drawMaker()
        limitSign?.setPosition(corner(Vertical.TOP))
    }

    fun setNight(night: Boolean) {
        if (night == this.night) return
        this.night = night
        drawMaker()
    }

    /** Null hides it: no limit known, or nobody knows where we are. */
    fun show(limit: SpeedLimit?, over: Boolean) {
        if (limit == this.limit && over == this.over) return
        this.limit = limit
        this.over = over
        limitSign = swap(limitSign, limit?.let { art.speedSign(it, over) }, Vertical.TOP)
        // One taken off stays in the picture until another is drawn again.
        if (limit == null) maker?.setPosition(corner(Vertical.BOTTOM))
    }

    private fun drawMaker() {
        val room = (width - clear.left - clear.right) * ROOM_FOR_MAKER
        maker = swap(maker, art.mapMaker(night, room.toInt()), Vertical.BOTTOM)
    }

    private fun swap(old: BitmapWidget?, picture: Bitmap?, edge: Vertical): BitmapWidget? {
        old?.let { surface.removeWidget(it) }
        return picture?.let { BitmapWidget(it, corner(edge)).also(surface::addWidget) }
    }

    private fun corner(edge: Vertical) = WidgetPosition {
        horizontalAlignment = Horizontal.RIGHT
        verticalAlignment = edge
        offsetX = -clear.right.toFloat() - margin
        offsetY = if (edge == Vertical.TOP) clear.top.toFloat() + margin else -clear.bottom.toFloat() - margin / 2
    }

    private companion object {
        /** Clear of the driver's marker, in the middle. */
        const val ROOM_FOR_MAKER = 0.45
    }
}
