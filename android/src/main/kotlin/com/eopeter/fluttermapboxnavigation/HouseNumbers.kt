package com.eopeter.fluttermapboxnavigation

import android.graphics.Color
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.INK
import com.eopeter.fluttermapboxnavigation.MapArt.Companion.TIP
import com.mapbox.geojson.Point
import com.mapbox.maps.LayerPosition
import com.mapbox.maps.Style
import com.mapbox.maps.extension.style.expressions.dsl.generated.get
import com.mapbox.maps.extension.style.expressions.dsl.generated.interpolate
import com.mapbox.maps.extension.style.expressions.generated.Expression
import com.mapbox.maps.extension.style.layers.addLayer
import com.mapbox.maps.extension.style.layers.generated.symbolLayer
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos

/**
 * House numbers on every building, from the street data the base
 * style already carries but does not draw.
 *
 * Three things used to lose numbers:
 *
 * - The lit building is a layer the SDK adds on top of everything
 *   when it finds the building, after this layer: the stop's own
 *   number was under its fill. This layer is kept above it
 *   ([raise]).
 * - Numbers that touch are dropped by the map, and at the zoom the
 *   door view starts at, with 15-point text, the houses of a terrace
 *   were close enough for every other one to go. The text is smaller
 *   further out and has less room kept round it.
 * - Not every building has a number in the map's data at all.
 *
 * The last cannot be fixed from here, so the stop's own number does
 * not rely on this layer: it is drawn apart, and the
 * map's number for the same house is left out so it is not there
 * twice.
 */
internal class HouseNumbers {
    companion object {
        private const val LAYER = "host-house-numbers"

        // The layer the SDK lights the stop's building with.
        const val BUILDING_HIGHLIGHT_LAYER = "mapbox-building-highlight-layer"

        // A house number this close to the stop and the same as its own is
        // the stop's: the host draws that one itself. iOS uses the same.
        private const val OWN_NUMBER_M = 30.0
    }

    // What the layer on the map was built for.
    private var shownKey: String? = null

    /** A new style drops the layer. */
    fun forget() {
        shownKey = null
    }

    fun remove(style: Style) {
        shownKey = null
        if (style.styleLayerExists(LAYER)) style.removeStyleLayer(LAYER)
    }

    /** [own] is the number of the stop at [stop], which is left out. */
    fun draw(style: Style, night: Boolean, own: String, stop: Point?) {
        if (!style.styleSourceExists("composite")) return
        val key = "$night|$own|${stop?.latitude()},${stop?.longitude()}"
        if (style.styleLayerExists(LAYER)) {
            if (key == shownKey) {
                raise(style)
                return
            }
            style.removeStyleLayer(LAYER)
        }
        style.addLayer(
            symbolLayer(LAYER, "composite") {
                sourceLayer("housenum_label")
                minZoom(16.0)
                textField(get { literal("house_num") })
                if (own.isNotEmpty() && stop != null) filter(notTheStopsNumber(own, stop))
                textSize(
                    interpolate {
                        linear()
                        zoom()
                        stop { literal(16.5); literal(12.0) }
                        stop { literal(18.0); literal(16.0) }
                    }
                )
                textPadding(1.0)
                textFont(listOf("DIN Pro Bold", "Arial Unicode MS Bold"))
                textColor(if (night) Color.WHITE else INK)
                textHaloColor(if (night) TIP else Color.WHITE)
                textHaloWidth(2.0)
            }
        )
        shownKey = key
        raise(style)
    }

    /**
     * Every house number but the stop's own: the same number within
     * [OWN_NUMBER_M] of the stop. Further off it is another house's (or
     * the stop's pin is not on its house), and stays.
     */
    private fun notTheStopsNumber(number: String, stop: Point): Expression {
        val dLat = OWN_NUMBER_M / 111_320.0
        val dLng = OWN_NUMBER_M / (111_320.0 * cos(stop.latitude() * PI / 180))
        val s = stop.latitude() - dLat
        val n = stop.latitude() + dLat
        val w = stop.longitude() - dLng
        val e = stop.longitude() + dLng
        val ring = JSONArray(listOf(listOf(w, s), listOf(e, s), listOf(e, n), listOf(w, n), listOf(w, s)).map { JSONArray(it) })
        val polygon = JSONObject().put("type", "Polygon").put("coordinates", JSONArray().put(ring))
        val filter = JSONArray()
            .put("!")
            .put(
                JSONArray().put("all")
                    .put(JSONArray().put("==").put(JSONArray().put("to-string").put(JSONArray().put("get").put("house_num"))).put(number))
                    .put(JSONArray().put("within").put(polygon))
            )
        return Expression.fromRaw(filter.toString())
    }

    /** Puts the house numbers above the lit building, if it is above them. */
    fun raise(style: Style) {
        val ids = style.styleLayers.map { it.id }
        val lit = ids.indexOf(BUILDING_HIGHLIGHT_LAYER)
        val numbers = ids.indexOf(LAYER)
        if (lit < 0 || numbers < 0 || numbers > lit) return
        style.moveStyleLayer(LAYER, LayerPosition(BUILDING_HIGHLIGHT_LAYER, null, null))
    }
}
