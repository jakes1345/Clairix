package app.clairix.analysis

import app.clairix.HealthFact
import app.clairix.Severity

/**
 * Phone check's row for how long the phone has been running since it was last switched on.
 *
 * Spyware that is delivered by an exploit, the kind sold to states, often cannot make itself
 * permanent on a patched phone: it lives in memory and is gone after a restart, until the phone
 * is attacked again. The US National Security Agency's "Mobile Device Best Practices" sheet
 * (2020) gives that as the reason to power a phone off and on weekly, which is where
 * [WEEK_DAYS] comes from.
 *
 * What a restart does not do is the larger part of the row's text. Stalkerware is an app and
 * starts again with the phone, an implant that did make itself permanent survives, and nothing
 * about a restart stops the next attack. The row is LOW after a week, a reminder and not an
 * alarm: an old uptime is evidence of nothing.
 */
internal object RestartAge {

    const val ID = "restart"
    const val WEEK_DAYS = 7L
    private const val DAY_MS = 86_400_000L
    private const val CATEGORY = "Software"
    private const val LABEL = "Last restart"

    /** Whole days since the phone started, from its uptime (SystemClock.elapsedRealtime). */
    fun days(uptimeMs: Long): Long = uptimeMs.coerceAtLeast(0L) / DAY_MS

    fun fact(uptimeMs: Long): HealthFact {
        val days = days(uptimeMs)
        val value = when (days) {
            0L -> "Today"
            1L -> "Yesterday"
            else -> "$days days ago"
        }
        if (days < WEEK_DAYS) return HealthFact(
            ID, CATEGORY, LABEL, value,
            detail = "Switching the phone off and on once a week clears spyware that lives only in memory. " +
                "It does not remove an app someone installed."
        )
        return HealthFact(
            ID, CATEGORY, LABEL, value, Severity.LOW,
            "This phone has been running for $days days. Spyware delivered by an attack on the phone often lives " +
                "only in memory and is gone after a restart, which is why the US National Security Agency's advice is to " +
                "switch a phone off and on once a week. A restart does not remove an app someone installed, or spyware " +
                "that made itself permanent, and it does not stop the phone being attacked again. Hold the power button " +
                "and choose Restart."
        )
    }
}
