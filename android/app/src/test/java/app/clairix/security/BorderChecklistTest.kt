package app.clairix.security

import app.clairix.security.BorderChecklist.Section
import app.clairix.security.BorderChecklist.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Before a border": which rows a phone gets, how each stands for how the phone is set,
 * and that the list says nothing it cannot know.
 */
class BorderChecklistTest {

    /** A phone set up the way the list hopes to find it. */
    private val ready = BorderChecklist.Phone(
        appPasscode = true, appBiometric = false, duressCode = true, wipeAfter = 5,
        discreet = true, disguiseAllowed = true, screenLock = true, phoneBiometrics = true,
        hasNumber = true, recoverySavedAt = 1_762_000_000_000L, fullEdition = true, unlockLedger = true
    )

    /** A phone straight after install. */
    private val bare = BorderChecklist.Phone(
        appPasscode = false, appBiometric = false, duressCode = false, wipeAfter = 0,
        discreet = false, disguiseAllowed = true, screenLock = false, phoneBiometrics = false,
        hasNumber = false, recoverySavedAt = 0L, fullEdition = true, unlockLedger = false
    )

    private fun rows(p: BorderChecklist.Phone) = BorderChecklist.rows(p) { "3 Nov 2026" }
    private fun row(p: BorderChecklist.Phone, id: String) = rows(p).first { it.id == id }

    @Test
    fun aReadyPhoneHasNothingLeftToSet() {
        val list = rows(ready)
        assertEquals(0, BorderChecklist.toDo(list))
        assertEquals("Set", row(ready, BorderChecklist.ROW_PASSCODE).value)
        assertEquals("Set", row(ready, BorderChecklist.ROW_DURESS).value)
        assertEquals("Off", row(ready, BorderChecklist.ROW_APP_BIOMETRIC).value)
        assertEquals(State.DONE, row(ready, BorderChecklist.ROW_APP_BIOMETRIC).state)
        assertEquals("Saved 3 Nov 2026", row(ready, BorderChecklist.ROW_RECOVERY).value)
        assertEquals("Wipe after 5", row(ready, BorderChecklist.ROW_WIPE_LIMIT).value)
        assertEquals("Recording", row(ready, BorderChecklist.ROW_UNLOCKS).value)
        // The order is the order to work through it: before, at the checkpoint, afterwards.
        assertEquals(list.sortedBy { it.section.ordinal }, list)
        assertEquals(Section.entries.toList(), list.map { it.section }.distinct())
    }

    @Test
    fun aBarePhoneIsToldWhatToSetAndNothingIsCalledSetOnAGuess() {
        val list = rows(bare)
        val toDo = list.filter { it.state == State.TO_DO }.map { it.id }
        assertEquals(
            listOf(BorderChecklist.ROW_PASSCODE, BorderChecklist.ROW_DURESS, BorderChecklist.ROW_SCREEN_LOCK, BorderChecklist.ROW_UNLOCKS),
            toDo
        )
        assertEquals(4, BorderChecklist.toDo(list))
        assertEquals("Not set", row(bare, BorderChecklist.ROW_PASSCODE).value)
        assertTrue(row(bare, BorderChecklist.ROW_DURESS).text, "needs the app passcode first" in row(bare, BorderChecklist.ROW_DURESS).text)
        assertEquals("No passcode", row(bare, BorderChecklist.ROW_WIPE_LIMIT).value)
        // Without a screen lock, switching the phone off protects nothing, and the row says so.
        assertTrue("switching it off protects nothing" in row(bare, BorderChecklist.ROW_SCREEN_LOCK).text)
        // No number: no recovery file to speak of. No fingerprint or face: no row about one.
        assertTrue(list.none { it.id == BorderChecklist.ROW_RECOVERY })
        assertTrue(list.none { it.id == BorderChecklist.ROW_PHONE_BIOMETRICS })
    }

    @Test
    fun biometricUnlockForClairixIsSomethingToTurnOff() {
        val on = row(ready.copy(appBiometric = true), BorderChecklist.ROW_APP_BIOMETRIC)
        assertEquals(State.TO_DO, on.state)
        assertEquals("On", on.value)
        assertTrue(on.text, on.text.endsWith("Turn it off for the journey."))
    }

