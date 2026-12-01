package app.clairix.analysis

import kotlin.math.roundToInt

/**
 * The Faraday bag test's verdict: what each of the phone's receivers heard before the phone
 * went into the bag, what it still heard inside, and what that says about the bag.
 *
 * The phone is the test instrument. It listens for twenty seconds out of the bag, then for
 * forty-five sealed inside it, and compares. A bag that keeps a tower's signal from reaching
 * the phone keeps the phone's own signal from reaching the tower by about as much: a passive
 * shield weakens a signal the same in both directions. What the test cannot do is measure a
 * signal that was not there: a radio that heard nothing before the bag is not tested by it,
 * and the verdict says so instead of calling it blocked.
 *
 * Each radio is judged on the strongest signal it heard, in its own unit (dBm for the cell,
 * Wi-Fi and Bluetooth, dB-Hz carrier-to-noise for satellites):
 *
 *  - [Verdict.BLOCKED]: heard before, nothing at all inside.
 *  - [Verdict.WEAKENED]: still heard inside, at least [WEAKENED_DB] weaker than the weakest
 *    of what was heard before. Something got through: a stronger transmitter, nearer, would
 *    be heard better.
 *  - [Verdict.LEAKS]: heard inside less than [WEAKENED_DB] weaker. The bag does little.
 *  - [Verdict.NOT_TESTED]: nothing heard before (no Wi-Fi, no Bluetooth device, no satellite
 *    indoors), or the phone gave no reading.
 *
 * [WEAKENED_DB] is a judgement, not a standard: 20 dB is a hundredth of the power, the least
 * that reads as the bag doing something, and well short of the 60 dB and more that a sound
 * bag is sold as giving. Readings taken in the first [SETTLE_MS] after the phone is sealed are
 * left out, because a phone reports the last signal it measured for a few seconds.
 *
 * Plain Kotlin, so it can be tested; the recorder is FaradayRecorder.kt.
 */
object FaradayJudge {

    const val WEAKENED_DB = 20
    const val SETTLE_MS = 10_000L

    enum class Radio(val label: String, val unit: String) {
        CELL("Mobile network", "dBm"),
        WIFI("Wi-Fi", "dBm"),
        BLUETOOTH("Bluetooth", "dBm"),
        SATELLITE("Satellites (GPS)", "dB-Hz")
    }

    enum class Verdict { BLOCKED, WEAKENED, LEAKS, NOT_TESTED }

    /**
     * One reading of one radio: [at] in ms since the test started, [heard] how many
     * transmitters it received (towers, access points, Bluetooth devices, satellites), and
     * [strongest] the strongest of them in the radio's unit, null when [heard] is 0.
     */
    data class Reading(val radio: Radio, val at: Long, val heard: Int, val strongest: Int?)

    /** Where the test was in time: [sealedAt] is when the countdown ended, [endAt] when listening stopped. */
    data class Timing(val baselineEndAt: Long, val sealedAt: Long, val endAt: Long)

    /** A radio's result: what was heard before and inside, and the verdict. */
    data class Result(
        val radio: Radio,
        val verdict: Verdict,
        /** The most transmitters heard at once before the bag, and the weakest and strongest of the strongest-each-time. */
        val heardBefore: Int,
        val strongestBefore: Int?,
        val weakestBefore: Int?,
        val heardInside: Int,
        val strongestInside: Int?,
        /** How many readings inside the bag the verdict rests on; 0 is [Verdict.NOT_TESTED]. */
        val readingsInside: Int
    ) {
        /** How much weaker the strongest signal inside was than the weakest before, in dB; null unless both exist. */
        val dropDb: Int? get() = if (strongestInside != null && weakestBefore != null) weakestBefore - strongestInside else null
    }

    fun judge(radio: Radio, readings: List<Reading>, t: Timing): Result {
        val mine = readings.filter { it.radio == radio }
        val before = mine.filter { it.at < t.baselineEndAt }
        val inside = mine.filter { it.at >= t.sealedAt + SETTLE_MS && it.at <= t.endAt }
        val beforeLevels = before.mapNotNull { it.strongest.takeIf { _ -> it.heard > 0 } }
        val heardBefore = before.maxOfOrNull { it.heard } ?: 0
        val strongestBefore = beforeLevels.maxOrNull()
        val weakestBefore = beforeLevels.minOrNull()
        val insideLevels = inside.mapNotNull { it.strongest.takeIf { _ -> it.heard > 0 } }
        val heardInside = inside.maxOfOrNull { it.heard } ?: 0
        val strongestInside = insideLevels.maxOrNull()
        val verdict = when {
            heardBefore == 0 || weakestBefore == null || inside.isEmpty() -> Verdict.NOT_TESTED
            heardInside == 0 -> Verdict.BLOCKED
            strongestInside == null -> Verdict.BLOCKED
            weakestBefore - strongestInside >= WEAKENED_DB -> Verdict.WEAKENED
            else -> Verdict.LEAKS
        }
        return Result(radio, verdict, heardBefore, strongestBefore, weakestBefore, heardInside, strongestInside, inside.size)
    }

