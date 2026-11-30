package app.clairix

import app.clairix.detect.DultResult
import app.clairix.detect.TirePressure

enum class Threat { NONE, LOW, MEDIUM, HIGH, CRITICAL }

enum class Severity { LOW, MEDIUM, HIGH, CRITICAL }

enum class FollowConfidence { NONE, NO_POSITION, NOT_MOVED_ENOUGH, CONFIRMED }

data class TrackerType(
    val id: String,
    val label: String,
    val brand: String,
    val threat: Threat,
    val notes: String
)

data class LatLon(val lat: Double, val lon: Double)

data class Detection(
    val key: String,
    val address: String,
    val name: String,
    val rssi: Int,
    val tracker: TrackerType?,
    val threat: Threat,
    val score: Int,
    val firstSeen: Long,
    val lastSeen: Long,
    val sightings: Int,
    val persistent: Boolean,
    val following: Boolean,
    val confidence: FollowConfidence,
    val displacementM: Double,
    val places: Int,
    val rotations: Int,
    val addresses: Int,
    val approxMetres: Double?,
    val points: List<LatLon> = emptyList(),
    /** Our position at the most recent sighting; [points] are distinct places, not a timeline. */
    val lastHeardAt: LatLon? = null,
    /** Name the device put in its own advertisement (cleaned), or null when it sent none. */
    val advertisedName: String? = null,
    /** Maker resolved from the Bluetooth SIG company ID, e.g. "Apple"; null when not advertised. */
    val manufacturer: String? = null,
    /** Human names of the advertised services / payload types, e.g. ["Nearby Info", "Battery"]. */
    val services: List<String> = emptyList(),
    /** "Classic", "BLE", "Dual" or "Unknown", from [android.bluetooth.BluetoothDevice.getType]. */
    val radio: String = "BLE",
    /** "public", "random static", "resolvable private (rotates)"… when the stack reports it. */
    val addressKind: String? = null,
    /**
     * What the tracker said about itself over the DULT non-owner service, when it was
     * asked. A tracker that answers is by definition away from its owner; one that
     * refuses the connection ([DultResult.error] set, nothing answered) is probably not.
     */
    val dult: DultResult? = null,
    /**
     * When a reading of this tracker as "owner nearby" gave way to one as separated
     * from its owner, or 0: the moment, for a tag riding along, it stopped being
     * somebody's keys.
     */
    val separatedAt: Long = 0L,
    /**
     * When the owner marked it found ("I found it"), or 0. A found device no longer
     * counts as on you anywhere (the Trackers hero, the hub, the map); it stays on the
     * list, the timeline and the evidence report. See [app.clairix.analysis.Tracker.resolve].
     */
    val resolvedAt: Long = 0L,
    /**
     * The latest reading of a Bluetooth tire pressure sensor: its fixed ID, wheel,
     * pressure and temperature. Null for anything that is not one.
     */
    val tire: TirePressure.Reading? = null
) {
    val identified: Boolean get() = tracker != null

    /** Marked found by the owner; see [resolvedAt]. */
    val resolved: Boolean get() = resolvedAt != 0L

    /** "Apple AirTag · serial 3f9a1c2e…" when the tracker identified itself over DULT. */
    val dultLabel: String? get() {
        val d = dult ?: return null
        if (!d.answered) return null
        val parts = ArrayList<String>(2)
        d.label?.let { parts.add(it) }
        d.serialHash?.let { parts.add("serial ${it.take(8)}…") }
        return parts.joinToString(" · ").ifEmpty { null }
    }

    /**
     * One-line description for the list row when no tracker signature matched:
     * "Apple · BLE · Nearby Info / Battery". Falls back to what is known.
     */
    val summary: String get() {
        val parts = ArrayList<String>(3)
        parts.add(manufacturer ?: "Unknown manufacturer")
        parts.add(radio)
        if (services.isNotEmpty()) {
            val shown = services.take(3).joinToString(" / ")
            parts.add(if (services.size > 3) "$shown +${services.size - 3}" else shown)
        }
        return parts.joinToString(" · ")
    }
}

