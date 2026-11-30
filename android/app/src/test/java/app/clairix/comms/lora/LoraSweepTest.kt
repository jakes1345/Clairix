package app.clairix.comms.lora

import app.clairix.analysis.Fix
import app.clairix.analysis.LoraWanFollow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tracker sweep's contract (docs/LORA-SWEEP.md) byte for byte, the LoRaWAN
 * header fields read from what the radio reports, and the sweep's states.
 */
class LoraSweepTest {

    private val now = 1_793_450_117_000L

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun status(state: Int, reason: Int, region: Int = 1, left: Int = 300, plan: Int = 32) =
        bytes(1, 16, state, reason, region, left and 0xFF, left ushr 8, plan)

    private fun frame(header: ByteArray, freq: Long = 904_300_000L, sf: Int = 7, bw: Int = 125, rssi: Int = -71, snrQ4: Int = 30, crc: Int = 1): ByteArray {
        val fixed = bytes(
            1, 17,
            (freq and 0xFF).toInt(), ((freq shr 8) and 0xFF).toInt(), ((freq shr 16) and 0xFF).toInt(), ((freq shr 24) and 0xFF).toInt(),
            sf, bw and 0xFF, bw ushr 8, rssi and 0xFF, (rssi shr 8) and 0xFF, snrQ4, crc, header.size,
        )
        return fixed + header
    }

    /** An unconfirmed uplink from DevAddr 0x26011ABC, FCtrl ADR, FCnt [fCnt]. */
    private fun uplink(fCnt: Int, devAddr: Int = 0x26011ABC, mhdr: Int = 0x40) = bytes(
        mhdr, devAddr and 0xFF, (devAddr ushr 8) and 0xFF, (devAddr ushr 16) and 0xFF, devAddr ushr 24,
        0x80, fCnt and 0xFF, (fCnt ushr 8) and 0xFF, 0x01, 0xAA, 0xBB,
    )

    // ── Phone -> radio ───────────────────────────────────────────────────

    @Test
    fun startAndStopAreTheContractsBytes() {
        assertArrayEquals(bytes(1, 1, 0x2C, 0x01, 0), LoraSweepProto.start(300))
        assertArrayEquals(bytes(1, 1, 0x08, 0x07, 1), LoraSweepProto.start(1800, includeDownlink = true))
        assertArrayEquals(bytes(1, 1, 30, 0, 0), LoraSweepProto.start(30))
        assertArrayEquals(bytes(1, 2), LoraSweepProto.stop())
    }

    @Test
    fun startRefusesADurationOutsideTheContract() {
        for (s in listOf(0, 29, 1801, 65535)) {
            assertThrows(IllegalArgumentException::class.java) { LoraSweepProto.start(s) }
        }
    }

    @Test
    fun aSweepRequestGoesToTheRadiosOwnNodeOnPort401() {
        val got = MeshtasticProto.toNode(0x0A0B0C0D, LoraSweepProto.stop(), MeshtasticProto.CLAIRIX_SWEEP_PORT, packetId = 0x01020304)
        val data = bytes(0x08, 0x91, 0x03, 0x12, 0x02, 0x01, 0x02) // portnum=401, payload = STOP
        val packet = bytes(0x15, 0x0D, 0x0C, 0x0B, 0x0A) + // to (fixed32)
            bytes(0x22, data.size) + data + // decoded
            bytes(0x35, 0x04, 0x03, 0x02, 0x01) // id; no hop_limit, no want_ack
        assertArrayEquals(bytes(0x0A, packet.size) + packet, got)
        assertEquals(401, MeshtasticProto.CLAIRIX_SWEEP_PORT)
    }

    @Test
    fun aSweepRequestNeedsANodeNumber() {
        for (to in listOf(0, MeshtasticProto.BROADCAST)) {
            assertThrows(IllegalArgumentException::class.java) { MeshtasticProto.toNode(to, LoraSweepProto.stop(), 401, 1) }
        }
    }

