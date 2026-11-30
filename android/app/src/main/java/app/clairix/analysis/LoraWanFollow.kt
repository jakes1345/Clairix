package app.clairix.analysis

import app.clairix.LatLon
import app.clairix.comms.lora.LoraWanHeader
import app.clairix.comms.lora.NetIdInfo
import kotlin.math.max

/** A LoRaWAN device must be placed this far apart, phone travelling between, to count as moving with you. */
const val LORA_FOLLOW_M = 1000.0

/**
 * Only a sighting at least this strong places a device. LoRa carries kilometres: a
 * water meter heard faintly from two ends of a town has not moved. Heard this
 * strongly it is within a few hundred metres at most, in a town much less.
 */
const val LORA_STRONG_RSSI_DBM = -90

/** Sightings (distinct frames) before a device can be more than "heard once". */
const val LORA_MIN_SIGHTINGS = 3

/** Separate sweeps a device must be heard in. */
const val LORA_MIN_SWEEPS = 2

/**
 * A frame counter step larger than this many per second of elapsed time (plus
 * [LORA_FCNT_SLACK]) is not one device sending: LoRaWAN's duty cycle keeps a device
 * far below one uplink a second. Two devices sharing a DevAddr, or one that rejoined
 * and restarted its counter, look like that.
 */
const val LORA_FCNT_SLACK = 10

/** A repeat of the same frame counter within this long is the same frame heard again (or a retransmission). */
const val LORA_REPEAT_MS = 5 * 60_000L

private const val MAX_DEVICES = 2000

/**
 * Whether a LoRaWAN device heard by the tracker sweep is moving with you, in the
 * manner of the Bluetooth [Tracker]: presence over time, places the phone travelled
 * between, and nothing claimed on one sighting.
 *
 * What differs is LoRa. A Bluetooth tag is heard within tens of metres, LoRa for
 * kilometres, so a place counts only on a strong signal ([LORA_STRONG_RSSI_DBM]) and
 * the places must be further apart ([LORA_FOLLOW_M]). A Bluetooth tag shouts many
 * times a second, a LoRaWAN device sends once in minutes, so one strong sighting
 * marks a place. The radio sweeps channel by channel, so most frames are missed and
 * a device must be heard in more than one sweep ([LORA_MIN_SWEEPS]), over at least
 * the Bluetooth persistence threshold, at least [LORA_MIN_SIGHTINGS] times.
 *
 * A DevAddr is not a device's lasting name: it is given at each join, is unique
 * only within one network, and anyone's private network may use the experimental
 * NetIDs. So the frame counter must go steadily up between sightings: a counter
 * that falls back or leaps further than the time allows means another device or a
 * rejoin, and the device's evidence starts over ([Device.restarts]). A join request
 * carries the JoinEUI and (most of) the DevEUI, which do last, but a device joins
 * rarely, and its later DevAddr cannot be tied to them: the join accept is encrypted.
 *
 * Pure and thread-safe: the sweep feeds frames from the radio's thread, the screen
 * reads [snapshot].
 */