data class ScanStatus(
    val scanning: Boolean = false,
    val bluetoothOn: Boolean = true,
    val hasFix: Boolean = false,
    val moving: Boolean = false,
    val lat: Double? = null,
    val lon: Double? = null,
    val travelledM: Double = 0.0,
    /** When the fix in [lat]/[lon] was taken ([app.clairix.analysis.Fix.time]); 0 before the first. */
    val fixAt: Long = 0L,
    /** That fix's accuracy in metres, when it reported one. */
    val fixAccuracyM: Float? = null,
    val error: String? = null,
    val nearbyCount: Int = 0,  // total BLE devices in range including transient ones
    /** When the last Bluetooth advertisement reached the scanner; 0 before the first. */
    val lastPacketAt: Long = 0L,
    /** Packets whose handling threw since the service started; shown on the Trackers details card. */
    val packetErrors: Int = 0,
    /**
     * True when the scanner was on and ended without the owner stopping it (an
     * update, a kill, a battery manager); [stoppedAt] is when it was lost.
     */
    val stoppedBySystem: Boolean = false,
    val stoppedAt: Long = 0L,
    /**
     * The scanner service is running, whether or not [scanning] (the Bluetooth scan)
     * is: with Bluetooth off, a failed scan or no Nearby permission it still polls the
     * cell, looks at Wi-Fi and checks the phone, and publishes what the tabs show.
     */
    val serviceRunning: Boolean = false
)

// --- Cellular / IMSI catcher ------------------------------------------------

/** Radio access technology, ranked so a forced downgrade can be recognised. */
enum class Rat(val label: String, val rank: Int) {
    UNKNOWN("unknown", 0),
    GSM("2G GSM", 2),
    CDMA("2G CDMA", 2),
    UMTS("3G UMTS", 3),
    LTE("4G LTE", 4),
    NR5G("5G NR", 5)
}

data class ServingCell(
    val mcc: String?,
    val mnc: String?,
    val tac: String?,
    val cellId: String,
    val rat: Rat,
    val signalDbm: Int?,
    val neighbors: Int?,
    val ts: Long,
    /**
     * GSM / LTE timing advance as reported by the modem, or null when the
     * technology (UMTS, NR) or the modem does not expose it. Zero means the
     * transmitter is within one TA step of you — ~550 m on GSM, ~78 m on LTE.
     */
    val timingAdvance: Int? = null,
    /** Signal quality 0..4 as the platform's own bar count (unknown = null). */
    val bars: Int? = null,
    /** Physical cell id (LTE/NR) or primary scrambling code (UMTS) / BSIC (GSM). */
    val pci: Int? = null,
    /** Channel number: EARFCN (LTE), NR-ARFCN, UARFCN (UMTS) or ARFCN (GSM). */
    val arfcn: Int? = null,
    /** Operating band with its frequency, e.g. "B3 · 1800 MHz" or "n78 · 3500 MHz". */
    val band: String? = null,
    /** LTE channel bandwidth in kHz, when the modem reports it. */
    val bandwidthKhz: Int? = null,
    /** LTE/NR reference-signal quality, dB. */
    val rsrq: Int? = null,
    /** LTE RSSNR / NR SS-SINR, dB. */
    val sinr: Int? = null,
    /**
     * True when a voice call was up or ringing as this reading was taken, or ended
     * less than a minute before it; CellMonitor reads it from the audio mode, which
     * needs no permission. A phone without VoLTE drops to 3G or 2G for every call —
     * circuit-switched fallback — so the heuristics a call can trip have to know the
     * reading was taken in one.
     */
    val inCall: Boolean = false
) {
    val key: String get() = "${mcc ?: "?"}-${mnc ?: "?"}-${tac ?: "?"}-$cellId"

    /** The decoded carrier for this cell's PLMN, or null when the table has no entry. */
    val plmnCarrier: String? get() = Plmn.carrier(mcc, mnc)
}

