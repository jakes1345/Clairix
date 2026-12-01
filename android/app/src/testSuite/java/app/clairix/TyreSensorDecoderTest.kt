package app.clairix

import app.clairix.TyreSensorDecoder.Model
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * The tyre-sensor decoder against signals built here: each kind of message laid out as its
 * decoder in rtl_433 reads it, with a valid check, sent as FSK at the sensor's bit rate the
 * way the stick would record it (unsigned 8-bit I and Q at 250 kS/s, a carrier a few kHz off
 * tune, noise). The decoder is also checked against real recordings in TyreSensorCapturesTest.
 */
class TyreSensorDecoderTest {

    private val rate = 250_000

    // ── Building messages ───────────────────────────────────────────────────────

    private fun bitsOf(bytes: IntArray) = bytes.flatMap { b -> (7 downTo 0).map { (b shr it) and 1 } }

    private fun byteBits(vararg bytes: Int) = bitsOf(bytes)

    private fun bits(pattern: String) = pattern.filter { it == '0' || it == '1' }.map { it - '0' }

    /** Manchester as rtl_433 reads it: each data bit is its inverse then itself. */
    private fun manchester(data: List<Int>) = data.flatMap { listOf(1 - it, it) }

    /** Differential Manchester as rtl_433 reads it: a change at every bit start, and another in mid-bit for a 0. */
    private fun differential(data: List<Int>, previous: Int): List<Int> {
        var level = previous
        val out = ArrayList<Int>()
        for (d in data) {
            val first = 1 - level
            val second = if (d == 1) first else 1 - first
            out += first
            out += second
            level = second
        }
        return out
    }

    private fun toyotaMessage(id: Long, pressureRaw: Int, tempRaw: Int): List<Int> {
        val b = IntArray(9)
        b[0] = (id shr 24).toInt() and 0xFF; b[1] = (id shr 16).toInt() and 0xFF
        b[2] = (id shr 8).toInt() and 0xFF; b[3] = id.toInt() and 0xFF
        b[4] = 0x80 or (pressureRaw shr 1)
        b[5] = ((pressureRaw and 1) shl 7) or (tempRaw shr 1)
        b[6] = (tempRaw and 1) shl 7
        b[7] = pressureRaw xor 0xFF
        b[8] = TyreSensorDecoder.crc8(b, 8, 0x07, 0x80)
        val preamble = bits("0101 0101 0011 11")
        return bits("0101 0101 0101") + preamble + differential(bitsOf(b), previous = preamble.last()) + bits("1010")
    }

    private fun pmv107jMessage(id: Long, pressureRaw: Int, tempRaw: Int): List<Int> {
        val b = IntArray(9)
        b[0] = (id shr 26).toInt() and 0x03
        b[1] = (id shr 18).toInt() and 0xFF; b[2] = (id shr 10).toInt() and 0xFF; b[3] = (id shr 2).toInt() and 0xFF
        b[4] = ((id.toInt() and 0x03) shl 6) or 0x10 // repeat counter 2
        b[5] = pressureRaw; b[6] = pressureRaw xor 0xFF; b[7] = tempRaw
        b[8] = TyreSensorDecoder.crc8(b, 8, 0x13, 0x00)
        val data = listOf((b[0] shr 1) and 1, b[0] and 1) + bitsOf(b.copyOfRange(1, 9)) + listOf(0)
        val preamble = bits("0101 0101 0101 1111 10")
        return preamble + differential(data, previous = preamble.last()) + bits("1010")
    }

    private fun fordMessage(id: Long, psiQuarters: Int, tempC: Int?): List<Int> {
        val b = IntArray(8)
        b[0] = (id shr 24).toInt() and 0xFF; b[1] = (id shr 16).toInt() and 0xFF
        b[2] = (id shr 8).toInt() and 0xFF; b[3] = id.toInt() and 0xFF
        b[4] = psiQuarters and 0xFF
        b[5] = if (tempC == null) 0x80 else (tempC + 56) and 0x7F
        b[6] = 0x44 or ((psiQuarters shr 3) and 0x20) or 0x01 // moving
        b[7] = (b[0] + b[1] + b[2] + b[3] + b[4] + b[5] + b[6]) and 0xFF
        // Ford's bits are read inverted: these are the inverted ones.
        return bits("1010 1010 1010 1010") + byteBits(0xAA, 0xA9) + manchester(bitsOf(b)) + bits("0101")
    }

