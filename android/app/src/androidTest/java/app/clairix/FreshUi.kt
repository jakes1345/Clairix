package app.clairix

import android.app.Instrumentation
import android.os.Build
import android.os.SystemClock
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2

/**
 * UiAutomator lookups that always read the screen as it is now.
 *
 * UiAutomator reads windows through the test process's accessibility
 * connection, which caches every node it has fetched and drops them only on
 * the app's accessibility events. Compose 1.7 sends those events only while
 * an accessibility service is enabled (AndroidComposeViewAccessibilityDelegateCompat.isEnabled
 * wants a non-empty getEnabledAccessibilityServiceList), and the test's own
 * connection does not count. So on an emulator with no service on, the
 * cache kept the page that was left for many seconds after the app had
 * drawn the one behind it: CI runs 40259743876, 40259840224 and 40262706497
 * failed or stalled on exactly that, with the app idle and its window
 * already redrawn. The app's own nodes are recomputed whenever they are
 * asked for; only the cache was stale. Every lookup here clears it first
 * (UiAutomation.clearCache, Android 14 on). Before 14 it is cleared by
 * setting the connection's own service info back on it: UiAutomation.setServiceInfo
 * clears AccessibilityInteractionClient's cache first. The emulator workflow
 * also enables NoopAccessibilityService, but that was not enough: on Android 12
 * and 13 the denied-permissions walk read a hub list that had scrolled as
 * still at the top (every node it fetched afterwards failed to refresh), so
 * "Ultrasound" and "NFC" were never found.
 */
internal class FreshUi(private val instrumentation: Instrumentation, val device: UiDevice) {

    fun clear() {
        val automation = instrumentation.uiAutomation
        if (Build.VERSION.SDK_INT >= 34) {
            automation.clearCache()
        } else {
            automation.serviceInfo?.let { automation.serviceInfo = it }
        }
    }

    fun find(selector: BySelector): UiObject2? { clear(); return device.findObject(selector) }

    fun has(selector: BySelector): Boolean { clear(); return device.hasObject(selector) }

    fun findAll(selector: BySelector): List<UiObject2> { clear(); return device.findObjects(selector) }

    /** The first match within [timeoutMs], looked up afresh every [POLL_MS]; null if none showed. */
    fun waitFor(selector: BySelector, timeoutMs: Long): UiObject2? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            find(selector)?.let { return it }
            if (SystemClock.uptimeMillis() >= deadline) return null
            SystemClock.sleep(POLL_MS)
        }
    }

    fun waitHas(selector: BySelector, timeoutMs: Long): Boolean = waitFor(selector, timeoutMs) != null

    /**
     * Starts the app with [launch] and waits for a window of [pkg]. A cold start on a
     * just-booted emulator can take longer than the 20 seconds the tests used to allow
     * (CI runs 46582272099 and 46676581472 on main: "app did not come up" in smoke (35),
     * (33) and (31) four minutes in, with no crash or ANR logged, the same code having
     * passed on its pull request). So it waits [FIRST_LAUNCH_MS], starts the app once more
     * if nothing showed, and waits [SECOND_LAUNCH_MS] longer. A crash on start still fails
     * the run: the tests look for "has stopped" and the crash log afterwards.
     */
    fun launchApp(pkg: String, launch: () -> Unit): Boolean {
        launch()
        if (waitHas(By.pkg(pkg).depth(0), FIRST_LAUNCH_MS)) return true
        launch()
        return waitHas(By.pkg(pkg).depth(0), SECOND_LAUNCH_MS)
    }

    private companion object {
        const val POLL_MS = 150L
        const val FIRST_LAUNCH_MS = 40_000L
        const val SECOND_LAUNCH_MS = 40_000L
    }
}