/** A cell the modem hears but is not camped on. */
data class NeighborCell(
    val rat: Rat,
    /** Whatever identifies it: PCI on LTE/NR, PSC on UMTS, CID or BSIC on GSM. */
    val id: String,
    val signalDbm: Int?,
    val bars: Int?
)

/** What the radio as a whole reports, independent of the individual serving cell. */
data class RadioInfo(
    /** Name of the network currently registered on, as the modem reports it. */
    val operatorName: String? = null,
    /** Registered PLMN as "MCC-MNC". */
    val plmn: String? = null,
    /** Carrier the SIM belongs to. */
    val simOperatorName: String? = null,
    val simPlmn: String? = null,
    val roaming: Boolean = false,
    /** Data network type in the platform's words ("LTE", "NR", "HSPA+"…), when readable. */
    val dataNetworkType: String? = null,
    /** True while a mobile data connection is up. */
    val dataConnected: Boolean = false,
    val simState: String? = null,
    /** Dual SIM: how many active subscriptions. */
    val activeSims: Int = 0
)

data class CatcherFinding(
    val id: String,
    val severity: Severity,
    val title: String,
    val detail: String
)

data class CellStatus(
    val available: Boolean = false,
    val reason: String? = null,
    val cell: ServingCell? = null,
    val findings: List<CatcherFinding> = emptyList(),
    val score: Int = 0,
    val level: Threat = Threat.NONE,
    val mature: Boolean = false,
    /**
     * How far the baseline has come, 0..1, in separate visits to areas rather than
     * poll counts. The visit-gated heuristics need five or more visits to an area
     * before they can fire, so the bar is scaled to match what "Mature" means.
     */
    val maturity: Float = 0f,
    val knownCells: Int = 0,
    /** Separate visits recorded across every tracking area. */
    val visits: Int = 0,
    val radio: RadioInfo? = null,
    val neighbors: List<NeighborCell> = emptyList(),
    /**
     * True when the scanner service is running the IMSI-catcher heuristics against
     * the baseline. False when the reading came from the Activity's own snapshot
     * with the scanner off — the tower data is live but nothing is judging it.
     */
    val analysing: Boolean = false
)

// --- Timeline ---------------------------------------------------------------

enum class EventKind {
    FOLLOWING, CATCHER, NFC_TAG, SCAN_START, SCAN_STOP,
    WIFI_ANOMALY,
    /** BLE tracker persisting while cell anomaly is also active — correlated surveillance. */
    CORRELATED_SURVEILLANCE,
    /** A threat another member of one of the user's organisation groups shared. */
    SHARED_THREAT,
    /** An SOS the user (or a group member) sent to their groups. */
    PANIC,
    /** A fingerprint or face was enrolled on the phone since Clairix last checked. */
    BIOMETRIC_ENROLLED,
    /** The screen was being recorded or cast while a Clairix screen was showing. */
    SCREEN_RECORDING,
    /**
     * Someone got at the phone's lock: an unlock inside the owner's sleep window, the screen
     * lock changed, or the unlock ledger's device admin switched off.
     */
    UNLOCK_ANOMALY,
    /** A wireless or USB microphone appeared while nothing was playing or in a call. */
    AUDIO_ROUTE,
    /** The phone's clock is off the relay's, or automatic time is switched off. */
    CLOCK_DRIFT,
    /** Fixed surveillance hardware heard over radio: a plate reader's battery, a gunshot detector, a Flock hotspot. */
    INFRASTRUCTURE,
    /** An attack tool heard over radio: a Flipper Zero, or a flood of fake Bluetooth pairing requests. */
    ATTACK_TOOL,
    /** Satellite positioning spoofed, jammed or behaving unlike satellites. */
    GNSS,
    /** An inaudible beacon tone heard on the ultrasound page. */
    ULTRASOUND,
    /** Evidence the owner saved: a flagged app's details, from the sheet before its settings open or before the report is exported. */
    EVIDENCE,
    /** Any other platform-hardening alert. */
    PLATFORM,
    /**
     * A hidden-camera sweep finding, a magnetic anomaly or a photo the owner kept
     * of one. Stored by name, so events written with the kinds before it still load.
     */
    CAMERA
}