    private fun elantraMessage(id: Long, kpa: Int, tempC: Int): List<Int> {
        val b = IntArray(8)
        b[0] = kpa - 60; b[1] = tempC + 50
        b[2] = (id shr 24).toInt() and 0xFF; b[3] = (id shr 16).toInt() and 0xFF
        b[4] = (id shr 8).toInt() and 0xFF; b[5] = id.toInt() and 0xFF
        b[6] = 0xC0
        b[7] = TyreSensorDecoder.crc8(b, 7, 0x07, 0x00)
        return bits("0101 0101 0101") + byteBits(0x71, 0x55) + manchester(bitsOf(b)) + bits("0101")
    }

    // ── Sending them ────────────────────────────────────────────────────────────

    /**
     * [bits] as FSK: ±[deviationHz] around a carrier [offsetHz] off tune, [bitMicros] per bit,
     * amplitude [amplitude] in 8-bit steps, between [silenceMs] of noise each side.
     */
    private fun fsk(
        bits: List<Int>, bitMicros: Int, seed: Int = 1, deviationHz: Double = 30_000.0, offsetHz: Double = 4_000.0,
        amplitude: Double = 60.0, noise: Double = 2.5, silenceMs: Int = 8
    ): ByteArray {
        val random = Random(seed)
        val silence = silenceMs * rate / 1000
        val perBit = bitMicros * rate / 1_000_000.0
        val total = silence * 2 + (bits.size * perBit).roundToInt()
        val out = ByteArray(total * 2)
        var phase = random.nextDouble() * 2 * PI
        for (k in 0 until total) {
            val inBurst = k >= silence && k < total - silence
            var i = 127.5 + random.nextGaussian() * noise
            var q = 127.5 + random.nextGaussian() * noise
            if (inBurst) {
                val bit = bits[((k - silence) / perBit).toInt().coerceAtMost(bits.size - 1)]
                phase += 2 * PI * (offsetHz + if (bit == 1) deviationHz else -deviationHz) / rate
                i += amplitude * cos(phase)
                q += amplitude * sin(phase)
            }
            out[2 * k] = i.roundToInt().coerceIn(0, 255).toByte()
            out[2 * k + 1] = q.roundToInt().coerceIn(0, 255).toByte()
        }
        return out
    }

    private fun Random.nextGaussian(): Double {
        val u = nextDouble().coerceAtLeast(1e-12)
        val v = nextDouble()
        return kotlin.math.sqrt(-2 * kotlin.math.ln(u)) * cos(2 * PI * v)
    }

    // ── The tests ───────────────────────────────────────────────────────────────

    @Test
    fun aToyotaMessageIsDecoded() {
        // 34.25 psi is a raw 165 (0.25 psi steps, less 7); 29 °C is a raw 69.
        val r = TyreSensorDecoder.decode(fsk(toyotaMessage(0xF0D5AEE3L, 165, 69), 52), rate).single()
        assertEquals(Model.TOYOTA, r.model)
        assertEquals("f0d5aee3", r.id)
        assertEquals(34.25 * TyreSensorDecoder.KPA_PER_PSI, r.pressureKpa, 0.01)
        assertEquals(29.0, r.temperatureC!!, 0.0)
    }

    @Test
    fun aToyotaPmv107jMessageIsDecoded() {
        // 223.2 kPa is a raw 130 ((raw - 40) * 2.48); 24 °C is a raw 64.
        val r = TyreSensorDecoder.decode(fsk(pmv107jMessage(0x079E15A0L, 130, 64), 100, seed = 2), rate).single()
        assertEquals(Model.TOYOTA_PMV107J, r.model)
        assertEquals("079e15a0", r.id)
        assertEquals(223.2, r.pressureKpa, 0.01)
        assertEquals(24.0, r.temperatureC!!, 0.0)
    }

    @Test
    fun aFordMessageIsDecodedWithOrWithoutATemperature() {
        // 26.5 psi is 106 quarters; a pressure over 63.75 psi carries its ninth bit in the flags.
        val warm = TyreSensorDecoder.decode(fsk(fordMessage(0x45BB320FL, 106, 15), 52, seed = 3), rate).single()
        assertEquals(Model.FORD, warm.model)
        assertEquals("45bb320f", warm.id)
        assertEquals(26.5 * TyreSensorDecoder.KPA_PER_PSI, warm.pressureKpa, 0.01)
        assertEquals(15.0, warm.temperatureC!!, 0.0)
        val high = TyreSensorDecoder.decode(fsk(fordMessage(0x454103B0L, 300, null), 52, seed = 4), rate).single()
        assertEquals(75.0 * TyreSensorDecoder.KPA_PER_PSI, high.pressureKpa, 0.01)
        assertNull(high.temperatureC)
    }

    @Test
    fun aHyundaiMessageIsDecoded() {
        val r = TyreSensorDecoder.decode(fsk(elantraMessage(0x801A2A5FL, 240, 26), 49, seed = 5), rate).single()
        assertEquals(Model.HYUNDAI_KIA, r.model)
        assertEquals("801a2a5f", r.id)
        assertEquals(240.0, r.pressureKpa, 0.0)
        assertEquals(26.0, r.temperatureC!!, 0.0)
    }

