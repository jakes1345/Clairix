package app.clairix

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Drive → Radio → Tyre sensors: the stick tuned to the tyre-sensor band, its samples cut into
 * quarter-second windows for [TyreSensorDecoder], and every sensor heard kept in a list with its
 * last pressure and temperature and how often it was heard.
 *
 * The list is the point: a car's own four sensors are the ones heard every time it moves, with
 * IDs that never change, and those IDs are what a roadside receiver can log as the car passes.
 * It lives in memory only, is cleared when listening stops, and is never written to the
 * timeline or anywhere else.
 *
 * Windows overlap by [OVERLAP_BYTES], longer than the longest message decoded, so a message
 * that straddles two is whole in the second. A sensor sends each message several times within
 * half a second; copies within [REPEAT_MS] of each other count as one.
 */
class TyreSensorReceiver {

    /** The two bands the sensors use: 315 MHz in the Americas, Japan and Korea, 433.92 MHz in Europe and most other places. */
    enum class Band(val hz: Long, val label: String) {
        MHZ_315(315_000_000L, "315 MHz"),
        MHZ_433(433_920_000L, "433.92 MHz")
    }

    /** One sensor heard: its last reading, when it was first and last heard, and how many messages. */
    data class Sensor(
        val model: TyreSensorDecoder.Model,
        val id: String,
        val pressureKpa: Double,
        val temperatureC: Double?,
        val firstHeard: Long,
        val lastHeard: Long,
        val messages: Int
    ) {
        val key: String get() = keyOf(model, id)
    }

    private val lock = Any()
    private val table = LinkedHashMap<String, Sensor>()
    private val _sensors = MutableStateFlow<List<Sensor>>(emptyList())
    /** Every sensor heard since listening started, most recently heard first. */
    val sensors: StateFlow<List<Sensor>> = _sensors.asStateFlow()

    @Volatile private var runner: Job? = null

    /** Decodes the stick's samples until cancelled or the stream ends. The stick must already be tuned to [SAMPLE_RATE]. */
    suspend fun start(driver: SdrUsbDriver) {
        stop()
        coroutineScope {
            val job = launch(Dispatchers.Default) {
                val window = ByteArray(WINDOW_BYTES)
                var filled = 0
                try {
                    driver.sampleFlow().collect { chunk ->
                        var at = 0
                        while (at < chunk.size) {
                            val take = minOf(chunk.size - at, WINDOW_BYTES - filled)
                            chunk.copyInto(window, filled, at, at + take)
                            filled += take
                            at += take
                            if (filled == WINDOW_BYTES) {
                                note(TyreSensorDecoder.decode(window, SAMPLE_RATE), System.currentTimeMillis())
                                window.copyInto(window, 0, WINDOW_BYTES - OVERLAP_BYTES, WINDOW_BYTES)
                                filled = OVERLAP_BYTES
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IllegalStateException) {
                    // The stick closed under the stream; the view model says why.
                }
            }
            runner = job
            job.join()
            if (runner === job) runner = null
        }
    }

    fun stop() {
        runner?.cancel()
        runner = null
    }

    /** Forgets every sensor heard. */
    fun clear() {
        synchronized(lock) { table.clear() }
        _sensors.value = emptyList()
    }

    /** Adds what one window decoded, heard at [now]. */
    internal fun note(readings: List<TyreSensorDecoder.Reading>, now: Long) {
        if (readings.isEmpty()) return
        val list = synchronized(lock) {
            for (r in readings) {
                val key = keyOf(r.model, r.id)
                val known = table[key]
                table[key] = when {
                    known == null -> Sensor(r.model, r.id, r.pressureKpa, r.temperatureC, now, now, 1)
                    else -> known.copy(
                        pressureKpa = r.pressureKpa,
                        temperatureC = r.temperatureC ?: known.temperatureC,
                        lastHeard = now,
                        messages = if (now - known.lastHeard < REPEAT_MS) known.messages else known.messages + 1
                    )
                }
            }
            // Heard in traffic, the list can grow without end: keep the most recent.
            if (table.size > MAX_SENSORS) {
                table.values.sortedBy { it.lastHeard }.take(table.size - MAX_SENSORS).forEach { table.remove(it.key) }
            }
            table.values.sortedByDescending { it.lastHeard }
        }
        _sensors.value = list
    }

    companion object {
        /** rtl_433's rate for these sensors; inside the dongle's 225–300 kS/s band. */
        const val SAMPLE_RATE = 250_000
        /** A quarter of a second of interleaved 8-bit I and Q. */
        const val WINDOW_BYTES = SAMPLE_RATE / 4 * 2
        /** 30 ms: the longest message decoded (PMV-107J) is about 15. */
        const val OVERLAP_BYTES = SAMPLE_RATE * 30 / 1000 * 2
        const val REPEAT_MS = 2_000L
        const val MAX_SENSORS = 200

        fun keyOf(model: TyreSensorDecoder.Model, id: String) = "${model.name}:$id"
    }
}

/** How the Drive screen words a tyre sensor. */
object TyreSensorText {

    /** "230 kPa · 33.4 psi · 24 °C": gauge pressure as the sensor sends it, and its temperature when it is valid. */
    fun reading(s: TyreSensorReceiver.Sensor): String {
        val psi = s.pressureKpa / TyreSensorDecoder.KPA_PER_PSI
        val temp = s.temperatureC?.let { " · %.0f °C".format(java.util.Locale.US, it) }.orEmpty()
        return "%.0f kPa · %.1f psi".format(java.util.Locale.US, s.pressureKpa, psi) + temp
    }

    /** "Toyota (Pacific PMV-107J) · heard 3 times · 12 s ago". */
    fun heard(s: TyreSensorReceiver.Sensor, now: Long): String {
        val times = if (s.messages == 1) "heard once" else "heard ${s.messages} times"
        return "${s.model.label} · $times · ${ago(now - s.lastHeard)}"
    }

    fun ago(ms: Long): String {
        val seconds = (ms / 1000L).coerceAtLeast(0L)
        return when {
            seconds < 10 -> "just now"
            seconds < 60 -> "$seconds s ago"
            seconds < 3600 -> "${seconds / 60} min ago"
            else -> "${seconds / 3600} h ago"
        }
    }
}