/**
 * One piece of surveillance infrastructure the radios have heard, kept while the
 * scanner runs so the Bluetooth page can list it; the timeline keeps the record.
 * [nearestKnownM] is the distance to the closest plate reader on the map list when
 * a fix was in hand and the list is on the phone, so the row can say whether this
 * is a mapped camera confirming itself or one the map does not have.
 */
data class InfrastructureSighting(
    val address: String,
    val kind: app.clairix.detect.SurveillanceHardware.Kind,
    val confidence: app.clairix.detect.SurveillanceHardware.Confidence,
    val rssi: Int,
    val firstSeen: Long,
    val lastSeen: Long,
    val sightings: Int,
    val evidence: List<String>,
    val lat: Double? = null,
    val lon: Double? = null,
    val nearestKnownM: Double? = null,
    val nearestKnownLabel: String? = null
)

// --- Platform hardening alerts ------------------------------------------------

/**
 * An alert raised by one of the platform monitors (biometric tripwire, screen
 * recording, unlock ledger, audio route, clock). Published through
 * [Registry.publishAlert], which also records it on the timeline as a
 * [TimelineEvent] of [kind] and posts a notification for MEDIUM and above.
 * [dedupeKey], when given, suppresses a repeat of the same alert within the
 * timeline's dedupe window so a standing condition is reported once, not every poll.
 */
data class Alert(
    val id: String,
    val ts: Long,
    val severity: Severity,
    val title: String,
    val detail: String,
    val kind: EventKind = EventKind.PLATFORM,
    val dedupeKey: String? = null,
    /** Where the phone was, for alerts about a place rather than about the phone; shown on the map. */
    val lat: Double? = null,
    val lon: Double? = null,
    /**
     * True for an alert raised on the screen the owner is looking at (an optical
     * or magnetic camera finding can only happen on the sweep screen): it goes on
     * the timeline and [Registry.alerts] like any other, and raises no notification.
     */
    val silent: Boolean = false
)

/**
 * The enrolment-bound Keystore key was invalidated: a biometric was added between
 * [previousCheckTs] (0 when this is the first check since the key was made) and
 * [timestamp].
 */
data class BiometricTripwireEvent(val timestamp: Long, val previousCheckTs: Long)

/**
 * Clairix's window was captured by a screen recording or cast. Android does not tell
 * a third-party app who is recording, so [packageName] is null unless the platform
 * happens to say.
 */
data class ScreenRecordingEvent(val timestamp: Long, val packageName: String?)

/**
 * A wireless or USB microphone the audio-route monitor noticed (analysis/AudioRouteMonitor):
 * one connected when scanning was switched on, listed and never alerted ([atStart]), or one
 * that connected while nothing was playing and no call was up, with the alert raised for it
 * ([alerted]: LOW on the timeline only, MEDIUM when it became the call audio with the screen off).
 */
data class AudioRouteEvent(
    val ts: Long,
    /** One of the [android.media.AudioDeviceInfo] TYPE_ constants. */
    val deviceType: Int,
    val deviceName: String,
    val productName: String,
    /** The Bluetooth address, or null for a USB microphone and one that reports none. */
    val address: String? = null,
    /** What "This is my headset" remembers it by: the Bluetooth address, or the kind and product name. */
    val key: String = if (address != null) "bt:$address" else "name:$deviceType:$productName",
    /** Connected already when scanning was switched on: listed, not alerted. */
    val atStart: Boolean = false,
    /** The alert raised for it, or null when it was only listed. */
    val alerted: Severity? = null
) {
    val deviceTypeLabel: String get() = when (deviceType) {
        7 -> "Bluetooth headset (SCO)"
        22 -> "USB headset"
        26 -> "LE Audio headset"
        30 -> "LE Audio broadcast"
        else -> "Audio input type $deviceType"
    }
}

