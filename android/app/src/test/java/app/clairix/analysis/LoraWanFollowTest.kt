package app.clairix.analysis

import app.clairix.comms.lora.LoraWanHeader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When a LoRaWAN device heard by tracker sweeps counts as moving with you: never on
 * one sighting, never from one place, never on a weak signal, and never across a
 * frame counter that breaks.
 */
class LoraWanFollowTest {

    private val t0 = 1_793_450_117_000L
    private val min = 60_000L

    private fun up(fCnt: Int, devAddr: Int = 0x26011ABC, type: LoraWanHeader.MType = LoraWanHeader.MType.UNCONFIRMED_UP) =
        LoraWanHeader.Data(type, devAddr, adr = true, ack = false, bit6 = false, fOptsLen = 0, fCnt = fCnt)

    /** A fix [km] kilometres north of a start point, taken at [at]. */
    private fun fix(km: Double, at: Long) = Fix(51.5 + km / 111.2, -0.12, 10f, at, 8f)

    private fun seen(
        f: LoraWanFollow,
        h: LoraWanHeader,
        sweep: Int,
        at: Long,
        km: Double? = null,
        odometerM: Double = 0.0,
        rssi: Int = -65,
    ) = f.observe(LoraWanFollow.Sighting(h, sweep, rssi, 868_100_000L, 9, at, km?.let { fix(it, at) }, odometerM))

    /** Three sweeps, 15 minutes and 2 km apart, the phone driving between them; two frames a sweep. */
    private fun ride(f: LoraWanFollow, rssi: Int = -65, kmPerSweep: Double = 2.0, odometerPerSweep: Double = 2100.0): List<LoraWanFollow.Observation?> {
        val out = ArrayList<LoraWanFollow.Observation?>()
        var fCnt = 7
        for (i in 0 until 3) {
            val at = t0 + i * 15 * min
            out += seen(f, up(fCnt++), i + 1, at, i * kmPerSweep, i * odometerPerSweep, rssi)
            out += seen(f, up(fCnt++), i + 1, at + 2 * min, i * kmPerSweep, i * odometerPerSweep, rssi)
        }
        return out
    }

    @Test
    fun oneSightingNeverAlarms() {
        val f = LoraWanFollow()
        val o = seen(f, up(1), 1, t0, km = 0.0, rssi = -40)!!
        assertEquals(LoraWanFollow.Verdict.ONCE, o.device.verdict)
        assertFalse(o.becameCandidate)
    }

    @Test
    fun aDeviceHeardStronglyAtPlacesFarApartAcrossSweepsIsACandidateOnce() {
        val f = LoraWanFollow()
        val obs = ride(f)
        assertEquals(1, obs.count { it?.becameCandidate == true })
        val d = f.snapshot().single()
        assertEquals(LoraWanFollow.Verdict.CANDIDATE, d.verdict)
        assertEquals(3, d.sweeps)
        assertEquals(6, d.sightings)
        assertTrue(d.spanM >= LORA_FOLLOW_M)
        assertEquals(true, d.fCntSteady)
        assertEquals("NetID 0x000013", d.network)
        assertTrue(d.score >= 70)
    }

    @Test
    fun aDeviceHeardOnlyFromOnePlaceIsFixedNearby() {
        val f = LoraWanFollow()
        ride(f, kmPerSweep = 0.0, odometerPerSweep = 0.0)
        val d = f.snapshot().single()
        assertEquals(LoraWanFollow.Verdict.ONE_PLACE, d.verdict)
        assertEquals(1, d.places)
    }

    @Test
    fun weakSignalsPlaceNothing() {
        // A meter heard faintly from both ends of town has not moved.
        val f = LoraWanFollow()
        assertTrue(ride(f, rssi = LORA_STRONG_RSSI_DBM - 1).none { it?.becameCandidate == true })
        assertEquals(0, f.snapshot().single().places)
    }