    fun judgeAll(readings: List<Reading>, t: Timing): List<Result> = Radio.entries.map { judge(it, readings, t) }

    /** What the light sensor said: the brightest before, and the brightest inside after it settled. Lux. */
    data class Light(val before: Float, val inside: Float)

    /**
     * Whether the light sensor says the phone was somewhere dark when it was meant to be sealed in;
     * null when it cannot tell, with no sensor or a room already dark before the bag.
     */
    fun wasDark(light: Light?): Boolean? = light?.takeIf { it.before > DARK_LUX }?.let { it.inside <= DARK_LUX }

    private const val DARK_LUX = 2f

    // ── What the page says ─────────────────────────────────────────────────────────

    enum class Overall { ALL_BLOCKED, LEAKS, WEAKENED, NOTHING_TESTED }

    fun overall(results: List<Result>): Overall {
        val tested = results.filter { it.verdict != Verdict.NOT_TESTED }
        return when {
            tested.isEmpty() -> Overall.NOTHING_TESTED
            tested.any { it.verdict == Verdict.LEAKS } -> Overall.LEAKS
            tested.any { it.verdict == Verdict.WEAKENED } -> Overall.WEAKENED
            else -> Overall.ALL_BLOCKED
        }
    }

    fun headline(results: List<Result>): String {
        val tested = results.filter { it.verdict != Verdict.NOT_TESTED }
        return when (overall(results)) {
            Overall.NOTHING_TESTED -> "Nothing could be tested"
            Overall.ALL_BLOCKED -> "The bag blocked ${names(tested.map { midSentence(it.radio) })}"
            Overall.LEAKS -> "The bag lets ${names(tested.filter { it.verdict == Verdict.LEAKS }.map { midSentence(it.radio) })} through"
            Overall.WEAKENED -> "The bag weakened, but did not block, ${names(tested.filter { it.verdict == Verdict.WEAKENED }.map { midSentence(it.radio) })}"
        }
    }

    /** One line per radio for the result card. */
    fun line(r: Result): String {
        val u = r.radio.unit
        val before = when {
            r.heardBefore == 0 -> "nothing heard before the bag"
            r.weakestBefore == r.strongestBefore -> "${count(r.radio, r.heardBefore)} before, at ${r.strongestBefore} $u"
            else -> "${count(r.radio, r.heardBefore)} before, at ${r.weakestBefore} to ${r.strongestBefore} $u"
        }
        return when (r.verdict) {
            Verdict.NOT_TESTED -> when {
                r.heardBefore == 0 -> "Not tested: ${notHeardWhy(r.radio)}"
                else -> "Not tested: the phone gave no reading inside the bag."
            }
            Verdict.BLOCKED -> "Blocked: $before, nothing inside."
            Verdict.WEAKENED -> "Weakened by ${r.dropDb} dB, not blocked: $before, still ${count(r.radio, r.heardInside)} inside at ${r.strongestInside} $u."
            Verdict.LEAKS -> "Gets through: $before, ${count(r.radio, r.heardInside)} inside at ${r.strongestInside} $u, " +
                "${(r.dropDb ?: 0).coerceAtLeast(0)} dB weaker."
        }
    }

    private fun notHeardWhy(radio: Radio): String = when (radio) {
        Radio.CELL -> "the phone heard no mobile network before the bag. Without a SIM card, or with the mobile network off, this test cannot check it."
        Radio.WIFI -> "no Wi-Fi network was heard before the bag. Run it within reach of one, with Wi-Fi on."
        Radio.BLUETOOTH -> "no Bluetooth device was heard before the bag. Put one you own, such as earbuds or a watch, next to the bag and run it again."
        Radio.SATELLITE -> "no satellite was heard before the bag, which is usual indoors. Run it outside or at a window to test it."
    }

    private fun count(radio: Radio, n: Int): String {
        val noun = when (radio) {
            Radio.CELL -> "tower"
            Radio.WIFI -> "network"
            Radio.BLUETOOTH -> "device"
            Radio.SATELLITE -> "satellite"
        }
        return if (n == 1) "1 $noun" else "$n ${noun}s"
    }

    private fun names(list: List<String>): String = when (list.size) {
        0 -> ""
        1 -> list[0]
        else -> list.dropLast(1).joinToString(", ") + " and " + list.last()
    }

    /** A radio's name inside a sentence. */
    private fun midSentence(radio: Radio): String = when (radio) {
        Radio.CELL -> "the mobile network"
        Radio.WIFI -> "Wi-Fi"
        Radio.BLUETOOTH -> "Bluetooth"
        Radio.SATELLITE -> "satellites"
    }

    /** A Bluetooth window or a Wi-Fi scan from raw signal levels: how many, and the strongest. */
    fun reading(radio: Radio, at: Long, levels: Collection<Int>): Reading =
        Reading(radio, at, levels.size, levels.maxOrNull())

    /** Rounds a satellite's carrier-to-noise for [reading]. */
    fun cn0(dbHz: Float): Int = dbHz.roundToInt()
}