/** What an unlock-ledger row records. Stored by name in the `event` column. */
enum class UnlockKind {
    /** The screen lock was passed (device admin callback). */
    PASSWORD_SUCCEEDED,
    /** A wrong PIN, pattern, password or biometric (device admin callback). */
    PASSWORD_FAILED,
    /** The screen lock credential was changed (device admin callback). */
    PASSWORD_CHANGED,
    /** The keyguard went away: the phone was unlocked (UsageStats). */
    KEYGUARD_HIDDEN,
    /** The keyguard came up: the phone locked (UsageStats). */
    KEYGUARD_SHOWN,
    /** The screen turned on (UsageStats). */
    SCREEN_INTERACTIVE,
    /** The screen turned off (UsageStats). */
    SCREEN_NON_INTERACTIVE,
    /** Clairix's device admin was enabled. */
    ADMIN_ENABLED,
    /** Clairix's device admin was disabled — someone turned the ledger off. */
    ADMIN_DISABLED;

    /** True for the kinds that mean someone got past the lock screen. */
    val isUnlock: Boolean get() = this == PASSWORD_SUCCEEDED || this == KEYGUARD_HIDDEN
}

/** One row of the unlock ledger. */
data class UnlockEvent(val id: Long, val ts: Long, val kind: UnlockKind, val extra: String?)

data class TimelineEvent(
    val id: String,
    val kind: EventKind,
    val ts: Long,
    val title: String,
    val detail: String,
    val severity: Severity,
    val lat: Double? = null,
    val lon: Double? = null,
    /**
     * A file kept with the event, named relative to the app's files directory: a
     * sealed photo from the camera sweep ([app.clairix.analysis.SweepPhotos]). Null
     * for every other event, and for every event stored before it existed. Deleted
     * with the event.
     */
    val attachment: String? = null
)

// --- NFC / HF RFID ----------------------------------------------------------

/**
 * Precise card profile resolved from ATQA + SAK bytes.
 * [hceCapable] = the phone can replay APDU conversations for this type via HCE.
 * MIFARE Classic / Ultralight / FeliCa / ISO 15693 use different protocols that
 * Android's HCE stack cannot emulate — the reader sees a different RF signal.
 */
enum class CardProfile(val label: String, val hceCapable: Boolean) {
    MIFARE_CLASSIC_1K("MIFARE Classic 1K", false),
    MIFARE_CLASSIC_4K("MIFARE Classic 4K", false),
    MIFARE_ULTRALIGHT("MIFARE Ultralight", false),
    MIFARE_DESFIRE("MIFARE DESFire", true),
    MIFARE_PLUS("MIFARE Plus SL3", true),
    ISO14443_4("ISO 14443-4", true),
    FELICA("FeliCa (NFC-F)", false),
    ISO15693("ISO 15693 (HF RFID)", false),
    EMV_VISA("Visa contactless", false),
    EMV_MASTERCARD("Mastercard contactless", false),
    EMV_AMEX("Amex contactless", false),
    EMV_OTHER("Payment card", false),
    UNKNOWN("Unknown", false)
}

/**
 * A tag read this session. It never carries the recorded APDU conversation: an
 * ordinary scan does not record one (it stops at identifying the card), and the
 * pairs captured by an explicit "Record for vault" re-tap live only in the
 * pending [PendingVaultCapture] and, once saved, in the encrypted [VaultCard].
 */
data class NfcTag(
    val uid: String,
    val techs: List<String>,
    val type: String,
    val payload: String?,
    val suspicious: Boolean,
    val note: String,
    val ts: Long,
    val atqa: String? = null,
    val sak: String? = null,
    val profile: CardProfile = CardProfile.UNKNOWN,
    val paymentNetwork: String? = null,
    val skimmerFlags: List<String> = emptyList()
)

