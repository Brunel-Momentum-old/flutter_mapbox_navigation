package com.eopeter.fluttermapboxnavigation.car

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max

/**
 * Coming up to the stop: on inside 150 m of road, off again past 250 m, so
 * a driver going round the block does not flip it. The phone's own rule.
 */
internal class CarDoor {
    var isOn = false
        private set

    fun update(metresLeft: Double, finalLeg: Boolean) {
        isOn = finalLeg && metresLeft <= if (isOn) LEAVE else ENTER
    }

    companion object {
        private const val ENTER = 150.0
        private const val LEAVE = 250.0
        private const val FARTHEST = 17.0
        private const val CLOSEST = 18.6

        /**
         * As close as keeps the stop on the [height] dp of map ahead of the
         * driver, but never so far out that one house cannot be told from
         * the next: further away than that it comes into view on the way.
         */
        fun zoom(metres: Double, height: Double, latitude: Double): Double {
            val metresPerDp = (metres + 8) / max(height, 1.0)
            val fitted = ln(78271.484 * cos(latitude * PI / 180) / max(metresPerDp, 0.01)) / ln(2.0)
            return fitted.coerceIn(FARTHEST, CLOSEST)
        }
    }
}
