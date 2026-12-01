package app.clairix.analysis

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import app.clairix.HealthFact
import app.clairix.Severity
import app.clairix.Store
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Which apps can read where this phone is, and Phone check's row for it.
 *
 * The location data that is bought and sold, by advertisers, by brokers and by the agencies that
 * buy from brokers instead of asking a court, comes from ordinary apps: the owner allowed a
 * weather app or a game to read the phone's position, and the app or an advertising kit inside it
 * passed the position on. Nothing on the phone is broken into, so the stalkerware check has
 * nothing to find. What can be shown is who holds the access:
 *
 *  - **All the time.** The app holds ACCESS_BACKGROUND_LOCATION and can read the position with
 *    the app closed. This is the access a record of someone's days is made from, and the one the
 *    row asks the owner to look at.
 *  - **While in use**, precise or approximate.
 *  - **The advertising ID.** An app built for Android 13 or later can read it only if its manifest
 *    asks for com.google.android.gms.permission.AD_ID. It is the number location records are
 *    filed under when they are sold (the US Federal Trade Commission's complaint against Kochava
 *    describes coordinates sold with each phone's advertising ID), so an app that holds both can
 *    tie a position to one phone across every other app that does the same.
 *
 * Clairix cannot see what an app does with what it reads: an app listed here may send nothing
 * anywhere. Apps that came with the phone are left out, as they are from the stalkerware check;
 * they cannot be removed, and a list with the maps app and the dialler in it would not be read.
 *
 * The row is LOW while an app with the access all the time has not been looked at, and the owner
 * can say they have looked: it stays quiet after that until another app gains the access. The
 * judging is plain Kotlin so it can be tested; [read] asks the phone.
 */
internal object LocationAccess {

    const val ID = "location_access"
    const val ANSWER_REVIEWED = "location_access_reviewed"
    internal const val FILE = "location_access.json"

    const val FINE = "android.permission.ACCESS_FINE_LOCATION"
    const val COARSE = "android.permission.ACCESS_COARSE_LOCATION"
    const val BACKGROUND = "android.permission.ACCESS_BACKGROUND_LOCATION"
    const val AD_ID = "com.google.android.gms.permission.AD_ID"

    /** One app that can read the position now. [precise] is false for approximate only. */
    data class Holder(
        val packageName: String,
        val label: String,
        val precise: Boolean,
        val allTheTime: Boolean,
        val adId: Boolean
    )

    /** Every app that holds the access, and the ones with it all the time that the owner has looked at. */
    data class Reading(val holders: List<Holder>, val reviewed: Set<String> = emptySet())

    /**
     * What Android has granted an app, as a holder; null when it can read no position. Background
     * access means nothing without one of the other two, which is how Android grants it.
     */
    fun holder(packageName: String, label: String, fine: Boolean, coarse: Boolean, background: Boolean, adId: Boolean): Holder? =
        if (!fine && !coarse) null else Holder(packageName, label, precise = fine, allTheTime = background, adId = adId)

    fun fact(reading: Reading?): HealthFact {
        if (reading == null) return HealthFact(
            ID, CATEGORY, LABEL, "Not readable",
            detail = "Android did not list the apps on this phone. Look yourself: $WHERE."
        )
        val sorted = reading.holders.sortedBy { it.label.lowercase(Locale.ROOT) }
        val always = sorted.filter { it.allTheTime }
        val inUse = sorted.filterNot { it.allTheTime }
        if (sorted.isEmpty()) return HealthFact(
            ID, CATEGORY, LABEL, "No app",
            detail = "No app you installed can read where this phone is. Apps that came with the phone are not listed."
        )
        val value = listOfNotNull(
            if (always.isNotEmpty()) "${always.size} all the time" else null,
            if (inUse.isNotEmpty()) "${inUse.size} while in use" else null
        ).joinToString(" · ")
        val unreviewed = always.filter { it.packageName !in reading.reviewed }
        if (unreviewed.isEmpty()) return HealthFact(
            ID, CATEGORY, LABEL, value,
            detail = listOfNotNull(
                if (always.isNotEmpty()) "All the time, and looked at by you: ${names(always)}." else null,
                inUseLine(inUse),
                "Clairix cannot see what an app does with your location. Change any of them here: $WHERE."
            ).joinToString(" "),
            fixAction = Settings.ACTION_LOCATION_SOURCE_SETTINGS
        )
        val one = unreviewed.size == 1
        val withAdId = unreviewed.filter { it.adId }
        return HealthFact(
            ID, CATEGORY, LABEL, value, Severity.LOW,
            listOfNotNull(
                "${names(unreviewed)} can read where this phone is all the time, with the app closed.",
                adIdLine(withAdId, of = unreviewed.size),
                "The location data that is bought and sold comes from ordinary apps, weather apps and games among " +
                    "them, and Clairix cannot see what an app does with what it reads. Ask of ${if (one) "it" else "each one"} " +
                    "whether it needs your location while it is closed. If not, change it to \"Allow only while using " +
                    "the app\" or \"Don't allow\": $WHERE.",
                (always - unreviewed.toSet()).takeIf { it.isNotEmpty() }?.let { "Already looked at by you: ${names(it)}." },
                inUseLine(inUse),
                "Apps that came with the phone are not listed."
            ).joinToString(" "),
            fixAction = Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            answer = HealthFact.Answer(ANSWER_REVIEWED, if (one) "I have looked at it" else "I have looked at these")
        )
    }

    private fun adIdLine(withAdId: List<Holder>, of: Int): String? {
        if (withAdId.isEmpty()) return null
        val who = when {
            withAdId.size == of && of == 1 -> "It"
            withAdId.size == of -> "They"
            else -> names(withAdId)
        }
        return "$who can also read the phone's advertising ID, the number that ties location records sold by " +
            "different apps to one phone. Deleting the advertising ID (search Settings for \"advertising ID\") cuts that tie."
    }

    private fun inUseLine(inUse: List<Holder>): String? {
        if (inUse.isEmpty()) return null
        val approximate = inUse.count { !it.precise }
        val kind = when (approximate) {
            0 -> ""
            inUse.size -> ", approximately"
            else -> " ($approximate approximately)"
        }
        return "Only while in use$kind: ${names(inUse)}."
    }

    /** Up to [MAX_NAMED] names, then how many are left out: a phone can have dozens. */
    private fun names(list: List<Holder>): String {
        val shown = list.take(MAX_NAMED).map { it.label }
        val rest = list.size - shown.size
        return when {
            rest > 0 -> shown.joinToString(", ") + " and $rest more"
            shown.size <= 1 -> shown.joinToString()
            else -> shown.dropLast(1).joinToString(", ") + " and " + shown.last()
        }
    }

    // ── What the owner has looked at ─────────────────────────────────────────────

    @Volatile private var store: Store? = null

    private fun store(context: Context): Store =
        store ?: synchronized(this) { store ?: Store(context.applicationContext, FILE).also { store = it } }

    /** The apps with the access all the time when the owner last said they had looked. */
    fun reviewed(context: Context): Set<String> {
        val s = store(context)
        return synchronized(s) {
            val list = s.load { JSONObject() }.optJSONArray("reviewed") ?: return@synchronized emptySet()
            (0 until list.length()).mapNotNull { list.optString(it).takeIf { p -> p.isNotEmpty() } }.toSet()
        }
    }

    /**
     * Acts on the row's answer: the apps that hold the access all the time right now are the ones
     * looked at. False when [id] is not this row's, or the phone would not list its apps. File I/O.
     */
    fun answer(context: Context, id: String, now: Long = System.currentTimeMillis()): Boolean {
        if (id != ANSWER_REVIEWED) return false
        val always = read(context)?.holders?.filter { it.allTheTime } ?: return false
        val s = store(context)
        synchronized(s) {
            s.load { JSONObject() }
            s.json.put("reviewed", JSONArray(always.map { it.packageName })).put("reviewedAt", now)
            s.markDirty()
            s.flush()
        }
        return true
    }

    fun clear(context: Context) {
        val s = store(context)
        synchronized(s) {
            s.discardUnread()
            s.replace(JSONObject())
        }
    }

    // ── Asking the phone ─────────────────────────────────────────────────────────

    /**
     * Asks the phone. Null when it would not list its apps. Which apps ask for location at all is
     * listed again only when a package has changed ([PackageManager.getChangedPackages]), since
     * Phone check runs every thirty seconds; what each has been granted is read every time, so a
     * permission the owner changes shows at once.
     */
    fun read(context: Context): Reading? {
        val app = context.applicationContext
        val pm = app.packageManager
        val self = app.packageName
        val asking = requesters(pm) ?: return null
        val holders = asking.filter { it.packageName != self }.mapNotNull { a ->
            holder(
                a.packageName, a.packageName,
                fine = granted(pm, FINE, a.packageName),
                coarse = granted(pm, COARSE, a.packageName),
                background = a.background && granted(pm, BACKGROUND, a.packageName),
                adId = a.adId
            )
        }
        return Reading(
            holders.map { it.copy(label = StalkwareScanner.appLabel(app, it.packageName)) },
            runCatching { reviewed(app) }.getOrDefault(emptySet())
        )
    }

    private fun granted(pm: PackageManager, permission: String, packageName: String): Boolean =
        runCatching { pm.checkPermission(permission, packageName) == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    /** An installed app, not part of the system, whose manifest asks for a location permission. */
    private data class Asking(val packageName: String, val background: Boolean, val adId: Boolean)

    /** What a manifest's permission list says about an app; null when it asks for no location. */
    internal fun asking(packageName: String, requested: Array<String>?): Triple<String, Boolean, Boolean>? {
        if (requested == null || (FINE !in requested && COARSE !in requested)) return null
        return Triple(packageName, BACKGROUND in requested, AD_ID in requested)
    }

    @Volatile private var cache: Pair<Int, List<Asking>>? = null

    private fun requesters(pm: PackageManager): List<Asking>? {
        val cached = cache
        val changed = runCatching { pm.getChangedPackages(cached?.first ?: 0) }.getOrNull()
        if (cached != null && changed == null) return cached.second
        val packages = runCatching { installedWithPermissions(pm) }.getOrNull() ?: return cached?.second
        val asking = packages.mapNotNull { p ->
            val flags = p.applicationInfo?.flags ?: return@mapNotNull null
            if (flags and ApplicationInfo.FLAG_SYSTEM != 0) return@mapNotNull null
            asking(p.packageName, p.requestedPermissions)?.let { (name, background, adId) -> Asking(name, background, adId) }
        }
        cache = (changed?.sequenceNumber ?: cached?.first ?: 0) to asking
        return asking
    }

    private fun installedWithPermissions(pm: PackageManager): List<PackageInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        }

    private const val MAX_NAMED = 8
    private const val CATEGORY = "Access"
    private const val LABEL = "Apps with your location"
    private const val WHERE = "Settings → Location → App location permissions"
}