    @Test
    fun theRadiosAnswerIsRoutedByPortFromFromRadio() {
        // FromRadio{packet{from=0x0A0B0C0D, decoded{portnum=401, payload=STATUS}}}
        val payload = status(1, 0)
        val data = bytes(0x08, 0x91, 0x03, 0x12, payload.size) + payload
        val packet = bytes(0x0D, 0x0D, 0x0C, 0x0B, 0x0A) + bytes(0x22, data.size) + data
        val fr = MeshtasticProto.parseFromRadio(bytes(0x12, packet.size) + packet) as MeshtasticProto.FromRadio.Packet
        assertEquals(401, fr.port)
        assertEquals(0x0A0B0C0D, fr.from)
        assertEquals(LoraSweepProto.Status(LoraSweepProto.State.SWEEPING, LoraSweepProto.Reason.OK, 1, 300, 32), LoraSweepProto.parse(fr.payload))
    }

    // ── Radio -> phone ───────────────────────────────────────────────────

    @Test
    fun statusIsReadFieldByField() {
        assertEquals(
            LoraSweepProto.Status(LoraSweepProto.State.REFUSED, LoraSweepProto.Reason.REGION_NOT_SUPPORTED, 3, 0x0102, 0),
            LoraSweepProto.parse(bytes(1, 16, 2, 1, 3, 0x02, 0x01, 0)),
        )
        assertEquals(LoraSweepProto.Reason.STOPPED_BY_PHONE, (LoraSweepProto.parse(status(0, 5)) as LoraSweepProto.Status).reason)
    }

    @Test
    fun frameIsReadFieldByField() {
        val header = uplink(42)
        val f = LoraSweepProto.parse(frame(header, freq = 868_100_000L, sf = 12, bw = 125, rssi = -120, snrQ4 = -38)) as LoraSweepProto.Frame
        assertEquals(868_100_000L, f.freqHz)
        assertEquals(12, f.sf)
        assertEquals(125, f.bwKhz)
        assertEquals(-120, f.rssiDbm)
        assertEquals(-9.5, f.snrDb, 0.0)
        assertTrue(f.crcOk)
        assertArrayEquals(header, f.header)
        // A frequency above 2^31 Hz is still read unsigned, and an empty header is allowed.
        val big = LoraSweepProto.parse(frame(ByteArray(0), freq = 0xF0000000L, bw = 500, crc = 0)) as LoraSweepProto.Frame
        assertEquals(0xF0000000L, big.freqHz)
        assertFalse(big.crcOk)
        assertEquals(0, big.header.size)
    }

    @Test
    fun anythingOutsideTheContractIsRefused() {
        val good = frame(uplink(1))
        val bad = listOf(
            ByteArray(0), bytes(1), bytes(2, 16, 1, 0, 1, 0, 0, 0), // wrong version
            bytes(1, 1, 0x2C, 0x01, 0), bytes(1, 2), // the phone's own messages echoed back
            bytes(1, 99, 0, 0),
            status(1, 0).copyOf(7), status(1, 0) + bytes(0), // STATUS length
            status(3, 0), status(0, 6), // state, reason out of range
            good.copyOf(good.size - 1), good + bytes(0), // FRAME length disagrees with len
            frame(ByteArray(17)), // more than 16 header bytes
            frame(uplink(1), sf = 6), frame(uplink(1), sf = 13), frame(uplink(1), bw = 200), frame(uplink(1), crc = 2),
            frame(uplink(1), freq = 0),
        )
        for (b in bad) assertNull(b.joinToString(","), LoraSweepProto.parse(b))
    }

    // ── LoRaWAN headers ──────────────────────────────────────────────────

    @Test
    fun aDataUplinkGivesItsDevAddrBigEndianAndItsCounter() {
        val h = LoraWanHeader.parse(uplink(0x1234)) as LoraWanHeader.Data
        assertEquals(LoraWanHeader.MType.UNCONFIRMED_UP, h.mType)
        assertEquals("26011ABC", h.devAddrHex)
        assertEquals(0x1234, h.fCnt)
        assertTrue(h.adr)
        assertFalse(h.ack)
        assertEquals(0, h.fOptsLen)
        assertEquals("NetID 0x000013", h.netId.label)
        val confirmed = LoraWanHeader.parse(uplink(1, mhdr = 0x80)) as LoraWanHeader.Data
        assertEquals(LoraWanHeader.MType.CONFIRMED_UP, confirmed.mType)
        assertEquals(LoraWanHeader.MType.UNCONFIRMED_DOWN, LoraWanHeader.parse(uplink(1, mhdr = 0x60))!!.mType)
    }