/**
 * A card recorded by an explicit "Record for vault" re-tap, held only between the
 * capture and the moment the owner names it and saves it (or cancels). The recorded
 * ISO 14443-4 APDU pairs live here and, once saved, in the encrypted [VaultCard];
 * they are never kept in the scanned-tag list. Cleared when the vault locks.
 */
data class PendingVaultCapture(
    val uid: String,
    val profile: CardProfile,
    val type: String,
    val apduPairs: List<Pair<String, String>>
)

// --- Card vault -------------------------------------------------------------

/**
 * A credential stored in the encrypted vault.
 * [apduPairs] holds the recorded ISO 14443-4 APDU conversation (hex cmd → hex resp)
 * for cards whose [CardProfile.hceCapable] is true. Empty for MIFARE Classic etc.
 */
data class VaultCard(
    val id: String,
    val uid: String,
    val label: String,
    val profile: CardProfile,
    val addedTs: Long,
    val apduPairs: List<Pair<String, String>> = emptyList()
)

/** What the NFC tab can show of the vault right now. */
sealed interface VaultState {
    /** Not unlocked this session, or re-locked when the app left the screen. */
    data object Locked : VaultState
    /** Unlock in progress (authentication or decryption running). */
    data object Unlocking : VaultState
    data class Unlocked(val cards: List<VaultCard>) : VaultState
    /**
     * The vault could not be opened. Nothing was overwritten. [retryable] is false
     * when the key is gone for good and trying again cannot help; [erasable] is true
     * when there is stored data the user may choose to delete to start over.
     */
    data class Failed(val message: String, val retryable: Boolean, val erasable: Boolean) : VaultState
}

/** The card currently armed for Host Card Emulation. */
data class ArmedCard(val id: String, val label: String)

/**
 * A change to the stored vault, as data rather than a closure, so that a pending
 * write survives the Activity that started it being recreated: the authentication
 * result names the operation and whichever Activity instance is alive carries it out.
 */
sealed interface VaultOp {
    /** Store [card]; refused when a card with the same UID exists unless [replace]. */
    data class Add(val card: VaultCard, val replace: Boolean) : VaultOp
    data class Remove(val id: String) : VaultOp
}

/** What the user is being asked to confirm their identity for. */
sealed interface VaultAuthPurpose {
    data class Unlock(val attempt: Int) : VaultAuthPurpose
    data class Write(val op: VaultOp, val attempt: Int) : VaultAuthPurpose
    data object Erase : VaultAuthPurpose
}

/** The outcome of a BiometricPrompt, published for the live Activity to act on. */
sealed interface VaultAuthOutcome {
    data object Succeeded : VaultAuthOutcome
    /** [message] is null when the user simply cancelled. */
    data class Failed(val message: String?) : VaultAuthOutcome
}

data class VaultAuthResult(val purpose: VaultAuthPurpose, val outcome: VaultAuthOutcome)

/**
 * A save that would overwrite a card already in the vault with the same UID. The
 * NFC tab asks before it goes ahead.
 */
data class ReplacePrompt(val tag: NfcTag, val label: String, val existing: VaultCard)

// --- WiFi anomaly -----------------------------------------------------------

data class WifiAnomaly(
    val ssid: String,
    val bssid: String,
    val rssi: Int,
    val reason: String,       // e.g. "known_catcher_ssid", "carrier_open_network", "open_twin_of_secured"
    val threat: Threat,
    val ts: Long
)

enum class WifiSecurity(val label: String, val secure: Boolean) {
    OPEN("Open", false),
    OWE("Enhanced Open (OWE)", true),
    WEP("WEP", false),
    WPA("WPA", false),
    WPA2("WPA2", true),
    WPA2_WPA3("WPA2/WPA3", true),
    WPA3("WPA3", true),
    WPA2_ENTERPRISE("WPA2-Enterprise", true),
    WPA3_ENTERPRISE("WPA3-Enterprise", true),
    PASSPOINT("Passpoint", true),
    UNKNOWN("Unknown", false)
}