    @Test
    fun placesThePhoneDidNotTravelBetweenDoNotCount() {
        // A position that jumps 2 km while the odometer stands still is the position source, not a journey.
        val f = LoraWanFollow()
        assertTrue(ride(f, odometerPerSweep = 0.0).none { it?.becameCandidate == true })
    }

    @Test
    fun oneSweepIsNotEnoughHoweverFarItSpans() {
        val f = LoraWanFollow()
        var fCnt = 1
        for (i in 0 until 6) seen(f, up(fCnt++), 1, t0 + i * 3 * min, i * 1.0, i * 1100.0)
        val d = f.snapshot().single()
        assertEquals(1, d.sweeps)
        assertTrue(d.verdict != LoraWanFollow.Verdict.CANDIDATE)
    }

    @Test
    fun aRepeatOfTheSameFrameCountsOnce() {
        val f = LoraWanFollow()
        assertNotNull(seen(f, up(5), 1, t0))
        assertNull(seen(f, up(5), 1, t0 + 2000))
        assertEquals(1, f.snapshot().single().sightings)
        // The same counter long after is a new frame (a device that rebooted, say), counted again.
        assertNotNull(seen(f, up(5), 2, t0 + LORA_REPEAT_MS + 1))
    }

    @Test
    fun aCounterThatFallsBackOrLeapsStartsTheEvidenceOver() {
        val f = LoraWanFollow()
        seen(f, up(100), 1, t0)
        seen(f, up(101), 1, t0 + min)
        // Backwards: a rejoin, or another device on the same DevAddr.
        seen(f, up(3), 2, t0 + 20 * min)
        var d = f.snapshot().single()
        assertEquals(1, d.restarts)
        assertEquals(1, d.sightings)
        assertEquals(false, d.fCntSteady)
        // Forward, but more frames than a minute allows.
        seen(f, up(3 + 500), 2, t0 + 21 * min)
        d = f.snapshot().single()
        assertEquals(2, d.restarts)
    }

    @Test
    fun theCounterWrapsAt16Bits() {
        val f = LoraWanFollow()
        seen(f, up(0xFFFF), 1, t0)
        seen(f, up(0x0000), 1, t0 + min)
        val d = f.snapshot().single()
        assertEquals(0, d.restarts)
        assertEquals(true, d.fCntSteady)
    }

    @Test
    fun downlinksAndCutShortFramesNameNoDevice() {
        val f = LoraWanFollow()
        assertNull(seen(f, up(1, type = LoraWanHeader.MType.UNCONFIRMED_DOWN), 1, t0))
        assertNull(seen(f, LoraWanHeader.Other(LoraWanHeader.MType.UNCONFIRMED_UP), 1, t0))
        assertTrue(f.snapshot().isEmpty())
    }

    @Test
    fun joinRequestsAreFollowedByTheirEuisWithoutACounter() {
        val f = LoraWanFollow()
        val join = LoraWanHeader.JoinRequest(joinEui = 0x70B3D57ED0000001L, devEuiLow = 0x04A30B001C0530L)
        for (i in 0 until 3) {
            val at = t0 + i * 15 * min
            seen(f, join, i + 1, at, i * 2.0, i * 2100.0)
        }
        val d = f.snapshot().single()
        assertEquals(LoraWanFollow.IdKind.JOIN_EUI, d.kind)
        assertEquals("70B3D57ED0000001 / ??04A30B001C0530", d.label)
        assertNull(d.fCntSteady)
        assertEquals(LoraWanFollow.Verdict.CANDIDATE, d.verdict)
    }

    @Test
    fun theWorstComesFirstAndClearForgets() {
        val f = LoraWanFollow()
        seen(f, up(1, devAddr = 0x01020304), 1, t0)
        ride(f)
        assertEquals("26011ABC", f.snapshot().first().label)
        assertTrue(f.snapshot()[1].experimentalNetwork)
        f.clear()
        assertTrue(f.snapshot().isEmpty())
    }
}
