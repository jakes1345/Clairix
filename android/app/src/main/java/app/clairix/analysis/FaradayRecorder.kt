package app.clairix.analysis

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.GnssStatus
import android.location.LocationListener
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.telephony.CellInfo
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import app.clairix.analysis.FaradayJudge.Radio
import app.clairix.analysis.FaradayJudge.Reading
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Records what the phone's receivers hear for the Faraday bag test ([FaradayJudge]): the
 * mobile network, Wi-Fi, Bluetooth and satellites, and the light sensor, for twenty seconds
 * out of the bag, fifteen to seal it, and forty-five inside. It vibrates at each step, since
 * the person cannot see the screen once the phone is in the bag.
 *
 * Every receiver is read the way the platform allows an app to, without changing anything:
 *
 *  - **Mobile network**: a fresh measurement asked of the modem every three seconds
 *    (TelephonyManager.requestCellInfoUpdate). A measurement older than [STALE_MS] when it
 *    arrives is the modem repeating itself and counts as nothing heard.
 *  - **Wi-Fi**: three scans, one before and two inside, the most Android lets an app start in
 *    two minutes. Only networks the scan found after it was asked for count.
 *  - **Bluetooth**: a scan for every advertisement, counted per two-second window.
 *  - **Satellites**: the receiver's status once a second, with the receiver switched on by a
 *    request for GPS fixes for the length of the test.
 *  - **Light**: the brightest reading before and inside, to tell whether the phone really was
 *    somewhere closed and dark.
 *
 * Android stops a Bluetooth scan with no filter while the screen is off, so the page keeps
 * the screen on while this runs. Nothing it records is kept after the page closes.
 */
class FaradayRecorder(private val context: Context) {

    enum class Step { BASELINE, SEAL, SEALED, DONE }

    /** What the recorder handed back: every reading, the timing, the light, and the radios it could not use, with why. */
    data class Outcome(
        val readings: List<Reading>,
        val timing: FaradayJudge.Timing,
        val light: FaradayJudge.Light?,
        val unavailable: Map<Radio, String>
    )

    private val app = context.applicationContext
    private val lock = Any()
    private val readings = ArrayList<Reading>()
    private val bluetooth = ArrayList<Triple<Long, String, Int>>()
    private var startedAt = 0L
    private var lightBefore = -1f
    private var lightInside = -1f
    private var sealedAt = Long.MAX_VALUE

    private fun now(): Long = SystemClock.elapsedRealtime() - startedAt

    private fun add(r: Reading) = synchronized(lock) { readings += r }

    /**
     * Runs the whole test, calling [onStep] as it moves from one step to the next with when that
     * step ends (ms since the test started). Cancel the coroutine to stop: every receiver is
     * released either way.
     */
    suspend fun record(onStep: (Step, Long) -> Unit): Outcome {
        startedAt = SystemClock.elapsedRealtime()
        val unavailable = LinkedHashMap<Radio, String>()
        val stops = ArrayList<() -> Unit>()
        try {
            startBluetooth()?.let { unavailable[Radio.BLUETOOTH] = it } ?: stops.add(::stopBluetooth)
            startSatellites()?.let { unavailable[Radio.SATELLITE] = it } ?: stops.add(::stopSatellites)
            startWifi()?.let { unavailable[Radio.WIFI] = it } ?: stops.add(::stopWifi)
            if (startLight()) stops.add(::stopLight)
            val cellProblem = cellProblem()
            if (cellProblem != null) unavailable[Radio.CELL] = cellProblem

            onStep(Step.BASELINE, BASELINE_MS)
            if (Radio.WIFI !in unavailable) scanWifi()
            runUntil(BASELINE_MS, cellProblem == null)

            buzz(SHORT)
            onStep(Step.SEAL, BASELINE_MS + SEAL_MS)
            runUntil(BASELINE_MS + SEAL_MS, cellProblem == null)

            sealedAt = BASELINE_MS + SEAL_MS
            buzz(DOUBLE)
            onStep(Step.SEALED, END_MS)
            var nextWifi = sealedAt + FaradayJudge.SETTLE_MS + 2_000L
            while (now() < END_MS) {
                if (Radio.WIFI !in unavailable && now() >= nextWifi) {
                    scanWifi()
                    nextWifi += WIFI_INSIDE_EVERY_MS
                }
                if (cellProblem == null) readCell()
                delay(CELL_EVERY_MS)
            }
            buzz(LONG)
            onStep(Step.DONE, END_MS)
        } finally {
            stops.forEach { runCatching { it() } }
            executor.shutdown()
        }
        val timing = FaradayJudge.Timing(BASELINE_MS, sealedAt, END_MS)
        val all = synchronized(lock) { readings.toList() } + bluetoothWindows()
        val light = if (lightBefore >= 0f && lightInside >= 0f) FaradayJudge.Light(lightBefore, lightInside) else null
        return Outcome(all.sortedBy { it.at }, timing, light, unavailable)
    }