/** One access point from the platform's scan cache. */
data class WifiNetwork(
    val ssid: String,
    val bssid: String,
    val rssi: Int,
    /** 0..4 as the platform's own bar count. */
    val level: Int,
    val frequencyMhz: Int,
    val channel: Int?,
    /** "2.4 GHz", "5 GHz" or "6 GHz". */
    val band: String,
    val security: WifiSecurity,
    /** "Wi-Fi 4" … "Wi-Fi 7", or null when the platform does not say. */
    val standard: String?,
    val hidden: Boolean,
    /** Why this network deserves a second look; empty for an ordinary one. */
    val flags: List<String>,
    val connected: Boolean,
    /** Milliseconds since the platform saw this beacon. */
    val ageMs: Long?
)

/**
 * What can be said about a VPN from this app's own seat. A VPN can be set to carry
 * only some apps, so "a VPN network exists" says nothing about Clairix's traffic;
 * Android's default network for this app does. See [app.clairix.analysis.NetworkLeaks.coverage].
 */
enum class VpnCoverage {
    /** No VPN on the phone. */
    NONE,
    /** Clairix's own traffic goes through the VPN. */
    COVERS_APP,
    /** A VPN is up, but Clairix's traffic does not go through it: it covers only some apps, or a work profile. */
    EXCLUDES_APP,
    /** A VPN is up and Clairix has no network at the moment, so which way its traffic would go is unknown. */
    APP_OFFLINE
}

/** The network the phone is on right now, from the radio and the IP stack. */
data class WifiConnection(
    val ssid: String?,
    val bssid: String?,
    val rssi: Int,
    val level: Int,
    val frequencyMhz: Int,
    val channel: Int?,
    val band: String,
    val security: WifiSecurity,
    val standard: String?,
    val linkSpeedMbps: Int?,
    val txMbps: Int?,
    val rxMbps: Int?,
    val ipv4: String?,
    val ipv6: String?,
    val gateway: String?,
    val dnsServers: List<String>,
    /** Hostname of the private (DoT) resolver when one is active, else null. */
    val privateDns: String?,
    /** Whether Clairix's own traffic goes through a VPN, not merely whether one exists. */
    val vpn: VpnCoverage,
    /** True when the system judges the network as behind a captive portal. */
    val captivePortal: Boolean,
    val metered: Boolean,
    val flags: List<String>
)

data class WifiStatus(
    val available: Boolean = false,
    val reason: String? = null,
    val wifiEnabled: Boolean = false,
    val connection: WifiConnection? = null,
    /** Sorted strongest first; the connected network, if visible, is included. */
    val nearby: List<WifiNetwork> = emptyList(),
    val scannedTs: Long = 0L
)

// --- Map --------------------------------------------------------------------

data class DeviceTrail(
    val key: String,
    val name: String,
    val threat: Threat,
    val following: Boolean,
    val points: List<LatLon>,
    /** Where the device was most recently heard; the marker goes here, not at the last new place. */
    val lastHeardAt: LatLon? = null
)

data class CellMarker(
    val label: String,
    val point: LatLon,
    val level: Threat
)

/**
 * A threat detection shared by a member of one of the user's organisation groups,
 * as the map and log show it. The comms layer stores the same record; this alias
 * keeps one definition (kind is FOLLOWING / CATCHER / WIFI_ANOMALY / CORRELATED,
 * severity is CRITICAL / HIGH / MEDIUM / LOW, and it is dropped once [SharedThreat.expiresAt] has passed).
 */
typealias SharedThreat = app.clairix.comms.SharedThreat

data class MapData(
    val track: List<LatLon> = emptyList(),
    val devices: List<DeviceTrail> = emptyList(),
    val cells: List<CellMarker> = emptyList(),
    /** Community reports from group members, drawn even without a GPS fix of our own. */
    val shared: List<SharedThreat> = emptyList()
)

