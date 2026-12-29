package com.eopeter.fluttermapboxnavigation.trip

import com.mapbox.api.directions.v5.DirectionsCriteria
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TripRequestTest {
    private fun stop(order: Int, name: String?, latitude: Any? = 43.6, longitude: Any? = -79.4, silent: Boolean = false) =
        mapOf("Order" to order, "Name" to name, "Latitude" to latitude, "Longitude" to longitude, "IsSilent" to silent)

    private fun stops(count: Int) = (0 until count).associateWith { stop(it, "Stop $it") }

    @Test
    fun `what is left out gets a page's defaults`() {
        val request = TripRequest.from(mapOf("wayPoints" to stops(2)))!!
        assertEquals("drivingWithTraffic", request.mode)
        assertEquals(DirectionsCriteria.PROFILE_DRIVING_TRAFFIC, request.profile)
        assertTrue(request.metric)
        assertEquals("en", request.language)
        assertTrue(request.alternatives)
        assertNull(request.allowsUTurnAtWaypoints)
        assertFalse(request.simulatesRoute)
        assertEquals(120.0, request.fasterRouteMinimumSaving, 0.0)
        assertNull(request.destinationId)
        assertEquals("Stop 1", request.destinationName)
    }

    @Test
    fun `everything sent is read`() {
        val request = TripRequest.from(
            mapOf(
                "wayPoints" to stops(2), "destinationId" to "stop-9", "destinationName" to "Sam",
                "mode" to "walking", "units" to "imperial", "language" to "fr", "alternatives" to false,
                "allowsUTurnAtWayPoints" to true, "simulateRoute" to true, "fasterRouteMinimumSaving" to 90,
            )
        )!!
        assertEquals("stop-9", request.destinationId)
        assertEquals("Sam", request.destinationName)
        assertEquals(DirectionsCriteria.PROFILE_WALKING, request.profile)
        assertFalse(request.metric)
        assertEquals("fr", request.language)
        assertFalse(request.alternatives)
        assertEquals(true, request.allowsUTurnAtWaypoints)
        assertTrue(request.simulatesRoute)
        assertEquals(90.0, request.fasterRouteMinimumSaving, 0.0)
    }

    @Test
    fun `stops go in their order, unless the host has ordered them`() {
        val shuffled = linkedMapOf(0 to stop(2, "c"), 1 to stop(0, "a"), 2 to stop(1, "b", silent = true))
        val request = TripRequest.from(mapOf("wayPoints" to shuffled))!!
        assertEquals(listOf("a", "b", "c"), request.waypoints.map { it.name })
        assertEquals(listOf(false, true, false), request.waypoints.map { it.isSilent })
        val kept = TripRequest.from(mapOf("wayPoints" to shuffled, "isOptimized" to true))!!
        assertEquals(listOf("c", "a", "b"), kept.waypoints.map { it.name })
    }

    @Test
    fun `more than three stops leave the traffic profile, unless it is asked for`() {
        assertEquals("drivingWithTraffic", TripRequest.from(mapOf("wayPoints" to stops(3)))!!.mode)
        assertEquals("driving", TripRequest.from(mapOf("wayPoints" to stops(4)))!!.mode)
        assertEquals(
            "drivingWithTraffic",
            TripRequest.from(mapOf("wayPoints" to stops(4), "mode" to "drivingWithTraffic"))!!.mode,
        )
    }

    @Test
    fun `one unusable stop spoils the request`() {
        assertNull(TripRequest.from(null))
        assertNull(TripRequest.from(emptyMap<String, Any>()))
        assertNull(TripRequest.from(mapOf("wayPoints" to mapOf(0 to stop(0, "a"), 1 to stop(1, null)))))
        assertNull(TripRequest.from(mapOf("wayPoints" to mapOf(0 to stop(0, "a"), 1 to stop(1, "b", latitude = "43")))))
        assertNull(TripRequest.from(mapOf("wayPoints" to mapOf(0 to stop(0, "a"), 1 to "b"))))
    }

    @Test
    fun `whole numbers are coordinates too`() {
        val request = TripRequest.from(mapOf("wayPoints" to mapOf(0 to stop(0, "a", 43, -79), 1 to stop(1, "b"))))!!
        assertEquals(43.0, request.waypoints.first().point.latitude(), 0.0)
        assertEquals(-79.0, request.waypoints.first().point.longitude(), 0.0)
    }
}