    private suspend fun runUntil(endAt: Long, cell: Boolean) {
        while (now() < endAt) {
            if (cell) readCell()
            delay(CELL_EVERY_MS.coerceAtMost((endAt - now()).coerceAtLeast(1L)))
        }
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED

    // ── Mobile network ──────────────────────────────────────────────────────────

    private val executor = Executors.newSingleThreadExecutor()

    private fun cellProblem(): String? {
        if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS)) return "this phone has no mobile radio."
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) return "Android lets an app read the mobile network only with location access, which Clairix does not have."
        val lm = app.getSystemService(LocationManager::class.java)
        if (lm != null && !lm.isLocationEnabled) return "Android hides the mobile network from apps while Location is off."
        return null
    }

    @SuppressLint("MissingPermission")
    private suspend fun readCell() {
        val tm = app.getSystemService(TelephonyManager::class.java) ?: return
        val askedAt = SystemClock.elapsedRealtime()
        val cells: List<CellInfo>? = withTimeoutOrNull(CELL_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                try {
                    tm.requestCellInfoUpdate(executor, object : TelephonyManager.CellInfoCallback() {
                        override fun onCellInfo(cellInfo: MutableList<CellInfo>) { if (cont.isActive) cont.resume(cellInfo) }
                        override fun onError(errorCode: Int, detail: Throwable?) { if (cont.isActive) cont.resume(null) }
                    })
                } catch (_: SecurityException) {
                    if (cont.isActive) cont.resume(null)
                } catch (_: IllegalStateException) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
        if (cells == null) return
        val fresh = cells.filter { askedAt - it.timestampMillis <= STALE_MS }
        val levels = fresh.mapNotNull { c -> c.cellSignalStrength.dbm.takeIf { it in -150..-20 } }
        val at = (fresh.maxOfOrNull { it.timestampMillis } ?: askedAt) - startedAt
        add(FaradayJudge.reading(Radio.CELL, at, levels))
    }

    // ── Wi-Fi ───────────────────────────────────────────────────────────────────

    private var wifiReceiver: BroadcastReceiver? = null
    @Volatile private var wifiAskedAt = 0L

    private fun startWifi(): String? {
        val wifi = app.getSystemService(WifiManager::class.java) ?: return "this phone has no Wi-Fi."
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) return "Android lets an app see Wi-Fi networks only with location access, which Clairix does not have."
        if (!wifi.isWifiEnabled && !wifi.isScanAlwaysAvailable) return "Wi-Fi is off. Switch it on and run the test again."
        val receiver = object : BroadcastReceiver() {
            @SuppressLint("MissingPermission")
            override fun onReceive(c: Context, intent: Intent) {
                if (!intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)) return
                val asked = wifiAskedAt
                if (asked == 0L) return
                val results = runCatching { wifi.scanResults }.getOrNull() ?: return
                // ScanResult.timestamp is microseconds since boot, as elapsedRealtime is in ms.
                val fresh = results.filter { it.timestamp / 1000L >= asked }
                add(FaradayJudge.reading(Radio.WIFI, SystemClock.elapsedRealtime() - startedAt, fresh.map { it.level }))
            }
        }
        ContextCompat.registerReceiver(
            app, receiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        wifiReceiver = receiver
        return null
    }

    private fun scanWifi() {
        val wifi = app.getSystemService(WifiManager::class.java) ?: return
        wifiAskedAt = SystemClock.elapsedRealtime()
        // False when Android refuses (four scans in two minutes per app): that scan is simply missing.
        @Suppress("DEPRECATION")
        runCatching { wifi.startScan() }
    }

    private fun stopWifi() {
        wifiReceiver?.let { runCatching { app.unregisterReceiver(it) } }
        wifiReceiver = null
    }

    // ── Bluetooth ───────────────────────────────────────────────────────────────

    private val bleCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val address = result.device?.address ?: return
            synchronized(lock) { bluetooth += Triple(now(), address, result.rssi) }
        }
    }

    @Volatile private var bluetoothStarted = false

    @SuppressLint("MissingPermission")
    private fun startBluetooth(): String? {
        if (!granted(Manifest.permission.BLUETOOTH_SCAN)) return "Clairix has no permission to scan for Bluetooth devices."
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter ?: return "this phone has no Bluetooth."
        if (!adapter.isEnabled) return "Bluetooth is off. Switch it on and run the test again."
        val scanner = adapter.bluetoothLeScanner ?: return "Bluetooth is not ready yet. Run the test again."
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0L).build()
        return runCatching {
            scanner.startScan(null, settings, bleCallback)
            bluetoothStarted = true
            null
        }.getOrElse { "Android would not start a Bluetooth scan." }
    }

    @SuppressLint("MissingPermission")
    private fun stopBluetooth() {
        app.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner?.let { runCatching { it.stopScan(bleCallback) } }
    }

    /** The Bluetooth advertisements as one reading per [BT_WINDOW_MS] window, empty windows included. */
    private fun bluetoothWindows(): List<Reading> {
        if (!bluetoothStarted) return emptyList()
        val heard = synchronized(lock) { bluetooth.toList() }
        val byWindow = heard.groupBy { it.first / BT_WINDOW_MS }
        return (0 until END_MS / BT_WINDOW_MS).map { w ->
            val inWindow = byWindow[w].orEmpty()
            val strongest = inWindow.groupBy { it.second }.values.map { list -> list.maxOf { it.third } }
            FaradayJudge.reading(Radio.BLUETOOTH, w * BT_WINDOW_MS + BT_WINDOW_MS / 2, strongest)
        }
    }

    // ── Satellites ──────────────────────────────────────────────────────────────

    private val gnssCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val levels = (0 until status.satelliteCount).mapNotNull { i ->
                status.getCn0DbHz(i).takeIf { it > 0f }?.let { FaradayJudge.cn0(it) }
            }
            add(FaradayJudge.reading(Radio.SATELLITE, now(), levels))
        }
    }
    private val gpsListener = LocationListener { }

    @SuppressLint("MissingPermission")
    private fun startSatellites(): String? {
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) return "Clairix has no location access, which the satellite receiver needs."
        val lm = app.getSystemService(LocationManager::class.java) ?: return "this phone has no satellite receiver."
        if (!lm.isLocationEnabled) return "Location is off. Switch it on and run the test again."
        if (!lm.allProviders.contains(LocationManager.GPS_PROVIDER)) return "this phone has no satellite receiver."
        return runCatching {
            lm.registerGnssStatusCallback(executor, gnssCallback)
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, executor, gpsListener)
            null
        }.getOrElse { "Android would not switch the satellite receiver on." }
    }

    private fun stopSatellites() {
        val lm = app.getSystemService(LocationManager::class.java) ?: return
        runCatching { lm.unregisterGnssStatusCallback(gnssCallback) }
        runCatching { lm.removeUpdates(gpsListener) }
    }

    // ── Light ───────────────────────────────────────────────────────────────────

    private val lightListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val lux = event.values.firstOrNull() ?: return
            val t = now()
            synchronized(lock) {
                if (t < BASELINE_MS) lightBefore = maxOf(lightBefore, lux)
                else if (t >= sealedAt + FaradayJudge.SETTLE_MS) lightInside = maxOf(lightInside, lux)
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private fun startLight(): Boolean {
        val sm = app.getSystemService(SensorManager::class.java) ?: return false
        val sensor = sm.getDefaultSensor(Sensor.TYPE_LIGHT) ?: return false
        return runCatching { sm.registerListener(lightListener, sensor, SensorManager.SENSOR_DELAY_NORMAL) }.getOrDefault(false)
    }

    private fun stopLight() {
        app.getSystemService(SensorManager::class.java)?.unregisterListener(lightListener)
    }

    // ── Vibration ───────────────────────────────────────────────────────────────

    private fun buzz(pattern: LongArray) {
        val vibrator = app.getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return
        runCatching { vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1)) }
    }

    companion object {
        const val BASELINE_MS = 20_000L
        const val SEAL_MS = 15_000L
        const val SEALED_MS = 45_000L
        const val END_MS = BASELINE_MS + SEAL_MS + SEALED_MS
        private const val CELL_EVERY_MS = 3_000L
        private const val CELL_TIMEOUT_MS = 2_500L
        private const val STALE_MS = 5_000L
        private const val BT_WINDOW_MS = 2_000L
        private const val WIFI_INSIDE_EVERY_MS = 18_000L
        private val SHORT = longArrayOf(0, 200)
        private val DOUBLE = longArrayOf(0, 150, 120, 150)
        private val LONG = longArrayOf(0, 900)
    }
}