    @Test
    fun eitherToneMayBeOne() {
        // The same message with the two tones swapped, as a sensor on the other side of the tune sends it.
        val swapped = TyreSensorDecoder.decode(fsk(elantraMessage(0x0316ECE6L, 250, 20), 49, deviationHz = -30_000.0), rate)
        assertEquals("0316ece6", swapped.single().id)
    }

    @Test
    fun aMessageWithOneBitWrongIsRefused() {
        val good = elantraMessage(0x801A2A5FL, 240, 26)
        // Flip one data bit (both of its halves, so it stays valid Manchester and only the CRC can catch it).
        val at = 12 + 16 + 2 * 20
        val bad = good.toMutableList().also { it[at] = 1 - it[at]; it[at + 1] = 1 - it[at + 1] }
        assertTrue(TyreSensorDecoder.decode(fsk(bad, 49), rate).isEmpty())
        // And Toyota's inverted pressure must match the pressure.
        val b = toyotaMessage(0xF0D5AEE3L, 165, 69)
        assertEquals(1, TyreSensorDecoder.decode(fsk(b, 52), rate).size)
    }

    @Test
    fun noiseAndAnUnmodulatedCarrierDecodeToNothing() {
        assertTrue(TyreSensorDecoder.decode(fsk(emptyList(), 52, silenceMs = 100), rate).isEmpty())
        // A plain carrier for 20 ms: no second tone to read bits from.
        val carrier = fsk(List(400) { 1 }, 52)
        assertTrue(TyreSensorDecoder.decode(carrier, rate).isEmpty())
        assertTrue(TyreSensorDecoder.decode(ByteArray(0), rate).isEmpty())
    }

    @Test
    fun twoSensorsInOneBufferAreBothHeard() {
        val one = fsk(toyotaMessage(0xF0D68194L, 161, 63), 52, seed = 6)
        val two = fsk(fordMessage(0x45D30B69L, 138, 20), 52, seed = 7)
        val ids = TyreSensorDecoder.decode(one + two, rate).map { it.id }.toSet()
        assertEquals(setOf("f0d68194", "45d30b69"), ids)
    }

    @Test
    fun aStrongSensorThatClipsTheSamplesIsStillRead() {
        // Amplitude past the 8-bit range: the samples pin at 0 and 255, as with a car parked beside the stick.
        val clipped = fsk(toyotaMessage(0xF0B9F6D5L, 36, 57), 52, amplitude = 220.0, seed = 8)
        assertEquals("f0b9f6d5", TyreSensorDecoder.decode(clipped, rate).single().id)
    }

    // ── The bit helpers, as rtl_433 defines them ────────────────────────────────

    @Test
    fun crc8MatchesRtl433() {
        // CRC-8 with polynomial 0x07 and init 0: the check value of "123456789" is 0xF4.
        val ascii = "123456789".map { it.code }.toIntArray()
        assertEquals(0xF4, TyreSensorDecoder.crc8(ascii, ascii.size, 0x07, 0x00))
        // A message followed by its own CRC checks to zero, as the Hyundai decoder relies on.
        val msg = intArrayOf(0xB4, 0x4C, 0x80, 0x1A, 0x2A, 0x5F, 0xC0, 0)
        msg[7] = TyreSensorDecoder.crc8(msg, 7, 0x07, 0x00)
        assertEquals(0, TyreSensorDecoder.crc8(msg, 8, 0x07, 0x00))
    }

    @Test
    fun searchAndManchesterBehaveAsInRtl433() {
        val row = byteArrayOf(0, 1, 1, 0, 1, 0, 1, 1, 0)
        assertEquals(3, TyreSensorDecoder.search(row, 0, intArrayOf(0, 1, 0, 1)))
        assertEquals(row.size, TyreSensorDecoder.search(row, 0, intArrayOf(1, 1, 1)))
        // 01 10 01 10 → 1 0 1 0, then 11 ends it.
        val m = TyreSensorDecoder.manchester(byteArrayOf(0, 1, 1, 0, 0, 1, 1, 0, 1, 1, 0, 1), 0, 0)
        assertEquals(listOf(1, 0, 1, 0), m.bits.toList())
        assertEquals(10, m.end)
        val d = TyreSensorDecoder.differentialManchester(
            differential(listOf(1, 0, 0, 1, 1, 0), previous = 1).map { it.toByte() }.toByteArray(), 0, 0
        )
        assertEquals(listOf(1, 0, 0, 1, 1, 0), d.bits.toList())
    }
}
