package app.clairix.analysis

import app.clairix.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phone check's "Last restart" row: in order for a week, a reminder after it, and honest about what a restart does. */
class RestartAgeTest {

    private val hour = 3_600_000L
    private val day = 24 * hour

    @Test
    fun daysAreWholeDaysOfUptime() {
        assertEquals(0L, RestartAge.days(0L))
        assertEquals(0L, RestartAge.days(day - 1))
        assertEquals(1L, RestartAge.days(day))
        assertEquals(6L, RestartAge.days(7 * day - 1))
        assertEquals(7L, RestartAge.days(7 * day))
        // A clock that somehow reads negative is a phone that has just started.
        assertEquals(0L, RestartAge.days(-5L))
    }

    @Test
    fun insideAWeekTheRowIsInOrderAndSaysWhen() {
        assertEquals("Today", RestartAge.fact(3 * hour).value)
        assertEquals("Yesterday", RestartAge.fact(day + hour).value)
        val six = RestartAge.fact(6 * day + 23 * hour)
        assertEquals("6 days ago", six.value)
        assertNull(six.severity)
        assertTrue(six.ok)
        assertEquals(RestartAge.ID, six.id)
        assertEquals("Software", six.category)
    }

    @Test
    fun afterAWeekItIsAReminderNotAnAlarm() {
        val week = RestartAge.fact(7 * day)
        assertEquals("7 days ago", week.value)
        assertEquals(Severity.LOW, week.severity)
        val month = RestartAge.fact(31 * day + hour)
        assertEquals("31 days ago", month.value)
        assertEquals(Severity.LOW, month.severity)
        assertTrue(month.detail!!, "running for 31 days" in month.detail!!)
        // Nothing to open: Android lets no app restart the phone.
        assertNull(month.fixAction)
    }

    @Test
    fun theRowNeverPromisesThatARestartRemovesAnInstalledApp() {
        for (uptime in listOf(hour, 3 * day, 7 * day, 90 * day)) {
            val detail = RestartAge.fact(uptime).detail!!
            assertTrue(detail, "does not remove an app someone installed" in detail)
        }
    }
}
