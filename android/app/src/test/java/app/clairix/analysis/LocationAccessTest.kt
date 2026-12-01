package app.clairix.analysis

import android.provider.Settings
import app.clairix.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phone check's "Apps with your location" row: what Android's grants make of an app, which apps
 * the row asks the owner to look at, and when it goes quiet.
 */
class LocationAccessTest {

    private fun holder(pkg: String, label: String, precise: Boolean = true, always: Boolean = false, adId: Boolean = false) =
        LocationAccess.Holder(pkg, label, precise, always, adId)

    private val weather = holder("com.example.weather", "Sunny Weather", always = true, adId = true)
    private val game = holder("com.example.game", "Block Crush", precise = false, always = true)
    private val maps = holder("org.example.maps", "Open Maps")
    private val bank = holder("com.example.bank", "Bank", precise = false)

    @Test
    fun anAppWithNoLocationGrantIsNotAHolder() {
        assertNull(LocationAccess.holder("a", "A", fine = false, coarse = false, background = false, adId = true))
        // Background access cannot be held without one of the other two; it is not a position on its own.
        assertNull(LocationAccess.holder("a", "A", fine = false, coarse = false, background = true, adId = false))
        val precise = LocationAccess.holder("a", "A", fine = true, coarse = true, background = false, adId = false)!!
        assertTrue(precise.precise)
        assertFalse(precise.allTheTime)
        val approximate = LocationAccess.holder("a", "A", fine = false, coarse = true, background = true, adId = true)!!
        assertFalse(approximate.precise)
        assertTrue(approximate.allTheTime)
        assertTrue(approximate.adId)
    }

    @Test
    fun aManifestThatAsksForNoLocationIsNotListed() {
        assertNull(LocationAccess.asking("a", null))
        assertNull(LocationAccess.asking("a", arrayOf("android.permission.INTERNET", LocationAccess.AD_ID)))
        // Background alone asks for nothing Android can grant.
        assertNull(LocationAccess.asking("a", arrayOf(LocationAccess.BACKGROUND)))
        assertEquals(Triple("a", false, false), LocationAccess.asking("a", arrayOf(LocationAccess.COARSE)))
        assertEquals(
            Triple("a", true, true),
            LocationAccess.asking("a", arrayOf(LocationAccess.FINE, LocationAccess.BACKGROUND, LocationAccess.AD_ID))
        )
    }

    @Test
    fun aPhoneThatWouldNotListItsAppsSaysSo() {
        val fact = LocationAccess.fact(null)
        assertEquals("Not readable", fact.value)
        assertNull(fact.severity)
        assertEquals(LocationAccess.ID, fact.id)
    }

    @Test
    fun noHolderIsInOrder() {
        val fact = LocationAccess.fact(LocationAccess.Reading(emptyList()))
        assertEquals("No app", fact.value)
        assertNull(fact.severity)
        assertNull(fact.answer)
    }

    @Test
    fun appsThatReadItOnlyWhileInUseAreListedWithoutAsking() {
        val fact = LocationAccess.fact(LocationAccess.Reading(listOf(maps, bank)))
        assertEquals("2 while in use", fact.value)
        assertNull(fact.severity)
        assertNull(fact.answer)
        assertEquals(Settings.ACTION_LOCATION_SOURCE_SETTINGS, fact.fixAction)
        assertTrue(fact.detail!!, "Only while in use (1 approximately): Bank and Open Maps." in fact.detail!!)
    }

    @Test
    fun anAppWithLocationAllTheTimeIsToBeLookedAt() {
        val fact = LocationAccess.fact(LocationAccess.Reading(listOf(maps, weather, bank, game)))
        assertEquals("2 all the time · 2 while in use", fact.value)
        assertEquals(Severity.LOW, fact.severity)
        val detail = fact.detail!!
        // Named in alphabetical order, whatever order the phone listed them in.
        assertTrue(detail, detail.startsWith("Block Crush and Sunny Weather can read where this phone is all the time, with the app closed."))
        // Only the one that asks for the advertising ID is named for it.
        assertTrue(detail, "Sunny Weather can also read the phone's advertising ID" in detail)
        assertTrue(detail, "Clairix cannot see what an app does with what it reads" in detail)
        assertTrue(detail, "Apps that came with the phone are not listed." in detail)
        assertEquals(LocationAccess.ANSWER_REVIEWED, fact.answer!!.id)
        assertEquals("I have looked at these", fact.answer!!.label)
        assertEquals(Settings.ACTION_LOCATION_SOURCE_SETTINGS, fact.fixAction)
    }

    @Test
    fun oneAppIsSpokenOfAsOne() {
        val fact = LocationAccess.fact(LocationAccess.Reading(listOf(weather)))
        assertEquals("1 all the time", fact.value)
        val detail = fact.detail!!
        assertTrue(detail, detail.startsWith("Sunny Weather can read"))
        assertTrue(detail, "It can also read the phone's advertising ID" in detail)
        assertTrue(detail, "Ask of it whether" in detail)
        assertEquals("I have looked at it", fact.answer!!.label)
        // No advertising ID, no sentence about it.
        assertFalse("advertising ID" in LocationAccess.fact(LocationAccess.Reading(listOf(game))).detail!!)
    }

    @Test
    fun onceLookedAtTheRowIsQuietUntilAnotherAppGainsTheAccess() {
        val looked = setOf(weather.packageName, game.packageName)
        val quiet = LocationAccess.fact(LocationAccess.Reading(listOf(weather, game, maps), looked))
        assertNull(quiet.severity)
        assertNull(quiet.answer)
        assertEquals("2 all the time · 1 while in use", quiet.value)
        assertTrue(quiet.detail!!, "All the time, and looked at by you: Block Crush and Sunny Weather." in quiet.detail!!)

        val tracker = holder("com.example.coupons", "Coupons", always = true, adId = true)
        val again = LocationAccess.fact(LocationAccess.Reading(listOf(weather, game, maps, tracker), looked))
        assertEquals(Severity.LOW, again.severity)
        // Only the new one is asked about; the others are said to have been looked at.
        assertTrue(again.detail!!, again.detail!!.startsWith("Coupons can read where this phone is all the time"))
        assertTrue(again.detail!!, "Already looked at by you: Block Crush and Sunny Weather." in again.detail!!)
        assertNotNull(again.answer)

        // An app that lost the access and was removed from the list changes nothing.
        assertNull(LocationAccess.fact(LocationAccess.Reading(listOf(weather, maps), looked)).severity)
    }

    @Test
    fun aLongListIsCutShortAndSaysHowManyAreLeftOut() {
        val many = (1..12).map { holder("com.example.app$it", "App %02d".format(it), always = true) }
        val detail = LocationAccess.fact(LocationAccess.Reading(many)).detail!!
        assertTrue(detail, detail.startsWith("App 01, App 02, App 03, App 04, App 05, App 06, App 07, App 08 and 4 more can read"))
    }
}
