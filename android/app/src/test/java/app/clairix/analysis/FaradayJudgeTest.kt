package app.clairix.analysis

import app.clairix.analysis.FaradayJudge.Overall
import app.clairix.analysis.FaradayJudge.Radio
import app.clairix.analysis.FaradayJudge.Reading
import app.clairix.analysis.FaradayJudge.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Faraday bag test's judging: before against inside, radio by radio, with the settling
 * time left out and nothing called blocked that was never heard. The figures are of the size
 * a phone reports: an LTE tower at -85 dBm, a home router at -55 dBm, earbuds at -60 dBm,
 * satellites at 25 to 40 dB-Hz.
 */
class FaradayJudgeTest {

    private val t = FaradayJudge.Timing(baselineEndAt = 20_000L, sealedAt = 35_000L, endAt = 80_000L)
    private val insideFrom = t.sealedAt + FaradayJudge.SETTLE_MS

    /** Readings every [every] ms from [from] to [to], each hearing [heard] at [level]. */
    private fun run(radio: Radio, from: Long, to: Long, every: Long, heard: Int, level: Int?): List<Reading> =
        (from until to step every).map { Reading(radio, it, heard, if (heard == 0) null else level) }

    private fun before(radio: Radio, heard: Int, level: Int, every: Long = 3_000L) = run(radio, 0L, t.baselineEndAt, every, heard, level)
    private fun inside(radio: Radio, heard: Int, level: Int?, every: Long = 3_000L) = run(radio, insideFrom, t.endAt, every, heard, level)

    @Test
    fun heardBeforeAndNothingInsideIsBlocked() {
        val r = FaradayJudge.judge(Radio.CELL, before(Radio.CELL, 3, -85) + inside(Radio.CELL, 0, null), t)
        assertEquals(Verdict.BLOCKED, r.verdict)
        assertEquals(3, r.heardBefore)
        assertEquals(-85, r.strongestBefore)
        assertEquals(0, r.heardInside)
        assertNull(r.dropDb)
        assertEquals("Blocked: 3 towers before, at -85 dBm, nothing inside.", FaradayJudge.line(r))
    }

    @Test
    fun stillHeardButFarWeakerIsWeakened() {
        val r = FaradayJudge.judge(Radio.CELL, before(Radio.CELL, 2, -85) + inside(Radio.CELL, 1, -118), t)
        assertEquals(Verdict.WEAKENED, r.verdict)
        assertEquals(33, r.dropDb)
        assertEquals("Weakened by 33 dB, not blocked: 2 towers before, at -85 dBm, still 1 tower inside at -118 dBm.", FaradayJudge.line(r))
    }

    @Test
    fun barelyWeakerIsALeak() {
        val r = FaradayJudge.judge(Radio.BLUETOOTH, before(Radio.BLUETOOTH, 4, -60, 2_000L) + inside(Radio.BLUETOOTH, 4, -71, 2_000L), t)
        assertEquals(Verdict.LEAKS, r.verdict)
        assertEquals(11, r.dropDb)
        assertEquals("Gets through: 4 devices before, at -60 dBm, 4 devices inside at -71 dBm, 11 dB weaker.", FaradayJudge.line(r))
    }

    @Test
    fun theDropIsMeasuredFromTheWeakestReadingBeforeSoAFadingSignalIsNotCountedAsTheBag() {
        // Outside, the router came and went between -55 and -70 dBm; inside it read -88.
        val outside = listOf(Reading(Radio.WIFI, 4_000L, 6, -55), Reading(Radio.WIFI, 15_000L, 5, -70))
        val r = FaradayJudge.judge(Radio.WIFI, outside + Reading(Radio.WIFI, 50_000L, 1, -88), t)
        // 18 dB below the weakest before, so a leak, although 33 below the strongest.
        assertEquals(18, r.dropDb)
        assertEquals(Verdict.LEAKS, r.verdict)
        assertEquals("Gets through: 6 networks before, at -70 to -55 dBm, 1 network inside at -88 dBm, 18 dB weaker.", FaradayJudge.line(r))
        // Exactly the threshold is weakened.
        assertEquals(Verdict.WEAKENED, FaradayJudge.judge(Radio.WIFI, outside + Reading(Radio.WIFI, 50_000L, 1, -90), t).verdict)
    }

    @Test
    fun readingsWhileSealingAndJustAfterAreLeftOut() {
        // The modem goes on repeating its last tower for a few seconds: that must not count as a leak.
        val readings = before(Radio.CELL, 2, -85) +
            run(Radio.CELL, t.baselineEndAt, t.sealedAt, 3_000L, 2, -86) +
            run(Radio.CELL, t.sealedAt, insideFrom, 3_000L, 1, -90) +
            inside(Radio.CELL, 0, null)
        assertEquals(Verdict.BLOCKED, FaradayJudge.judge(Radio.CELL, readings, t).verdict)
        // Readings after the end are not inside either.
        val late = readings + Reading(Radio.CELL, t.endAt + 1_000L, 3, -80)
        assertEquals(Verdict.BLOCKED, FaradayJudge.judge(Radio.CELL, late, t).verdict)
    }