    @Test
    fun aJoinRequestGivesItsJoinEuiAndAllButTheTopByteOfItsDevEui() {
        // MHDR 0x00, JoinEUI 70B3D57ED0000001 (LE), DevEUI 0004A30B001C0530 (LE): the 16th byte reaches the DevEUI's seventh.
        val joinEui = bytes(0x01, 0x00, 0x00, 0xD0, 0x7E, 0xD5, 0xB3, 0x70)
        val devEui = bytes(0x30, 0x05, 0x1C, 0x00, 0x0B, 0xA3, 0x04, 0x00)
        val h = LoraWanHeader.parse((bytes(0x00) + joinEui + devEui).copyOf(16)) as LoraWanHeader.JoinRequest
        assertEquals("70B3D57ED0000001", h.joinEuiHex)
        assertEquals("??04A30B001C0530", h.devEuiHex)
        // Cut short: the type only.
        assertEquals(LoraWanHeader.Other(LoraWanHeader.MType.JOIN_REQUEST), LoraWanHeader.parse(bytes(0x00, 1, 2, 3)))
    }

    @Test
    fun aRejoinRequestOfType0GivesTheWholeDevEui() {
        val h = LoraWanHeader.parse(bytes(0xC0, 0x00, 0x13, 0x00, 0x00, 0x30, 0x05, 0x1C, 0x00, 0x0B, 0xA3, 0x04, 0x00, 0x01)) as LoraWanHeader.RejoinRequest
        assertEquals("0004A30B001C0530", h.devEuiHex)
        assertEquals(LoraWanHeader.Other(LoraWanHeader.MType.REJOIN_REQUEST), LoraWanHeader.parse(bytes(0xC0, 0x01) + ByteArray(14)))
    }

    @Test
    fun notLoraWanR1IsNull() {
        assertNull(LoraWanHeader.parse(ByteArray(0)))
        assertNull(LoraWanHeader.parse(uplink(1, mhdr = 0x41))) // Major 1
        assertEquals(LoraWanHeader.Other(LoraWanHeader.MType.PROPRIETARY), LoraWanHeader.parse(bytes(0xE0, 1, 2)))
        assertEquals(LoraWanHeader.Other(LoraWanHeader.MType.UNCONFIRMED_UP), LoraWanHeader.parse(uplink(1).copyOf(7)))
    }

    @Test
    fun theNetIdComesFromTheDevAddrPrefixPerBackendInterfaces() {
        // Vectors as ChirpStack's lrwn crate tests them (NetID -> DevAddr prefix).
        fun at(devAddr: Long) = NetIdInfo.of(devAddr.toInt())
        assertEquals(NetIdInfo(0, 0x2D, 6), at(0x5A000000))
        assertEquals(NetIdInfo(2, 0x16D, 9), at(0xD6D00000))
        assertEquals(NetIdInfo(3, 0x36D, 11), at(0xE6DA0000))
        assertEquals(NetIdInfo(7, 0xDB6D, 17), at(0xFE6DB680))
        assertEquals(0x40016D, at(0xD6D00000).netId)
        assertNull(at(0xE6DA0000).netId)
        assertEquals("NetID type 3, NwkID 0x36D", at(0xE6DA0000).label)
        assertEquals("NetID 0x000001", at(0x02345678).label)
        assertTrue(at(0x01234567).experimental)
        assertTrue(at(0x03FFFFFF).experimental)
        assertFalse(at(0x26011ABC).experimental)
    }

    // ── The sweep ────────────────────────────────────────────────────────

