package app.clairix

import app.clairix.TyreSensorDecoder.Model
import app.clairix.TyreSensorDecoder.Reading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The list of tyre sensors heard: one row per sensor, repeats of one message counted once, newest first. */
class TyreSensorReceiverTest {

    private fun reading(id: String, kpa: Double = 230.0, temp: Double? = 21.0, model: Model = Model.TOYOTA_PMV107J) =
        Reading(model, id, kpa, temp)

    @Test
    fun repeatsOfOneMessageCountOnceAndLaterMessagesAddUp() {
        val rx = TyreSensorReceiver()
        rx.note(listOf(reading("079e15a0")), 1_000L)
        // The sensor sends each message several times; the next window hears a copy.
        rx.note(listOf(reading("079e15a0")), 1_300L)
        assertEquals(1, rx.sensors.value.single().messages)
        // A minute later, the next message.
        rx.note(listOf(reading("079e15a0", kpa = 228.0)), 61_000L)
        val s = rx.sensors.value.single()
        assertEquals(2, s.messages)
        assertEquals(228.0, s.pressureKpa, 0.0)
        assertEquals(1_000L, s.firstHeard)
        assertEquals(61_000L, s.lastHeard)
    }

    @Test
    fun theSameIdFromTwoKindsOfSensorIsTwoSensors() {
        val rx = TyreSensorReceiver()
        rx.note(listOf(reading("45bb320f", model = Model.FORD), reading("45bb320f", model = Model.TOYOTA)), 1_000L)
        assertEquals(2, rx.sensors.value.size)
    }

    @Test
    fun theMostRecentlyHeardComesFirst() {
        val rx = TyreSensorReceiver()
        rx.note(listOf(reading("a")), 1_000L)
        rx.note(listOf(reading("b")), 2_000L)
        rx.note(listOf(reading("a")), 9_000L)
        assertEquals(listOf("a", "b"), rx.sensors.value.map { it.id })
    }

    @Test
    fun aTemperatureMarkedInvalidKeepsTheLastValidOne() {
        val rx = TyreSensorReceiver()
        rx.note(listOf(reading("f", temp = 18.0, model = Model.FORD)), 1_000L)
        rx.note(listOf(reading("f", temp = null, model = Model.FORD)), 70_000L)
        assertEquals(18.0, rx.sensors.value.single().temperatureC!!, 0.0)
        val fresh = TyreSensorReceiver().also { it.note(listOf(reading("g", temp = null, model = Model.FORD)), 1L) }
        assertNull(fresh.sensors.value.single().temperatureC)
    }

    @Test
    fun theListKeepsTheMostRecentWhenItIsFull() {
        val rx = TyreSensorReceiver()
        for (n in 0 until TyreSensorReceiver.MAX_SENSORS + 5) rx.note(listOf(reading("id$n")), 1_000L + n)
        val ids = rx.sensors.value.map { it.id }.toSet()
        assertEquals(TyreSensorReceiver.MAX_SENSORS, ids.size)
        assertEquals(false, "id0" in ids)
        assertEquals(true, "id${TyreSensorReceiver.MAX_SENSORS + 4}" in ids)
    }

    @Test
    fun clearForgetsEverything() {
        val rx = TyreSensorReceiver()
        rx.note(listOf(reading("a")), 1_000L)
        rx.clear()
        assertEquals(emptyList<TyreSensorReceiver.Sensor>(), rx.sensors.value)
    }

    @Test
    fun windowsOverlapByMoreThanTheLongestMessage() {
        // A PMV-107J message: about 140 bits of 100 µs.
        val longestMessageBytes = 140 * 100 * TyreSensorReceiver.SAMPLE_RATE / 1_000_000 * 2
        assertEquals(true, TyreSensorReceiver.OVERLAP_BYTES > longestMessageBytes)
        assertEquals(true, TyreSensorReceiver.WINDOW_BYTES > 4 * TyreSensorReceiver.OVERLAP_BYTES)
    }

    @Test
    fun theScreenSaysPressureInBothUnitsAndHowLongAgo() {
        val s = TyreSensorReceiver.Sensor(Model.TOYOTA_PMV107J, "079e15a0", 223.2, 24.0, 0L, 0L, 3)
        assertEquals("223 kPa · 32.4 psi · 24 °C", TyreSensorText.reading(s))
        assertEquals("223 kPa · 32.4 psi", TyreSensorText.reading(s.copy(temperatureC = null)))
        assertEquals("Toyota (Pacific PMV-107J) · heard 3 times · 12 s ago", TyreSensorText.heard(s, 12_500L))
        assertEquals("just now", TyreSensorText.ago(3_000L))
        assertEquals("2 min ago", TyreSensorText.ago(150_000L))
        assertEquals("heard once", TyreSensorText.heard(s.copy(messages = 1), 0L).split(" · ")[1])
    }
}