    @Test
    fun aRadioThatHeardNothingBeforeIsNotTestedNotBlocked() {
        // Indoors: no satellite before, none inside. That says nothing about the bag.
        val sat = FaradayJudge.judge(Radio.SATELLITE, before(Radio.SATELLITE, 0, 0, 1_000L) + inside(Radio.SATELLITE, 0, null, 1_000L), t)
        assertEquals(Verdict.NOT_TESTED, sat.verdict)
        assertTrue(FaradayJudge.line(sat), FaradayJudge.line(sat).startsWith("Not tested: no satellite was heard before the bag"))
        // Heard before, but no reading at all came back inside.
        val wifi = FaradayJudge.judge(Radio.WIFI, before(Radio.WIFI, 5, -60, 10_000L), t)
        assertEquals(Verdict.NOT_TESTED, wifi.verdict)
        assertEquals("Not tested: the phone gave no reading inside the bag.", FaradayJudge.line(wifi))
        // No readings of the radio at all.
        assertEquals(Verdict.NOT_TESTED, FaradayJudge.judge(Radio.BLUETOOTH, emptyList(), t).verdict)
    }

    @Test
    fun eachRadioIsJudgedOnItsOwnReadings() {
        val readings = before(Radio.CELL, 2, -85) + inside(Radio.CELL, 0, null) +
            before(Radio.WIFI, 5, -55, 10_000L) + inside(Radio.WIFI, 2, -60, 15_000L)
        val results = FaradayJudge.judgeAll(readings, t).associateBy { it.radio }
        assertEquals(Verdict.BLOCKED, results.getValue(Radio.CELL).verdict)
        assertEquals(Verdict.LEAKS, results.getValue(Radio.WIFI).verdict)
        assertEquals(Verdict.NOT_TESTED, results.getValue(Radio.BLUETOOTH).verdict)
        assertEquals(Radio.entries, FaradayJudge.judgeAll(readings, t).map { it.radio })
    }

    @Test
    fun theOverallVerdictIsTheWorstOfWhatWasTested() {
        val blocked = before(Radio.CELL, 2, -85) + inside(Radio.CELL, 0, null) +
            before(Radio.BLUETOOTH, 3, -60, 2_000L) + inside(Radio.BLUETOOTH, 0, null, 2_000L)
        val all = FaradayJudge.judgeAll(blocked, t)
        assertEquals(Overall.ALL_BLOCKED, FaradayJudge.overall(all))
        assertEquals("The bag blocked the mobile network and Bluetooth", FaradayJudge.headline(all))

        val weakened = FaradayJudge.judgeAll(blocked + before(Radio.WIFI, 4, -50, 10_000L) + inside(Radio.WIFI, 1, -80, 15_000L), t)
        assertEquals(Overall.WEAKENED, FaradayJudge.overall(weakened))
        assertEquals("The bag weakened, but did not block, Wi-Fi", FaradayJudge.headline(weakened))

        val leaks = FaradayJudge.judgeAll(blocked + before(Radio.WIFI, 4, -50, 10_000L) + inside(Radio.WIFI, 4, -55, 15_000L), t)
        assertEquals(Overall.LEAKS, FaradayJudge.overall(leaks))
        assertEquals("The bag lets Wi-Fi through", FaradayJudge.headline(leaks))

        val nothing = FaradayJudge.judgeAll(emptyList(), t)
        assertEquals(Overall.NOTHING_TESTED, FaradayJudge.overall(nothing))
        assertEquals("Nothing could be tested", FaradayJudge.headline(nothing))
    }

    @Test
    fun aReadingIsHowManyWereHeardAndTheStrongest() {
        val r = FaradayJudge.reading(Radio.BLUETOOTH, 1_000L, listOf(-70, -58, -91))
        assertEquals(3, r.heard)
        assertEquals(-58, r.strongest)
        val none = FaradayJudge.reading(Radio.WIFI, 1_000L, emptyList())
        assertEquals(0, none.heard)
        assertNull(none.strongest)
        assertEquals(27, FaradayJudge.cn0(26.6f))
    }

    @Test
    fun theLightSensorSaysWhetherThePhoneWasSomewhereDark() {
        assertNull(FaradayJudge.wasDark(null))
        assertTrue(FaradayJudge.wasDark(FaradayJudge.Light(before = 320f, inside = 0f))!!)
        assertTrue(FaradayJudge.wasDark(FaradayJudge.Light(before = 320f, inside = 1.5f))!!)
        // Still lit inside: the bag was open, or the phone went in late.
        assertFalse(FaradayJudge.wasDark(FaradayJudge.Light(before = 320f, inside = 40f))!!)
        // Dark all along says nothing either way.
        assertNull(FaradayJudge.wasDark(FaradayJudge.Light(before = 0f, inside = 0f)))
    }
}