    @Test
    fun aRadioThatNeverAnswersIsSaidToLackTheSweep() {
        val s = LoraSweep()
        s.start(300, now)
        assertEquals(SweepStatus.Phase.REQUESTED, s.status.value.phase)
        s.tick(now + LoraSweep.NO_ANSWER_MS - 1)
        assertEquals(SweepStatus.Phase.REQUESTED, s.status.value.phase)
        s.tick(now + LoraSweep.NO_ANSWER_MS)
        assertEquals(SweepStatus.Phase.NO_ANSWER, s.status.value.phase)
    }

    @Test
    fun statusMovesTheSweepThroughItsPhases() {
        val s = LoraSweep()
        s.start(120, now)
        s.onPayload(status(1, 0, left = 120), now + 500, null, 0.0)
        assertEquals(SweepStatus.Phase.SWEEPING, s.status.value.phase)
        assertEquals(1, s.status.value.sweepsRun)
        assertTrue(s.status.value.active)
        // Silent past SILENT_MS: lost.
        s.tick(now + 500 + LoraSweep.SILENT_MS)
        assertEquals(SweepStatus.Phase.LOST, s.status.value.phase)

        s.start(120, now + 200_000)
        s.onPayload(status(1, 0), now + 200_500, null, 0.0)
        s.onPayload(status(0, 5, left = 0), now + 201_000, null, 0.0)
        assertEquals(SweepStatus.Phase.STOPPED, s.status.value.phase)
        assertEquals(2, s.status.value.sweepsRun)

        s.start(120, now + 300_000)
        s.onPayload(status(2, 1), now + 300_500, null, 0.0)
        assertEquals(SweepStatus.Phase.REFUSED, s.status.value.phase)
        assertEquals(LoraSweepProto.Reason.REGION_NOT_SUPPORTED, s.status.value.reason)

        s.start(120, now + 400_000)
        s.onPayload(status(1, 0), now + 400_500, null, 0.0)
        s.disconnected()
        assertEquals(SweepStatus.Phase.LOST, s.status.value.phase)
    }

    @Test
    fun framesAreCountedAndFeedTheDeviceList() {
        val s = LoraSweep()
        s.start(300, now)
        s.onPayload(status(1, 0), now, null, 0.0)
        s.onPayload(frame(uplink(10)), now + 1000, null, 0.0)
        s.onPayload(frame(uplink(10), crc = 0), now + 2000, null, 0.0)
        s.onPayload(frame(bytes(0x41, 1, 2, 3)), now + 3000, null, 0.0) // Major 1: not LoRaWAN R1
        s.onPayload(bytes(9, 9, 9), now + 4000, null, 0.0) // garbage: dropped, not counted
        val st = s.status.value
        assertEquals(3, st.frames)
        assertEquals(1, st.badCrc)
        assertEquals(1, st.notLoraWan)
        assertEquals(listOf("26011ABC"), st.devices.map { it.label })
        assertEquals("unconfirmed uplink 26011ABC FCnt 10", st.recent.last().summary)
        s.clear()
        assertTrue(s.status.value.devices.isEmpty())
    }

    @Test
    fun aDeviceThatTravelsWithYouIsRaisedOnce() {
        val raised = ArrayList<LoraWanFollow.Device>()
        val s = LoraSweep(onCandidate = { d, _ -> raised.add(d) })
        val min = 60_000L
        var fCnt = 100
        // Three sweeps, 15 minutes apart, two kilometres apart, the phone driving between them.
        for (i in 0 until 3) {
            val t = now + i * 15 * min
            s.start(300, t)
            s.onPayload(status(1, 0), t, null, 0.0)
            val fix = Fix(51.50 + i * 0.018, -0.12, 12f, t, 8f)
            s.onPayload(frame(uplink(fCnt++), rssi = -60), t + 1000, fix, i * 2100.0)
            s.onPayload(frame(uplink(fCnt++), rssi = -62), t + 61_000, fix.copy(time = t + 61_000), i * 2100.0)
            s.onPayload(status(0, 4, left = 0), t + 300_000, null, 0.0)
        }
        assertEquals(1, raised.size)
        assertEquals(LoraWanFollow.Verdict.CANDIDATE, s.status.value.devices.single().verdict)
    }
}
