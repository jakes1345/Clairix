package app.clairix.security

import java.text.DateFormat
import java.util.Date

/**
 * Comms menu → "Before a border": what to set in Clairix, and what to do with the
 * phone, before a border or a checkpoint where it may be taken out of your hands,
 * searched, or unlocked in front of someone.
 *
 * Clairix already has what the moment needs (a passcode, a duress code, a wipe, a
 * recovery file, the unlock ledger); what was missing is one place that ties them to
 * it and says, for each, how this phone is set now. The rows Clairix can check show
 * what it read; the rest are things only the person travelling can do.
 *
 * Two rules the list keeps:
 *
 *  - **Nothing is recorded.** A page that remembered which rows were ticked would
 *    leave, on the phone about to be inspected, a note that its owner prepared for
 *    the inspection. The rows are read fresh each time the page opens and nothing
 *    about it is written anywhere.
 *  - **No legal advice.** What an officer may demand and what refusing costs differ
 *    by country and by whether the traveller is a citizen there. The first row says
 *    to find out, and says nothing about what the answer is.
 *
 * Every sentence about what Clairix does is the README's, checked against the code
 * it describes: the wipe and the duress code (security/Wiper.kt, security/AppLock.kt),
 * the recovery file (comms/RecoveryFile.kt), discreet mode (security/DiscreetMode.kt)
 * and the unlock ledger (security/UnlockLedger.kt). The rows are plain Kotlin so
 * they can be tested; the page is BorderChecklistPage.kt.
 */
object BorderChecklist {

    /** What Clairix read of its own settings and the phone's when the page opened. */
    data class Phone(
        /** Whether Clairix has its own passcode. */
        val appPasscode: Boolean,
        /** Whether a fingerprint or face opens Clairix. */
        val appBiometric: Boolean,
        val duressCode: Boolean,
        /** Wrong passcodes in a row before Clairix wipes itself; 0 when they only lock it out. */
        val wipeAfter: Int,
        val discreet: Boolean,
        /** Whether this edition may change its home-screen name (the Google Play edition may not). */
        val disguiseAllowed: Boolean,
        /** Whether the phone itself has a PIN, pattern or password. */
        val screenLock: Boolean,
        /** Whether a fingerprint or face is enrolled on the phone; null when Android would not say. */
        val phoneBiometrics: Boolean?,
        /** Whether this phone has a Clairix number; the recovery file means nothing without one. */
        val hasNumber: Boolean,
        /** When a recovery file was last saved from this phone; 0 for never. */
        val recoverySavedAt: Long,
        /** The full app, with Phone check and the unlock ledger; false for the comms-only edition. */
        val fullEdition: Boolean,
        /** Whether the unlock ledger is recording. Read only in the full edition. */
        val unlockLedger: Boolean
    )

    enum class Section(val title: String) {
        BEFORE("Before you travel"),
        CROSSING("At the checkpoint"),
        AFTER("Afterwards")
    }

    /** How a row stands. YOURS is a row only the traveller can do: Clairix cannot see it and does not ask. */
    enum class State { DONE, TO_DO, NOTE, YOURS }

    /**
     * One row: [value] is what Clairix read ("Set", "Not set"), null for a [State.YOURS]
     * row; [where] is the path to the setting inside Clairix or Android, null when
     * there is nothing to open.
     */
    data class Row(
        val id: String,
        val section: Section,
        val title: String,
        val state: State,
        val value: String?,
        val text: String,
        val where: String? = null
    )

    const val ROW_LAW = "law"
    const val ROW_CARRY = "carry"
    const val ROW_RECOVERY = "recovery"
    const val ROW_PASSCODE = "passcode"
    const val ROW_DURESS = "duress"
    const val ROW_WIPE_LIMIT = "wipe_limit"
    const val ROW_APP_BIOMETRIC = "app_biometric"
    const val ROW_DISCREET = "discreet"
    const val ROW_PRESENCE = "presence"
    const val ROW_SCREEN_LOCK = "screen_lock"
    const val ROW_POWER_OFF = "power_off"
    const val ROW_PHONE_BIOMETRICS = "phone_biometrics"
    const val ROW_UNLOCKS = "unlocks"
    const val ROW_CHECK_AFTER = "check_after"

    private const val PASSCODE_PAGE = "Settings → App passcode"

    /** The checklist for a phone that reads as [p], in the order to work through it. */
    fun rows(p: Phone, formatDate: (Long) -> String = ::mediumDate): List<Row> = before(p, formatDate) + crossing(p) + after(p)

