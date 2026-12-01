/*
 * The decoders and bit helpers below are translated from rtl_433
 * (https://github.com/merbanan/rtl_433), whose files carry these notices:
 *
 *   src/devices/tpms_toyota.c, tpms_pmv107j.c, tpms_ford.c:
 *     Copyright (C) 2017 Christian W. Zuckschwerdt <zany@triq.net>
 *   src/devices/tpms_elantra2012.c:
 *     Copyright (C) 2019 Kumar Vivek <kv2000in@gmail.com>
 *   src/bitbuffer.c, src/bit_util.c:
 *     Copyright (C) 2015 Tommy Vestermark
 *
 *   This program is free software; you can redistribute it and/or modify
 *   it under the terms of the GNU General Public License as published by
 *   the Free Software Foundation; either version 2 of the License, or
 *   (at your option) any later version.
 *
 * Clairix takes them under version 3, as it is licensed (see the README).
 */
package app.clairix

import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * Factory tyre-pressure sensors (TPMS) heard with the radio stick.
 *
 * Most cars sold in the US since 2008 have a pressure sensor in each wheel that broadcasts its
 * own fixed ID, with the pressure and temperature, on 315 MHz (433.92 MHz in Europe and most
 * of the rest of the world), every minute or so while the car moves. (The rest measure tyre
 * pressure from the wheels' speeds and broadcast nothing.) Nobody has to pair with
 * it to hear it, and the ID does not change for the life of the sensor, so a receiver at the
 * roadside can tell the same car passing again even with other number plates on it. A phone's
 * own radios cannot receive those bands; the RTL-SDR stick that drive mode already uses for
 * aircraft can.
 *
 * Two halves, both plain Kotlin so they can be tested without a stick:
 *
 *  - **Demodulation** ([packets], [slice]). The sensors here use FSK: the carrier shifts
 *    between two frequencies for 1 and 0. A packet is found where the signal rises above the
 *    noise; within it the frequency is read sample by sample from the phase step between
 *    samples, split at the middle of its two tones, and the resulting runs are cut into bits
 *    at the sensor's bit time (pulse-code modulation, as rtl_433's FSK_PULSE_PCM slicer does).
 *    Which tone is 1 is not known in advance, so every packet is read both ways.
 *  - **Decoders** ([decode]). The packet layouts, preambles and checks are those of rtl_433
 *    (https://github.com/merbanan/rtl_433), translated to Kotlin: src/devices/tpms_toyota.c,
 *    tpms_pmv107j.c and tpms_ford.c by Christian W. Zuckschwerdt, and tpms_elantra2012.c by
 *    Kumar Vivek, all GNU GPL version 2 or later, used here under version 3. The bit-buffer helpers they call
 *    (bitbuffer_search, the two Manchester decoders, crc8) are translated from rtl_433's
 *    bitbuffer.c and bit_util.c the same way. Every reading passes its sensor's CRC or
 *    checksum, and the redundant fields some send (an inverted copy of the pressure), before
 *    it is shown.
 *
 * Checked against rtl_433_tests, the recordings rtl_433 is tested with: every recording of these
 * four kinds there decodes to the ID, pressure and temperature rtl_433 reports, and recordings of
 * thirteen other makes decode to nothing, except that Schrader's SMD3MA4, a universal sensor, sends
 * a Ford-format message while it is being programmed (TyreSensorCapturesTest, which runs when
 * RTL433_TESTS names a checkout of rtl_433_tests).
 *
 * Not decoded: the sensors that use on-off keying instead of FSK, among them Schrader's in GM,
 * Chrysler, Nissan and Subaru cars, and every other layout rtl_433 knows and this does not.
 */
object TyreSensorDecoder {

    enum class Model(val label: String, val bitMicros: Int) {
        TOYOTA("Toyota (Pacific PMV-C210)", 52),
        TOYOTA_PMV107J("Toyota (Pacific PMV-107J)", 100),
        /** Ford's sensors (VDO, Lear), and Schrader's universal sensors while they are being programmed. */
        FORD("Ford format", 52),
        HYUNDAI_KIA("Hyundai, Kia (TRW)", 49)
    }

    /**
     * One message a sensor sent. [id] is printed as rtl_433 prints it, eight hex digits.
     * [pressureKpa] is gauge pressure as the sensor reports it; [temperatureC] is null when the
     * sensor said its reading was not valid.
     */
    data class Reading(val model: Model, val id: String, val pressureKpa: Double, val temperatureC: Double?)

    /** Decodes every sensor message in [iq], interleaved unsigned 8-bit I and Q at [sampleRate] (rtl_433's .cu8). */
    fun decode(iq: ByteArray, sampleRate: Int): List<Reading> {
        val out = ArrayList<Reading>()
        for (runs in packets(iq, sampleRate)) {
            for (model in Model.entries) {
                val bits = slice(runs, model.bitMicros * sampleRate / 1_000_000.0)
                if (bits.size < MIN_BITS) continue
                // Either tone may be 1: read the packet as sliced and inverted.
                val found = read(model, bits).ifEmpty { read(model, invert(bits)) }
                for (r in found) if (r !in out) out += r
            }
        }
        return out
    }

    private fun read(model: Model, row: ByteArray): List<Reading> = when (model) {
        Model.TOYOTA -> toyota(row)
        Model.TOYOTA_PMV107J -> pmv107j(row)
        Model.FORD -> ford(row)
        Model.HYUNDAI_KIA -> elantra2012(row)
    }

    // ── Demodulation ────────────────────────────────────────────────────────────

    /** A stretch of one tone: [high] is which of the two, [length] in samples. */
    data class Run(val high: Boolean, val length: Int)

    /**
     * The FSK packets in [iq], each as its runs of one tone. A packet is where the power, averaged
     * over [POWER_WINDOW] samples, stands [SNR_FACTOR] times above the noise floor (the
     * [NOISE_PERCENTILE] of the buffer's power) for at least [MIN_PACKET_MICROS].
     */
    fun packets(iq: ByteArray, sampleRate: Int): List<List<Run>> {
        val n = iq.size / 2
        if (n < POWER_WINDOW * 4) return emptyList()
        val i = FloatArray(n) { (iq[2 * it].toInt() and 0xFF) - 127.5f }
        val q = FloatArray(n) { (iq[2 * it + 1].toInt() and 0xFF) - 127.5f }
        val power = FloatArray(n)
        var acc = 0f
        for (k in 0 until n) {
            acc += i[k] * i[k] + q[k] * q[k]
            if (k >= POWER_WINDOW) acc -= i[k - POWER_WINDOW] * i[k - POWER_WINDOW] + q[k - POWER_WINDOW] * q[k - POWER_WINDOW]
            power[k] = acc / POWER_WINDOW
        }
        val sampled = FloatArray((n + NOISE_STRIDE - 1) / NOISE_STRIDE) { power[it * NOISE_STRIDE] }.also { it.sort() }
        val noise = sampled[(sampled.size * NOISE_PERCENTILE).toInt().coerceIn(0, sampled.size - 1)]
        val threshold = maxOf(noise * SNR_FACTOR, MIN_POWER)
        val minPacket = MIN_PACKET_MICROS * sampleRate / 1_000_000
        val bridge = GAP_BRIDGE_MICROS * sampleRate / 1_000_000

        val out = ArrayList<List<Run>>()
        var k = 0
        while (k < n) {
            if (power[k] <= threshold) { k++; continue }
            val start = k
            var end = k
            var quiet = 0
            while (k < n && quiet <= bridge) {
                if (power[k] > threshold) { end = k; quiet = 0 } else quiet++
                k++
            }
            // The power average lags the signal by its window: start there, stop where it fell.
            val a = (start - POWER_WINDOW + 1).coerceAtLeast(1)
            val b = end + 1
            if (b - a >= minPacket) runsOf(i, q, a, b)?.let { out += it }
        }
        return out
    }

    /** The runs of one tone between samples [a] and [b], or null when the packet does not shift between two tones. */
    private fun runsOf(i: FloatArray, q: FloatArray, a: Int, b: Int): List<Run>? {
        val raw = FloatArray(b - a) { j ->
            val k = a + j
            atan2(q[k] * i[k - 1] - i[k] * q[k - 1], i[k] * i[k - 1] + q[k] * q[k - 1])
        }
        // Averaged over [FREQ_SMOOTHING] samples. A strong sensor nearby drives the stick's 8-bit
        // samples into their limits, and a clipped sample reads as no phase step at all or a
        // quarter turn; the average keeps those from cutting a bit in two.
        val f = FloatArray(raw.size) { j ->
            var sum = 0f
            var count = 0
            for (d in 0 until FREQ_SMOOTHING) if (j - d >= 0) { sum += raw[j - d]; count++ }
            sum / count
        }
        val sorted = f.copyOf().also { it.sort() }
        val lo = sorted[(sorted.size * 0.1).toInt()]
        val hi = sorted[(sorted.size * 0.9).toInt().coerceAtMost(sorted.size - 1)]
        if (hi - lo < MIN_DEVIATION) return null
        val mid = (lo + hi) / 2
        val hyst = (hi - lo) * HYSTERESIS

        val runs = ArrayList<Run>()
        var level = f[0] > mid
        var length = 0
        for (x in f) {
            val now = if (level) x > mid - hyst else x > mid + hyst
            if (now != level) {
                runs += Run(level, length)
                level = now
                length = 0
            }
            length++
        }
        runs += Run(level, length)
        return mergeGlitches(runs)
    }

    /** Folds runs shorter than [GLITCH_SAMPLES] into their neighbours: one noisy sample is not a bit. */
    private fun mergeGlitches(runs: List<Run>): List<Run> {
        val out = ArrayList<Run>(runs.size)
        for (r in runs) {
            val last = out.lastOrNull()
            when {
                last == null -> out += r
                r.length < GLITCH_SAMPLES || last.high == r.high -> out[out.size - 1] = last.copy(length = last.length + r.length)
                else -> out += r
            }
        }
        return out
    }

    /**
     * The bits of a packet's [runs] at [samplesPerBit]: each run gives as many bits as it is long,
     * rounded, 1 for the tone the packet starts on (rtl_433's FSK pulse) and 0 for the other.
     */
    fun slice(runs: List<Run>, samplesPerBit: Double): ByteArray {
        if (runs.isEmpty()) return ByteArray(0)
        val first = runs[0].high
        val out = ArrayList<Byte>()
        for (r in runs) {
            val count = (r.length / samplesPerBit).roundToInt()
            val bit: Byte = if (r.high == first) 1 else 0
            repeat(count.coerceAtMost(MAX_RUN_BITS)) { out += bit }
        }
        return out.toByteArray()
    }

    private fun invert(bits: ByteArray) = ByteArray(bits.size) { (1 - bits[it]).toByte() }

    // ── Bit helpers, from rtl_433's bitbuffer.c and bit_util.c ───────────────────

    private fun bitAt(row: ByteArray, pos: Int): Int = if (pos in row.indices) row[pos].toInt() else 0

    /** The bits of [bytes], most significant first, [count] of them. */
    private fun bitsOf(bytes: IntArray, count: Int) = IntArray(count) { (bytes[it / 8] shr (7 - it % 8)) and 1 }

    /** bitbuffer_search: where [pattern] first occurs in [row] at or after [start], or the row's length. */
    internal fun search(row: ByteArray, start: Int, pattern: IntArray): Int {
        var ipos = start
        var ppos = 0
        while (ipos < row.size && ppos < pattern.size) {
            if (row[ipos].toInt() == pattern[ppos]) {
                ppos++
                ipos++
                if (ppos == pattern.size) return ipos - pattern.size
            } else {
                ipos -= ppos
                ipos++
                ppos = 0
            }
        }
        return row.size
    }

    /** What a Manchester decoder handed back: the bits, and where in the row it stopped. */
    class Decoded(val bits: IntArray, val end: Int)

    /** bitbuffer_manchester_decode: each pair of differing bits gives its second; equal bits end it. */
    internal fun manchester(row: ByteArray, start: Int, max: Int): Decoded {
        var len = row.size
        if (max > 0 && len > start + max * 2) len = start + max * 2
        var ipos = start
        val out = ArrayList<Int>()
        while (ipos < len) {
            val b1 = bitAt(row, ipos++)
            val b2 = bitAt(row, ipos++)
            if (b1 == b2) break
            out += b2
        }
        return Decoded(out.toIntArray(), ipos)
    }

    /** bitbuffer_differential_manchester_decode: a transition in mid-bit is 0, none is 1; the first long pulse sets the clock. */
    internal fun differentialManchester(row: ByteArray, start: Int, max: Int): Decoded {
        var len = row.size
        if (max > 0 && len > start + max * 2) len = start + max * 2
        var ipos = start
        var bit2 = 0
        val out = ArrayList<Int>()
        while (ipos < len) {
            val bit1 = bitAt(row, ipos++)
            bit2 = bitAt(row, ipos++)
            val bit3 = bitAt(row, ipos)
            if (bit1 != bit2) {
                if (bit2 != bit3) {
                    out += 0
                } else {
                    bit2 = bit1
                    ipos -= 1
                    break
                }
            } else {
                bit2 = 1 - bit1
                ipos -= 2
                break
            }
        }
        while (ipos < len) {
            val bit1 = bitAt(row, ipos++)
            if (bit1 == bit2) break
            bit2 = bitAt(row, ipos++)
            out += if (bit1 == bit2) 1 else 0
        }
        return Decoded(out.toIntArray(), ipos)
    }

    /** [count] bytes from [bits] starting at bit [offset], most significant first; missing bits read 0. */
    internal fun bytes(bits: IntArray, offset: Int, count: Int) = IntArray(count) { byte ->
        var v = 0
        for (k in 0 until 8) {
            val idx = offset + byte * 8 + k
            v = (v shl 1) or (if (idx < bits.size) bits[idx] else 0)
        }
        v
    }

    /** rtl_433's crc8: MSB first, no reflection, over the first [count] of [bytes]. */
    internal fun crc8(bytes: IntArray, count: Int, polynomial: Int, init: Int): Int {
        var rem = init
        for (k in 0 until count) {
            rem = rem xor bytes[k]
            for (bit in 0 until 8) {
                rem = if (rem and 0x80 != 0) ((rem shl 1) xor polynomial) and 0xFF else (rem shl 1) and 0xFF
            }
        }
        return rem
    }

    private fun hexId(id: Long) = "%08x".format(id and 0xFFFFFFFFL)

    // ── Decoders, from rtl_433's src/devices ─────────────────────────────────────

    /** tpms_toyota.c: Pacific PMV-C210, seen on the Toyota Auris; 72 bits differential Manchester with CRC-8. */
    private fun toyota(row: ByteArray): List<Reading> {
        // Preamble 0101 0101 0011 11; searched as its last 12 bits.
        val preamble = bitsOf(intArrayOf(0xA9, 0xE0), 12)
        val out = ArrayList<Reading>()
        var pos = 0
        while (true) {
            pos = search(row, pos, preamble)
            if (pos + 156 > row.size) break
            toyotaAt(row, pos + 11)?.let { out += it }
            pos += 2
        }
        return out
    }

    private fun toyotaAt(row: ByteArray, start: Int): Reading? {
        val d = differentialManchester(row, start, 80)
        if (d.end - start < 144 || d.bits.size < 72) return null
        val b = bytes(d.bits, 0, 9)
        if (crc8(b, 8, 0x07, 0x80) != b[8]) return null
        val id = (b[0].toLong() shl 24) or (b[1].toLong() shl 16) or (b[2].toLong() shl 8) or b[3].toLong()
        val pressure1 = ((b[4] and 0x7F) shl 1) or (b[5] shr 7)
        val temp = ((b[5] and 0x7F) shl 1) or (b[6] shr 7)
        val pressure2 = b[7] xor 0xFF
        if (pressure1 != pressure2) return null
        return Reading(Model.TOYOTA, hexId(id), psiToKpa(pressure1 * 0.25 - 7.0), (temp - 40).toDouble())
    }

    /** tpms_pmv107j.c: Pacific PMV-107J, Toyota's 315 MHz sensor; 66 bits differential Manchester with CRC-8. */
    private fun pmv107j(row: ByteArray): List<Reading> {
        val preamble = bitsOf(intArrayOf(0xF8), 6)
        val out = ArrayList<Reading>()
        var pos = 0
        while (true) {
            pos = search(row, pos, preamble)
            if (pos + 67 * 2 > row.size) break
            pmv107jAt(row, pos + 6)?.let { out += it }
            pos += 2
        }
        return out
    }

    private fun pmv107jAt(row: ByteArray, start: Int): Reading? {
        val d = differentialManchester(row, start, 70)
        if (d.end - start < 67 * 2) return null
        // Realigned as rtl_433 does: the first two bits make the low bits of byte 0.
        val b = IntArray(9)
        b[0] = bytes(d.bits, 0, 1)[0] shr 6
        bytes(d.bits, 2, 8).copyInto(b, 1)
        if (crc8(b, 8, 0x13, 0x00) != b[8]) return null
        val id = (b[0].toLong() shl 26) or (b[1].toLong() shl 18) or (b[2].toLong() shl 10) or (b[3].toLong() shl 2) or (b[4].toLong() shr 6)
        val pressure1 = b[5]
        val pressure2 = b[6] xor 0xFF
        if (pressure1 != pressure2) return null
        return Reading(Model.TOYOTA_PMV107J, hexId(id), (pressure1 - 40.0) * 2.48, (b[7] - 40).toDouble())
    }

    /** tpms_ford.c: Ford (VDO, Lear); 64 bits Manchester with an 8-bit sum. Its bits read inverted. */
    private fun ford(sliced: ByteArray): List<Reading> {
        val row = invert(sliced)
        val preamble = bitsOf(intArrayOf(0xAA, 0xA9), 16)
        val out = ArrayList<Reading>()
        var pos = 0
        while (true) {
            pos = search(row, pos, preamble)
            if (pos + 144 > row.size) break
            fordAt(row, pos + 16)?.let { out += it }
            pos += 15
        }
        return out
    }

    private fun fordAt(row: ByteArray, start: Int): Reading? {
        val d = manchester(row, start, 160)
        if (d.bits.size < 64) return null
        val b = bytes(d.bits, 0, 8)
        if ((b[0] + b[1] + b[2] + b[3] + b[4] + b[5] + b[6]) and 0xFF != b[7]) return null
        // The flag bits rtl_433 knows: 0x08 learn, 0x04 at rest, 0x44 moving; anything else is refused.
        when (b[6] and 0x4C) {
            0x08, 0x04, 0x44 -> Unit
            else -> return null
        }
        if (b[6] and 0x90 != 0) return null
        val id = (b[0].toLong() shl 24) or (b[1].toLong() shl 16) or (b[2].toLong() shl 8) or b[3].toLong()
        val psiBits = ((b[6] and 0x20) shl 3) or b[4]
        val temperature = if (b[5] and 0x80 == 0) ((b[5] and 0x7F) - 56).toDouble() else null
        return Reading(Model.FORD, hexId(id), psiToKpa(psiBits * 0.25), temperature)
    }

    /** tpms_elantra2012.c: TRW sensors on the Hyundai Elantra and others; 64 bits Manchester with CRC-8. */
    private fun elantra2012(row: ByteArray): List<Reading> {
        val preamble = bitsOf(intArrayOf(0x71, 0x55), 16)
        val out = ArrayList<Reading>()
        var pos = 0
        while (true) {
            pos = search(row, pos, preamble)
            if (pos + 128 > row.size) break
            elantraAt(row, pos + 16)?.let { out += it }
            pos += 15
        }
        return out
    }

    private fun elantraAt(row: ByteArray, start: Int): Reading? {
        val d = manchester(row, start, 64)
        if (d.bits.size < 64) return null
        val b = bytes(d.bits, 0, 8)
        if (crc8(b, 8, 0x07, 0x00) != 0) return null
        val id = (b[2].toLong() shl 24) or (b[3].toLong() shl 16) or (b[4].toLong() shl 8) or b[5].toLong()
        return Reading(Model.HYUNDAI_KIA, hexId(id), (b[0] + 60).toDouble(), (b[1] - 50).toDouble())
    }

    fun psiToKpa(psi: Double): Double = psi * KPA_PER_PSI

    const val KPA_PER_PSI = 6.894757

    private const val POWER_WINDOW = 8
    private const val NOISE_STRIDE = 16
    private const val NOISE_PERCENTILE = 0.25
    private const val SNR_FACTOR = 10f
    private const val MIN_POWER = 4f
    private const val MIN_PACKET_MICROS = 2_000
    private const val GAP_BRIDGE_MICROS = 40
    private const val MIN_DEVIATION = 0.15f
    private const val HYSTERESIS = 0.1f
    private const val FREQ_SMOOTHING = 3
    private const val GLITCH_SAMPLES = 3
    private const val MIN_BITS = 64
    private const val MAX_RUN_BITS = 64
}
