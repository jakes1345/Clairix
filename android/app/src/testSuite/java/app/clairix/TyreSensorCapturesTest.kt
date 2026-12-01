package app.clairix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The tyre-sensor decoder against real recordings: rtl_433_tests, the signals rtl_433 itself is
 * tested with (https://github.com/merbanan/rtl_433_tests). Each recording sits beside a .json of
 * what rtl_433 decoded from it. The recordings are not copied into this repository; the test runs
 * when RTL433_TESTS names a checkout of that one, and is skipped otherwise:
 *
 *     git clone --depth 1 https://github.com/merbanan/rtl_433_tests
 *     RTL433_TESTS=$PWD/rtl_433_tests ./gradlew testFullSuiteDebugUnitTest --tests 'app.clairix.TyreSensorCapturesTest'
 */
class TyreSensorCapturesTest {

    private val root: File? = System.getenv("RTL433_TESTS")?.let { File(it, "tests") }?.takeIf { it.isDirectory }

    private class Expected(val model: String, val id: String, val kpa: Double?, val tempC: Double?)

    private fun expected(json: File): List<Expected> = json.readLines().filter { it.isNotBlank() }.mapNotNull { line ->
        fun str(key: String) = Regex("\"$key\"\\s*:\\s*\"?([^\",}]+)\"?").find(line)?.groupValues?.get(1)?.trim()
        val model = str("model") ?: return@mapNotNull null
        val id = str("id")?.lowercase() ?: return@mapNotNull null
        val kpa = str("pressure_kPa")?.toDouble() ?: str("pressure_PSI")?.toDouble()?.let(TyreSensorDecoder::psiToKpa)
        Expected(model, id, kpa, str("temperature_C")?.toDouble())
    }

    private fun recordings(dir: String): List<File> =
        File(root, dir).walkTopDown().filter { it.extension == "cu8" && File(it.path.removeSuffix(".cu8") + ".json").isFile }.sorted().toList()

    private fun rateOf(f: File) = Regex("_(\\d+)k\\.cu8$").find(f.name)?.groupValues?.get(1)?.toInt()?.times(1000) ?: 250_000

    /** rtl_433's model names for the kinds decoded, and the folders their recordings are in. */
    private val kinds = setOf("Toyota", "PMV-107J", "Ford", "Elantra2012")
    private val folders = listOf("Toyota_TPMS", "Ford_TPMS", "Elantra2012TPMS")

    /** Checks one recording against rtl_433's output beside it; false when it has nothing of these kinds. */
    private fun check(f: File): Boolean {
        val want = expected(File(f.path.removeSuffix(".cu8") + ".json")).filter { it.model in kinds }
        if (want.isEmpty()) return false
        val got = TyreSensorDecoder.decode(f.readBytes(), rateOf(f))
        for (w in want) {
            assertTrue("${f.path}: ${w.model} ${w.id} not decoded; got ${got.map { it.id }}", got.any { it.id == w.id })
            // rtl_433 reports every copy of a message; each copy's pressure must be among what was decoded.
            val kpa = w.kpa ?: continue
            assertTrue("${f.path}: ${w.id} at $kpa kPa", got.any { it.id == w.id && kotlin.math.abs(it.pressureKpa - kpa) < 0.01 })
        }
        assertEquals("${f.path}: decoded a sensor rtl_433 did not", want.map { it.id }.toSet(), got.map { it.id }.toSet())
        return true
    }

    @Test
    fun everyRecordingOfTheKindsDecodedGivesWhatRtl433Gives() {
        assumeTrue("RTL433_TESTS is not set", root != null)
        val checked = folders.flatMap(::recordings).count(::check)
        assertTrue("only $checked recordings found under $root", checked >= 40)
    }

    @Test
    fun recordingsOfOtherMakesDecodeToNothing() {
        assumeTrue("RTL433_TESTS is not set", root != null)
        val others = listOf(
            "gm_tpms", "Schrader", "Schrader_EG53MA4_TPMS", "Citroen_TPMS", "Renault_TPMS", "Jansite_TPMS",
            "abarth124_tpms", "Nissan_TPMS", "Jeep_TPMS", "BMW_G4_TPMS", "steelmate-TPMS", "tpms_mercedes_benz", "Honda_TRW_TPMS"
        )
        var checked = 0
        for (dir in others) for (f in recordings(dir)) {
            assertEquals(f.path, emptyList<TyreSensorDecoder.Reading>(), TyreSensorDecoder.decode(f.readBytes(), rateOf(f)))
            checked++
        }
        assertTrue("no recordings found under $root", checked >= 50)
    }
}