class LoraWanFollow(
    private val persistMs: Long = PERSIST_THRESHOLD_MS,
    private val followM: Double = LORA_FOLLOW_M,
) {

    /** Where a device stands. */
    enum class Verdict {
        /** Heard once: proves nothing. */
        ONCE,
        /** Heard more than once, not yet enough to say more. */
        WATCHING,
        /** Heard over time but only ever from one place: a meter, a sensor, a neighbour's device. */
        ONE_PLACE,
        /** Heard strongly at places far apart while you travelled, across sweeps, with a steady counter. */
        CANDIDATE,
    }

    /** What identifies a device on air: a DevAddr, a join request's EUIs, or a rejoin's DevEUI. */
    enum class IdKind { DEV_ADDR, JOIN_EUI, DEV_EUI }

    /** A frame heard during sweep [sweep], with the phone at [fix] and its odometer at [travelledM]. */
    data class Sighting(
        val header: LoraWanHeader,
        val sweep: Int,
        val rssiDbm: Int,
        val freqHz: Long,
        val sf: Int,
        val now: Long,
        val fix: Fix?,
        val travelledM: Double,
    )

    data class Device(
        val key: String,
        val kind: IdKind,
        /** The DevAddr (big-endian hex) or "JoinEUI / DevEUI", as shown. */
        val label: String,
        /** "NetID 0x000013" and the like, for a DevAddr. */
        val network: String?,
        val experimentalNetwork: Boolean,
        val lastType: LoraWanHeader.MType,
        val firstSeen: Long,
        val lastSeen: Long,
        val sightings: Int,
        val sweeps: Int,
        val places: Int,
        val spanM: Double,
        val bestRssi: Int,
        val lastRssi: Int,
        val lastFreqHz: Long,
        val lastSf: Int,
        val lastFCnt: Int?,
        /** Every counter step so far was forward and possible in the time; null for a key without a counter. */
        val fCntSteady: Boolean?,
        /** How many times the evidence started over on a counter that broke. */
        val restarts: Int,
        val verdict: Verdict,
        val score: Int,
        val lastHeardAt: LatLon?,
    )

    data class Observation(val device: Device, val becameCandidate: Boolean)

    private class Entry(val key: String, val kind: IdKind, val label: String, val netId: NetIdInfo?) {
        var lastType = LoraWanHeader.MType.UNCONFIRMED_UP
        var firstSeen = 0L
        var lastSeen = 0L
        var sightings = 0
        val sweeps = HashSet<Int>()
        var area = ObservationArea(minPlaceSightings = 1)
        var bestRssi = Int.MIN_VALUE
        var lastRssi = 0
        var lastFreqHz = 0L
        var lastSf = 0
        var lastFCnt: Int? = null
        var lastFCntAt = 0L
        var steps = 0
        var restarts = 0
        var confirmedAt = 0L
        var lastHeardAt: LatLon? = null

        fun restart(now: Long) {
            firstSeen = now
            sightings = 0
            sweeps.clear()
            area = ObservationArea(minPlaceSightings = 1)
            bestRssi = Int.MIN_VALUE
            steps = 0
            confirmedAt = 0L
            restarts++
        }
    }

    private val entries = LinkedHashMap<String, Entry>()

    /**
     * Records [s]. Returns null for a frame that names no device the sweep can follow
     * (a downlink, which a gateway sends from where it stands; a frame cut short) and
     * for a repeat of a frame already counted.
     */
    @Synchronized
    fun observe(s: Sighting): Observation? {
        val id = identify(s.header) ?: return null
        val entry = entries.getOrPut(id.key) { Entry(id.key, id.kind, id.label, id.netId).apply { firstSeen = s.now } }
        val fCnt = (s.header as? LoraWanHeader.Data)?.fCnt
        if (fCnt != null && !counterStep(entry, fCnt, s.now)) {
            entry.lastRssi = s.rssiDbm
            entry.bestRssi = max(entry.bestRssi, s.rssiDbm)
            entry.lastSeen = s.now
            return null
        }
        val was = entry.confirmedAt != 0L
        entry.lastType = s.header.mType
        entry.lastSeen = s.now
        entry.sightings++
        entry.sweeps.add(s.sweep)
        entry.lastRssi = s.rssiDbm
        entry.bestRssi = max(entry.bestRssi, s.rssiDbm)
        entry.lastFreqHz = s.freqHz
        entry.lastSf = s.sf
        if (s.fix != null && s.rssiDbm >= LORA_STRONG_RSSI_DBM) {
            entry.area.add(s.fix, s.now, s.travelledM)
            entry.lastHeardAt = LatLon(s.fix.lat, s.fix.lon)
        }
        if (entry.confirmedAt == 0L && candidate(entry)) entry.confirmedAt = s.now
        prune()
        return Observation(deviceOf(entry), becameCandidate = !was && entry.confirmedAt != 0L)
    }

    /**
     * Takes [fCnt] onto [entry]'s counter. False for a repeat of the last frame. A
     * step backwards, or further than the time since allows, starts the entry over.
     */
    private fun counterStep(entry: Entry, fCnt: Int, now: Long): Boolean {
        val last = entry.lastFCnt
        val lastAt = entry.lastFCntAt
        entry.lastFCnt = fCnt
        entry.lastFCntAt = now
        if (last == null) return true
        val step = (fCnt - last) and 0xFFFF
        if (step == 0) {
            if (now - lastAt <= LORA_REPEAT_MS) {
                entry.lastFCntAt = lastAt
                return false
            }
            return true
        }
        val allowed = (now - lastAt).coerceAtLeast(0L) / 1000 + LORA_FCNT_SLACK
        if (step >= 0x8000 || step > allowed) entry.restart(now) else entry.steps++
        return true
    }

    private fun candidate(e: Entry): Boolean {
        val persistent = e.lastSeen - e.firstSeen >= persistMs && e.sightings >= LORA_MIN_SIGHTINGS && e.sweeps.size >= LORA_MIN_SWEEPS
        val steady = e.kind != IdKind.DEV_ADDR || e.steps > 0
        return persistent && steady && e.area.movedWithUs(followM)
    }

    private fun verdictOf(e: Entry): Verdict = when {
        e.confirmedAt != 0L -> Verdict.CANDIDATE
        e.sightings <= 1 -> Verdict.ONCE
        e.lastSeen - e.firstSeen >= persistMs && e.sweeps.size >= LORA_MIN_SWEEPS && oneSpot(e.area) -> Verdict.ONE_PLACE
        else -> Verdict.WATCHING
    }

    /** Placed at all, and only ever within [followM] of where it was first placed. */
    private fun oneSpot(area: ObservationArea): Boolean {
        val points = area.points()
        val first = points.firstOrNull() ?: return false
        val origin = Fix(first.lat, first.lon, null, 0)
        return points.all { haversine(origin, Fix(it.lat, it.lon, null, 0)) < followM }
    }

    /** 0-100, in the Bluetooth tracker's manner: a base, signal strength, presence, and moving with you. */
    private fun scoreOf(e: Entry, verdict: Verdict): Int {
        var score = 10
        if (e.bestRssi > -70) score += 10 else if (e.bestRssi >= LORA_STRONG_RSSI_DBM) score += 5
        score += when (verdict) {
            Verdict.CANDIDATE -> 50
            Verdict.ONE_PLACE -> 5
            Verdict.WATCHING -> 5
            Verdict.ONCE -> 0
        }
        if (e.sweeps.size >= LORA_MIN_SWEEPS) score += 5
        if (e.steps > 0) score += 5
        if (e.kind != IdKind.DEV_ADDR) score += 5
        return score.coerceIn(0, 100)
    }

    private fun deviceOf(e: Entry): Device {
        val verdict = verdictOf(e)
        return Device(
            key = e.key, kind = e.kind, label = e.label,
            network = e.netId?.label, experimentalNetwork = e.netId?.experimental == true,
            lastType = e.lastType, firstSeen = e.firstSeen, lastSeen = e.lastSeen,
            sightings = e.sightings, sweeps = e.sweeps.size, places = e.area.size, spanM = e.area.span(),
            bestRssi = e.bestRssi, lastRssi = e.lastRssi, lastFreqHz = e.lastFreqHz, lastSf = e.lastSf,
            lastFCnt = e.lastFCnt,
            fCntSteady = if (e.kind == IdKind.DEV_ADDR) e.steps > 0 else null,
            restarts = e.restarts, verdict = verdict, score = scoreOf(e, verdict), lastHeardAt = e.lastHeardAt,
        )
    }

    /** Every device heard, most worrying first. */
    @Synchronized
    fun snapshot(): List<Device> = entries.values.map(::deviceOf).sortedWith(
        compareByDescending<Device> { it.score }.thenByDescending { it.lastSeen }
    )

    @Synchronized
    fun clear() = entries.clear()

    /** Keeps at most [MAX_DEVICES], dropping the longest unheard that are not candidates. */
    private fun prune() {
        if (entries.size <= MAX_DEVICES) return
        entries.values.filter { it.confirmedAt == 0L }.sortedBy { it.lastSeen }
            .take(entries.size - MAX_DEVICES).forEach { entries.remove(it.key) }
    }

    private data class Id(val key: String, val kind: IdKind, val label: String, val netId: NetIdInfo? = null)

    private fun identify(h: LoraWanHeader): Id? = when (h) {
        is LoraWanHeader.Data -> if (!h.mType.uplink) null else Id("addr:${h.devAddrHex}", IdKind.DEV_ADDR, h.devAddrHex, h.netId)
        is LoraWanHeader.JoinRequest -> Id("join:${h.joinEuiHex}:${h.devEuiHex}", IdKind.JOIN_EUI, "${h.joinEuiHex} / ${h.devEuiHex}")
        is LoraWanHeader.RejoinRequest -> Id("eui:${h.devEuiHex}", IdKind.DEV_EUI, h.devEuiHex)
        is LoraWanHeader.Other -> null
    }
}