// --- Phone health / surveillance indicators ---------------------------------

data class PhoneHealthFinding(
    val id: String,
    val severity: Severity,
    val category: String,
    val title: String,
    val detail: String
)

/**
 * One line of the device security checklist: what was checked, what it reads,
 * and — when it is not fine — how bad and why. [severity] null means the row is
 * informational or in order.
 */
data class HealthFact(
    val id: String,
    val category: String,
    val label: String,
    val value: String,
    val severity: Severity? = null,
    val detail: String? = null,
    /**
     * A Settings intent action that opens the page where this row can be fixed
     * (for example `Settings.ACTION_BLUETOOTH_SETTINGS`), or null when there is
     * nothing to tap. The Device tab falls back to the security settings page when
     * the phone has no activity for the action.
     */
    val fixAction: String? = null,
    /**
     * Something only the owner can tell Clairix about this row, offered as a button,
     * or null when the row asks nothing; for example "I turned 2G off", which Android
     * gives apps no way to read.
     */
    val answer: Answer? = null,
    /**
     * The app this row is about, when [fixAction] leads to removing or replacing it (a default
     * held by an app from outside a store): the button then asks first, as a flagged app's does
     * ([app.clairix.FlaggedAppButton]), since that can alert whoever installed it.
     */
    val subject: String? = null
) {
    val ok: Boolean get() = severity == null

    /** A button on a checklist row: [label] is shown, [id] says what it records (see [app.clairix.analysis.CellularExposure.answer]). */
    data class Answer(val id: String, val label: String)
}

data class PhoneHealth(
    val findings: List<PhoneHealthFinding> = emptyList(),
    /** The security checklist rows, in display order. */
    val facts: List<HealthFact> = emptyList(),
    /**
     * When [findings] were last produced by an actual scan, or 0 when nothing has
     * checked yet. The Device tab must not claim "no issues" on the strength of a
     * default empty list.
     */
    val findingsScannedTs: Long = 0L,
    /**
     * Number of audio recordings active on the device that are actually receiving
     * audio. Android does not reveal which app owns a recording to a third-party app,
     * so this is a count, not a list. Recordings the system has silenced (an app
     * recording from the background, or while another app holds the mic) are left
     * out: nothing reaches them.
     */
    val activeRecordings: Int = 0,
    /**
     * Whether another app holds a camera open. A boolean, not a count: opening one
     * physical camera makes its logical and multi-camera siblings unavailable too, so
     * counting ids reported "3 cameras in use" for one app taking a photo.
     */
    val cameraInUse: Boolean = false,
    /**
     * When the stalkerware check behind the apps among [findings] ran (it walks every
     * installed package, see analysis/StalkwareWatch), or 0 when it has not run in this
     * process: nothing may say "no known spyware" on the strength of a check not made.
     */
    val spywareScannedTs: Long = 0L
) {
    val sensorActive: Boolean get() = activeRecordings > 0 || cameraInUse

    /**
     * A live microphone or camera is worth a HIGH, not a CRITICAL: it is what every
     * video call and voice memo looks like. CRITICAL is reserved for findings that
     * are themselves CRITICAL.
     */
    val level: Threat get() {
        val sev = findings.map { it.severity } + facts.mapNotNull { it.severity }
        return when {
            sev.any { it == Severity.CRITICAL } -> Threat.CRITICAL
            sensorActive || sev.any { it == Severity.HIGH } -> Threat.HIGH
            sev.any { it == Severity.MEDIUM } -> Threat.MEDIUM
            sev.isNotEmpty() -> Threat.LOW
            else -> Threat.NONE
        }
    }

    /** Checklist rows that are not in order, worst first. */
    val problems: List<HealthFact> get() =
        facts.filter { it.severity != null }.sortedByDescending { it.severity!!.ordinal }
}