    private fun before(p: Phone, formatDate: (Long) -> String): List<Row> =
        plans() + listOfNotNull(recovery(p, formatDate)) + lock(p) + appearance(p)

    /** What only the traveller can decide, first. */
    private fun plans(): List<Row> {
        val out = ArrayList<Row>()
        out += Row(
            ROW_LAW, Section.BEFORE, "Find out what you can be asked for", State.YOURS, null,
            "What an officer may demand, and what refusing costs, depends on the country and on whether you are a " +
                "citizen there. In some places you can be told to unlock a phone or give its passcode; in others " +
                "refusing means the phone is kept, or you are turned back. Read a current guide for the border you are " +
                "crossing before you go, and decide now what you will do if you are asked. Clairix cannot tell you what " +
                "the law is."
        )
        out += Row(
            ROW_CARRY, Section.BEFORE, "Decide what crosses with you", State.YOURS, null,
            "What is not on the phone cannot be read from it. A phone that has never held what you want to protect has " +
                "nothing to give up, which is why some people travel with a second, plain phone. If this is the phone " +
                "you take, the rows below are about what Clairix still holds when someone else is holding it."
        )
        return out
    }

    /** The recovery file, for a phone with a Clairix number: a wipe without one loses the number's keys and contacts. */
    private fun recovery(p: Phone, formatDate: (Long) -> String): Row? {
        if (!p.hasNumber) return null
        val saved = p.recoverySavedAt > 0L
        return Row(
                ROW_RECOVERY, Section.BEFORE, "Recovery file", if (saved) State.DONE else State.TO_DO,
                if (saved) "Saved ${formatDate(p.recoverySavedAt)}" else "None saved",
                "A wipe deletes your number, keys, contacts and messages. A recovery file saved first brings back the " +
                    "keys, contacts and groups, not the messages: under the same number while the relay still has it, " +
                    "and under a new one, which your contacts are told, after a wipe. Save one, and leave the file and " +
                    "its code somewhere that is not crossing with you." +
                    (if (saved) " Contacts and groups added since the date above are not in it." else ""),
                "Comms settings → Recovery file"
            )
    }

    /** Clairix's own lock: the passcode, the duress code, what wrong passcodes do, and biometrics. */
    private fun lock(p: Phone): List<Row> {
        val out = ArrayList<Row>()
        out += Row(
            ROW_PASSCODE, Section.BEFORE, "App passcode", if (p.appPasscode) State.DONE else State.TO_DO,
            if (p.appPasscode) "Set" else "Not set",
            "Without a passcode of its own, Clairix opens for anyone holding the phone unlocked, and everything in it " +
                "can be read.",
            PASSCODE_PAGE
        )
        out += Row(
            ROW_DURESS, Section.BEFORE, "Duress code", if (p.duressCode) State.DONE else State.TO_DO,
            if (p.duressCode) "Set" else "Not set",
            "A second passcode for Clairix's lock screen, for when you are made to open the app in front of someone. " +
                "Typed there, it wipes Clairix while looking like a wrong passcode; from then on that code opens it, " +
                "empty. Clairix then looks unused, not absent: it will not fool someone who knows you use it." +
                (if (!p.appPasscode) " It needs the app passcode first." else ""),
            "$PASSCODE_PAGE → Duress code"
        )
        out += Row(
            ROW_WIPE_LIMIT, Section.BEFORE, "Wrong passcodes", State.NOTE,
            when {
                !p.appPasscode -> "No passcode"
                p.wipeAfter > 0 -> "Wipe after ${p.wipeAfter}"
                else -> "Lock out only"
            },
            if (p.wipeAfter > 0 && p.appPasscode) {
                "${p.wipeAfter} wrong ${if (p.wipeAfter == 1) "passcode" else "passcodes in a row"} " +
                    "${if (p.wipeAfter == 1) "wipes" else "wipe"} Clairix, whoever types them. That protects it from " +
                    "someone guessing, and means a wipe can also happen by mistake: have the recovery file first."
            } else {
                "Wrong passcodes only make Clairix wait longer before the next try, up to an hour, so someone with the " +
                    "phone and enough time can keep trying. A limit makes that many wrong passcodes in a row wipe it instead."
            },
            "$PASSCODE_PAGE → Wrong passcode limit"
        )
        out += Row(
            ROW_APP_BIOMETRIC, Section.BEFORE, "Biometric unlock for Clairix", if (p.appBiometric) State.TO_DO else State.DONE,
            if (p.appBiometric) "On" else "Off",
            "A finger can be pressed to a phone, or the phone held up to a face, by someone else. A passcode has to be " +
                "told." + (if (p.appBiometric) " Turn it off for the journey." else ""),
            "$PASSCODE_PAGE → Biometric unlock"
        )
        return out
    }

