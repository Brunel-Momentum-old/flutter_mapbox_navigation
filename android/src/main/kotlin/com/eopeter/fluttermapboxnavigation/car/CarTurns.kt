package com.eopeter.fluttermapboxnavigation.car

import com.eopeter.fluttermapboxnavigation.car.CarDriving.Lane
import com.eopeter.fluttermapboxnavigation.car.CarDriving.Turn
import com.eopeter.fluttermapboxnavigation.trip.TripRequest
import com.mapbox.api.directions.v5.models.BannerInstructions
import com.mapbox.api.directions.v5.models.LegStep

/** The next turn and what goes with it, from the directions. */
internal object CarTurns {
    private const val ARRIVE = "arrive"
    private const val LANE = "lane"

    fun next(banner: BannerInstructions?, upcoming: LegStep?): Turn? {
        val primary = banner?.primary()
        val maneuver = upcoming?.maneuver()
        val type = primary?.type() ?: maneuver?.type() ?: return null
        val modifier = primary?.modifier() ?: maneuver?.modifier()
        val road = primary?.text()?.takeIf { it.isNotBlank() && type != ARRIVE }
        // The spoken sentence ("Turn right onto King Street West"); the
        // banner's own words are only the street.
        val text = if (type == ARRIVE) arrival(modifier) else sentence(maneuver?.instruction()) ?: road ?: return null
        return Turn(
            type = type,
            modifier = modifier,
            degrees = primary?.degrees(),
            exit = maneuver?.exit(),
            text = text,
            road = road,
            drivingSide = primary?.drivingSide() ?: upcoming?.drivingSide() ?: "right",
        )
    }

    /** What follows at once, when the lanes do not take its place. */
    fun then(banner: BannerInstructions?): Turn? {
        val below = banner?.sub() ?: return null
        if (hasLanes(banner)) return null
        val type = below.type() ?: return null
        val road = below.text().takeIf { it.isNotBlank() && type != ARRIVE }
        return Turn(
            type = type,
            modifier = below.modifier(),
            degrees = below.degrees(),
            exit = null,
            text = if (type == ARRIVE) arrival(below.modifier()) else road.orEmpty(),
            road = road,
            drivingSide = below.drivingSide() ?: banner.primary().drivingSide() ?: "right",
        )
    }

    fun lanes(banner: BannerInstructions?): List<Lane> =
        banner?.sub()?.components().orEmpty().filter { it.type() == LANE }.map {
            Lane(it.directions().orEmpty(), if (it.active() == true) it.activeDirection() else null)
        }

    private fun hasLanes(banner: BannerInstructions) =
        banner.sub()?.components().orEmpty().any { it.type() == LANE }

    private fun sentence(instruction: String?) = instruction?.trim(' ', '.', '\n')?.takeIf { it.isNotEmpty() }

    /** The SDK's own sentence says "you have arrived" the whole way there. */
    private fun arrival(modifier: String?) = when {
        modifier?.endsWith("left") == true -> "Your stop is on the left"
        modifier?.endsWith("right") == true -> "Your stop is on the right"
        else -> "You arrive at your stop"
    }

    /**
     * The stop on the way that comes first, with [legsLeft] more after the
     * one being driven. Counted from the end: a re-route leaves out what is
     * behind the driver.
     */
    fun via(request: TripRequest?, legsLeft: Int): String? {
        val points = request?.waypoints ?: return null
        if (legsLeft <= 0 || points.size <= legsLeft + 1) return null
        return points[points.size - 1 - legsLeft].name
    }
}

/** Whether the phone knows where it is. The same limits as the phone's page. */
internal class CarGps {
    var lost = false
        private set

    /** [age]: how many seconds old the phone's last real fix is. */
    fun update(age: Double) {
        lost = age > if (lost) BACK_WITHIN else LOST_AFTER
    }

    private companion object {
        const val LOST_AFTER = 15.0
        const val BACK_WITHIN = 5.0
    }
}
