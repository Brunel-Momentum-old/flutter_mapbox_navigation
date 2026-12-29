package com.eopeter.fluttermapboxnavigation.car

import com.eopeter.fluttermapboxnavigation.TurnView
import com.eopeter.fluttermapboxnavigation.directionToStop
import com.eopeter.fluttermapboxnavigation.models.Waypoint
import com.eopeter.fluttermapboxnavigation.trip.TripRequest
import com.mapbox.api.directions.v5.models.BannerInstructions
import com.mapbox.api.directions.v5.models.DirectionsRoute
import com.mapbox.api.directions.v5.models.LegStep
import com.mapbox.api.directions.v5.models.StepManeuver
import com.mapbox.geojson.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarTurnsTest {
    private fun maneuver(type: String, modifier: String?, says: String = "", more: String = "") = """
        {"location":[-79.38,43.65],"bearing_before":90,"bearing_after":0,"type":"$type",
         ${modifier?.let { "\"modifier\":\"$it\"," } ?: ""} $more "instruction":"$says"}"""

    private fun step(maneuver: String) = LegStep.fromJson(
        """{"distance":10,"duration":5,"geometry":"","name":"","mode":"driving","weight":1,
            "driving_side":"left","maneuver":$maneuver}"""
    )

    private fun banner(primary: String, sub: String? = null) = BannerInstructions.fromJson(
        """{"distanceAlongGeometry":100,"primary":$primary ${sub?.let { ",\"sub\":$it" } ?: ""}}"""
    )

    private fun words(text: String, type: String, modifier: String?, more: String = "") =
        """{"text":"$text","type":"$type",${modifier?.let { "\"modifier\":\"$it\"," } ?: ""} $more "components":[]}"""

    @Test
    fun `the sentence for the turn and the street for the road`() {
        val turn = CarTurns.next(
            banner(words("King Street West", "turn", "right")),
            step(maneuver("turn", "right", "Turn right onto King Street West.")),
        )
        assertEquals(
            CarDriving.Turn("turn", "right", null, null, "Turn right onto King Street West", "King Street West", "left"),
            turn,
        )
    }

    @Test
    fun `a roundabout has its exit and how far round`() {
        val turn = CarTurns.next(
            banner(words("Main Street", "roundabout", "left", "\"degrees\":270,\"driving_side\":\"right\",")),
            step(maneuver("roundabout", "left", "Take the third exit", "\"exit\":3,")),
        )!!
        assertEquals(270.0, turn.degrees!!, 0.0)
        assertEquals(3, turn.exit)
        assertEquals("right", turn.drivingSide)
    }

    @Test
    fun `arriving never says you have arrived`() {
        fun text(modifier: String?) = CarTurns.next(
            banner(words("You will arrive", "arrive", modifier)),
            step(maneuver("arrive", modifier, "You have arrived at your destination")),
        )!!
        assertEquals("Your stop is on the left", text("left").text)
        assertEquals("Your stop is on the right", text("right").text)
        assertEquals("You arrive at your stop", text("straight").text)
        assertNull(text(null).road)
    }

    @Test
    fun `before the first banner the step will do`() {
        assertEquals("Go left", CarTurns.next(null, step(maneuver("turn", "left", "Go left.")))?.text)
        assertNull(CarTurns.next(null, null))
    }

    @Test
    fun `lanes, or what follows, never both`() {
        val lanes = banner(
            words("A", "turn", "left"),
            """{"text":"","components":[
                {"text":"","type":"lane","directions":["left","straight"],"active":true,"active_direction":"left"},
                {"text":"","type":"lane","directions":["straight"],"active":false}]}""",
        )
        assertEquals(
            listOf(CarDriving.Lane(listOf("left", "straight"), "left"), CarDriving.Lane(listOf("straight"), null)),
            CarTurns.lanes(lanes),
        )
        assertNull(CarTurns.then(lanes))

        val then = banner(words("A", "turn", "left"), words("Queen Street", "turn", "right"))
        assertEquals(emptyList<CarDriving.Lane>(), CarTurns.lanes(then))
        assertEquals("Queen Street", CarTurns.then(then)?.road)
        assertEquals("right", CarTurns.then(then)?.modifier)
        assertNull(CarTurns.then(banner(words("A", "turn", "left"))))
    }

    @Test
    fun `the stop on the way, counted from the end`() {
        val request = TripRequest(
            listOf("Start", "Coffee", "Stop").map { Waypoint(it, -79.0, 43.0, false) }, destinationName = "Stop",
        )
        assertEquals("Coffee", CarTurns.via(request, legsLeft = 1))
        assertNull(CarTurns.via(request, legsLeft = 0))
        assertNull(CarTurns.via(request, legsLeft = 2))
        assertNull(CarTurns.via(null, legsLeft = 1))
    }

    @Test
    fun `no signal after fifteen seconds, back within five`() {
        val gps = CarGps()
        gps.update(14.0)
        assertFalse(gps.lost)
        gps.update(16.0)
        assertTrue(gps.lost)
        gps.update(6.0)
        assertTrue(gps.lost)
        gps.update(1.0)
        assertFalse(gps.lost)
    }

    @Test
    fun `the door comes up near the stop and holds round the block`() {
        val door = CarDoor()
        door.update(100.0, finalLeg = false)
        assertFalse(door.isOn)
        door.update(151.0, finalLeg = true)
        assertFalse(door.isOn)
        door.update(149.0, finalLeg = true)
        assertTrue(door.isOn)
        door.update(240.0, finalLeg = true)
        assertTrue(door.isOn)
        door.update(251.0, finalLeg = true)
        assertFalse(door.isOn)
        assertEquals(18.6, CarDoor.zoom(2.0, 300.0, 43.6), 0.0)
        assertEquals(17.0, CarDoor.zoom(400.0, 300.0, 43.6), 0.0)
        assertTrue(CarDoor.zoom(60.0, 200.0, 43.6) in 17.0..18.6)
    }

    @Test
    fun `a crossing at a turn has one light`() {
        fun crossing(lng: Double, what: String) =
            """{"location":[$lng,43.65],"bearings":[0],"entry":[true],$what}"""
        fun step(vararg crossings: String) =
            """{"distance":1,"duration":1,"geometry":"","mode":"driving","weight":1,"maneuver":${maneuver("turn", "left")},
                "intersections":[${crossings.joinToString(",")}]}"""
        val light = crossing(-79.1, "\"traffic_signal\":true")
        val stop = crossing(-79.2, "\"stop_sign\":true")
        val route = DirectionsRoute.fromJson(
            """{"distance":1,"duration":1,"legs":[{"steps":[
                ${step(crossing(-79.0, "\"in\":0"), light)}, ${step(light, stop)}]}]}"""
        )
        assertEquals(
            listOf(
                CarRoadSigns.Sign(CarRoadSigns.Kind.LIGHT, Point.fromLngLat(-79.1, 43.65)),
                CarRoadSigns.Sign(CarRoadSigns.Kind.STOP, Point.fromLngLat(-79.2, 43.65)),
            ),
            CarRoadSigns.along(route),
        )
        assertEquals(emptyList<CarRoadSigns.Sign>(), CarRoadSigns.along(null))
    }

    @Test
    fun `the pin points at the stop`() {
        val right = StepManeuver.fromJson(maneuver("arrive", "right"))
        // Heading east with the stop on the right: south.
        assertEquals(180.0, directionToStop(right, null)!!, 0.0)
        assertEquals(0.0, directionToStop(StepManeuver.fromJson(maneuver("arrive", "left")), null)!!, 0.0)
        assertEquals(0.0, directionToStop(right, Point.fromLngLat(-79.38, 43.651))!!, 0.1)
        assertNull(directionToStop(StepManeuver.fromJson(maneuver("arrive", null)), null))
    }

    @Test
    fun `the turn camera comes up for a choice and holds past it`() {
        val far = TurnView.next(TurnView.State(), 1, true, 301.0, 500.0)
        assertFalse(far.topDown)
        val near = TurnView.next(far, 1, true, 299.0, 500.0)
        assertTrue(near.topDown)
        assertTrue(TurnView.next(near, 2, false, 900.0, 10.0).topDown)
        assertFalse(TurnView.next(near, 2, false, 900.0, 41.0).topDown)
    }
}