    /** How Clairix looks to someone glancing through the phone, and what to do if being seen with it is the risk. */
    private fun appearance(p: Phone): List<Row> {
        val out = ArrayList<Row>()
        out += Row(
            ROW_DISCREET, Section.BEFORE, "Discreet mode", State.NOTE, if (p.discreet) "On" else "Off",
            "With it on, notifications say only \"New notification\" and the lock screen of Clairix shows no logo" +
                (if (p.disguiseAllowed) ", and the home screen can show \"Compass\" or \"Notes\" instead of Clairix. "
                else ". This edition keeps its icon and name on the home screen, as Google Play requires. ") +
                "Android's own list of apps names Clairix either way: it stops a glance, not a search.",
            "Settings → Discreet mode"
        )
        out += Row(
            ROW_PRESENCE, Section.BEFORE, "If having Clairix at all is the risk", State.YOURS, null,
            "A wipe empties Clairix and leaves it installed, and Android's settings still show that it was used. If " +
                "its presence is what would put you in danger, save a recovery file, wipe, and uninstall it before " +
                "you travel. Install it again when you are through.",
            "Comms menu → Wipe Clairix"
        )
        return out
    }

    private fun crossing(p: Phone): List<Row> {
        val out = ArrayList<Row>()
        out += Row(
            ROW_SCREEN_LOCK, Section.CROSSING, "The phone's own screen lock", if (p.screenLock) State.DONE else State.TO_DO,
            if (p.screenLock) "Set" else "Not set",
            if (p.screenLock) "The phone has a PIN, pattern or password. Switching it off, below, is what makes that count."
            else "The phone has no PIN, pattern or password, so everything on it outside Clairix opens for whoever " +
                "holds it, and switching it off protects nothing. Set one in Android's settings.",
            "Android settings → Security"
        )
        out += Row(
            ROW_POWER_OFF, Section.CROSSING, "Switch the phone off before you reach it", State.YOURS, null,
            "A phone that has been switched off, and not unlocked since, keeps the keys to its storage out of memory, " +
                "so the tools used to read a locked phone get far less from it. Fingerprint and face unlock do not " +
                "work until the passcode has been typed once. Switch it off; locking the screen is not the same."
        )
        if (p.phoneBiometrics != false) {
            out += Row(
                ROW_PHONE_BIOMETRICS, Section.CROSSING, "Fingerprint or face unlock on the phone", State.NOTE,
                when (p.phoneBiometrics) {
                    true -> "Enrolled"
                    else -> "Not readable"
                },
                "If you are told to switch the phone on, it asks for the passcode first, not a finger or a face. If it " +
                    "was never off, Android's Lockdown does the same without a restart: hold the power button and " +
                    "choose Lockdown. Some phones show it only after it is switched on in their lock screen settings; " +
                    "look for it before you travel."
            )
        }
        return out
    }

    private fun after(p: Phone): List<Row> {
        val out = ArrayList<Row>()
        if (p.fullEdition) {
            out += Row(
                ROW_UNLOCKS, Section.AFTER, "Unlock ledger", if (p.unlockLedger) State.DONE else State.TO_DO,
                if (p.unlockLedger) "Recording" else "Off",
                "If the phone leaves your sight, the ledger shows each time it was unlocked, each failed try, and a " +
                    "change of its lock while it was gone. It records only while it is on, so it has to be switched on " +
                    "before you travel.",
                "Activity → Unlocks"
            )
        }
        out += Row(
            ROW_CHECK_AFTER, Section.AFTER, "If the phone was taken away, check it", State.YOURS, null,
            (if (p.fullEdition) "Run Phone check: it shows an added certificate, USB debugging switched on and every app " +
                "installed since, and the timeline shows a fingerprint or face enrolled while the phone was away. " else "") +
                "No app can clear a phone that was out of your hands and connected to something: what works below " +
                "Android is out of its sight. If what you carry matters that much, treat the phone as no longer " +
                "yours, and change the passwords of the accounts on it from another device."
        )
        return out
    }

    /** How many of the rows Clairix can check are still to do. */
    fun toDo(rows: List<Row>): Int = rows.count { it.state == State.TO_DO }

    private fun mediumDate(ts: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(ts))
}