    @Test
    fun aNumberWithNoRecoveryFileIsToDoBecauseAWipeWouldLoseIt() {
        val none = row(ready.copy(recoverySavedAt = 0L), BorderChecklist.ROW_RECOVERY)
        assertEquals(State.TO_DO, none.state)
        assertEquals("None saved", none.value)
        // The file brings back contacts and groups; it never held the messages.
        assertTrue(none.text, "not the messages" in none.text)
        assertTrue(none.text, "under a new one, which your contacts are told, after a wipe" in none.text)
        assertFalse("added since the date above" in none.text)
        assertTrue("added since the date above" in row(ready, BorderChecklist.ROW_RECOVERY).text)
    }

    @Test
    fun wrongPasscodesAreDescribedAsTheyAreSet() {
        val one = row(ready.copy(wipeAfter = 1), BorderChecklist.ROW_WIPE_LIMIT)
        assertEquals("Wipe after 1", one.value)
        assertTrue(one.text, one.text.startsWith("1 wrong passcode wipes Clairix"))
        val five = row(ready, BorderChecklist.ROW_WIPE_LIMIT)
        assertTrue(five.text, five.text.startsWith("5 wrong passcodes in a row wipe Clairix"))
        val lockout = row(ready.copy(wipeAfter = 0), BorderChecklist.ROW_WIPE_LIMIT)
        assertEquals("Lock out only", lockout.value)
        assertTrue(lockout.text, "keep trying" in lockout.text)
        // A choice either way: never counted as something left to set.
        assertEquals(State.NOTE, one.state)
        assertEquals(State.NOTE, lockout.state)
    }

    @Test
    fun theGooglePlayEditionIsNotToldItsIconCanChange() {
        val play = row(ready.copy(disguiseAllowed = false), BorderChecklist.ROW_DISCREET)
        assertFalse(play.text, "Compass" in play.text)
        assertTrue(play.text, "as Google Play requires" in play.text)
        val full = row(ready, BorderChecklist.ROW_DISCREET)
        assertTrue(full.text, "\"Compass\" or \"Notes\"" in full.text)
        for (r in listOf(play, full)) assertTrue(r.text, "it stops a glance, not a search" in r.text)
    }

    @Test
    fun theCommsOnlyEditionHasNoRowsForWhatItDoesNotHave() {
        val comms = rows(ready.copy(fullEdition = false, unlockLedger = false))
        assertTrue(comms.none { it.id == BorderChecklist.ROW_UNLOCKS })
        val after = comms.first { it.id == BorderChecklist.ROW_CHECK_AFTER }
        assertFalse(after.text, "Phone check" in after.text)
        assertTrue(after.text, after.text.startsWith("No app can clear a phone"))
        assertTrue("Phone check" in row(ready, BorderChecklist.ROW_CHECK_AFTER).text)
    }

    @Test
    fun whatOnlyTheTravellerCanDoHasNoStatusAndIsNeverCounted() {
        val yours = rows(bare).filter { it.state == State.YOURS }
        assertEquals(
            listOf(
                BorderChecklist.ROW_LAW, BorderChecklist.ROW_CARRY, BorderChecklist.ROW_PRESENCE,
                BorderChecklist.ROW_POWER_OFF, BorderChecklist.ROW_CHECK_AFTER
            ),
            yours.map { it.id }
        )
        for (r in yours) assertNull(r.id, r.value)
        // The first row sends the traveller to find out the law, and claims to know none of it.
        assertTrue(yours.first().text.endsWith("Clairix cannot tell you what the law is."))
    }

    @Test
    fun aPhoneThatWouldNotSayWhetherBiometricsAreEnrolledStillGetsTheRow() {
        val unknown = row(ready.copy(phoneBiometrics = null), BorderChecklist.ROW_PHONE_BIOMETRICS)
        assertEquals("Not readable", unknown.value)
        assertEquals(State.NOTE, unknown.state)
        assertEquals("Enrolled", row(ready, BorderChecklist.ROW_PHONE_BIOMETRICS).value)
    }

    @Test
    fun everyRowHasItsOwnIdAndSomethingToSay() {
        for (p in listOf(ready, bare, ready.copy(fullEdition = false))) {
            val list = rows(p)
            assertEquals(list.size, list.map { it.id }.toSet().size)
            for (r in list) {
                assertTrue(r.id, r.title.isNotBlank() && r.text.length > 40)
                assertTrue(r.id, r.text.trimEnd().endsWith("."))
            }
        }
    }
}
