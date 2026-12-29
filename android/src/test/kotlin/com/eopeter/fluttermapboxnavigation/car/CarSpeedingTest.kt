package com.eopeter.fluttermapboxnavigation.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarSpeedingTest {
    private val fifty = SpeedLimit(50, metric = true)
    private val speeding = CarSpeeding()

    private fun at(second: Int, kmph: Double, limit: SpeedLimit? = fifty, talking: Boolean = false) =
        speeding.update(kmph / 3.6, limit, talking, second.toDouble())

    /** The seconds the beep plays at, one update a second. */
    private fun beeps(seconds: IntRange, kmph: Double, limit: SpeedLimit? = fifty) =
        seconds.filter { at(it, kmph, limit) }

    @Test
    fun `red from a little over until back at the limit`() {
        at(0, 52.0)
        assertFalse(speeding.isOver)
        at(1, 53.5)
        assertTrue(speeding.isOver)
        at(2, 51.0)
        assertTrue(speeding.isOver)
        at(3, 49.9)
        assertFalse(speeding.isOver)
    }

    @Test
    fun `beeps once after three seconds well over`() {
        assertEquals(listOf(3), beeps(0..200, 61.0))
    }

    @Test
    fun `not for a moment over`() {
        assertFalse(at(0, 61.0))
        assertFalse(at(2, 61.0))
        assertFalse(at(3, 55.0))
        assertFalse(at(4, 61.0))
        assertFalse(at(6, 61.0))
        assertTrue(at(7, 61.0))
    }

    @Test
    fun `again only after slowing down and a minute`() {
        assertEquals(listOf(3), beeps(0..10, 61.0))
        at(11, 45.0)
        assertEquals(listOf(63), beeps(12..100, 61.0))
    }

    @Test
    fun `time to slow down when the limit drops`() {
        at(0, 61.0, SpeedLimit(80, metric = true))
        assertEquals(listOf(9), beeps(1..20, 61.0))
    }

    @Test
    fun `waits for the directions`() {
        for (second in 0..5) assertFalse(at(second, 61.0, talking = true))
        assertTrue(at(6, 61.0))
    }

    @Test
    fun `quiet with no limit, no speed or switched off`() {
        assertEquals(emptyList<Int>(), beeps(0..10, 90.0, limit = null))
        assertFalse(speeding.update(null, fifty, false, 20.0))
        assertFalse(speeding.isOver)
        speeding.settings = CarSpeeding.Settings(on = false)
        assertEquals(emptyList<Int>(), beeps(30..40, 90.0))
        assertFalse(speeding.isOver)
        speeding.settings = CarSpeeding.Settings(beep = false)
        assertEquals(emptyList<Int>(), beeps(50..60, 90.0))
        assertTrue(speeding.isOver)
    }

    @Test
    fun `the driver's own values`() {
        val own = CarSpeeding.Settings.from(
            mapOf("on" to true, "redOver" to 6, "beepOver" to 20.0, "beepAfter" to 1, "beepEvery" to 30)
        )
        assertEquals(CarSpeeding.Settings(true, 6.0, true, 20.0, 1.0, 30.0), own)
        assertEquals(CarSpeeding.Settings(), CarSpeeding.Settings.from(null))
        assertFalse(CarSpeeding.Settings.from(mapOf("beep" to false)).beep)
    }

    @Test
    fun `limits in the unit on the sign`() {
        assertEquals(SpeedLimit(50, metric = true), SpeedLimit.of(50, metric = true))
        assertEquals(SpeedLimit(30, metric = false), SpeedLimit.of(48, metric = false))
        assertNull(SpeedLimit.of(null, metric = true))
        assertNull(SpeedLimit.of(0, metric = true))
        // 30 mph is 48.3 km/h: 50 is not yet a little over.
        val mph = SpeedLimit(30, metric = false)
        at(0, 50.0, mph)
        assertFalse(speeding.isOver)
        at(1, 52.0, mph)
        assertTrue(speeding.isOver)
    }

    @Test
    fun `three notes and quiet round them`() {
        val notes = CarSpeedSound.notes
        assertEquals(1.3, notes.size / 22_050.0, 0.01)
        assertTrue(notes.take(8000).all { it.toInt() == 0 })
        assertTrue(notes.maxOf { it.toInt() } > 30_000)
        assertEquals(0, notes.last().toInt())
    }
}
