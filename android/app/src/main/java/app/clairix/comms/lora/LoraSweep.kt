package app.clairix.comms.lora

import app.clairix.analysis.Fix
import app.clairix.analysis.LoraWanFollow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** A frame as the sweep's list shows it. */
data class HeardFrame(
    val at: Long,
    val freqHz: Long,
    val sf: Int,
    val bwKhz: Int,
    val rssiDbm: Int,
    val snrDb: Double,
    val crcOk: Boolean,
    /** What the header says, in a few words; null when it is not LoRaWAN. */
    val summary: String?,
)

/** The tracker sweep as the Offline mesh page shows it. */
data class SweepStatus(
    val phase: Phase = Phase.IDLE,
    /** What the phone asked for, in seconds. */
    val requestedSeconds: Int = 0,
    val secondsLeft: Int = 0,
    /** The radio's Meshtastic RegionCode, once it has said. */
    val region: Int = -1,
    val planCount: Int = 0,
    val reason: LoraSweepProto.Reason? = null,
    /** Frames heard in this sweep: all, failing their CRC, and not LoRaWAN at all. */
    val frames: Int = 0,
    val badCrc: Int = 0,
    val notLoraWan: Int = 0,
    /** Sweeps the radio has run since the app started. */
    val sweepsRun: Int = 0,
    val recent: List<HeardFrame> = emptyList(),
    val devices: List<LoraWanFollow.Device> = emptyList(),
    /** Whether any frame in any sweep was heard with a position to place it. */
    val hadPosition: Boolean = false,
) {
    enum class Phase {
        IDLE,
        /** START written; the radio has not answered yet. */
        REQUESTED,
        SWEEPING,
        /** Ran its time. */
        FINISHED,
        STOPPED,
        /** The radio said no ([reason]). */
        REFUSED,
        /** No STATUS came back: most likely stock Meshtastic firmware, which has no sweep. */
        NO_ANSWER,
        /** STATUS stopped coming, or the radio disconnected, mid-sweep. The radio restores its mesh itself. */
        LOST,
    }

    val active: Boolean get() = phase == Phase.REQUESTED || phase == Phase.SWEEPING
}

/**
 * The phone's side of a tracker sweep (docs/LORA-SWEEP.md): what to write to the
 * radio, what its STATUS and FRAME messages mean, and the devices they add up to
 * over sweeps ([LoraWanFollow]). It holds no connection: [LoraLink] carries the
 * bytes both ways, and this outlives any one connection, so a device heard on
 * Monday's sweep still counts on Tuesday's. Nothing is written to disk.
 *
 * [onCandidate] is called once for each device that becomes a candidate tracker,
 * with the phone's position then.
 */
class LoraSweep(
    private val follow: LoraWanFollow = LoraWanFollow(),
    private val onCandidate: (LoraWanFollow.Device, Fix?) -> Unit = { _, _ -> },
) {
    private val _status = MutableStateFlow(SweepStatus())
    val status: StateFlow<SweepStatus> = _status.asStateFlow()

    private var requestedAt = 0L
    private var lastStatusAt = 0L
    private var sweepId = 0

    /** START for [seconds]; the bytes to send. */
    @Synchronized
    fun start(seconds: Int, now: Long): ByteArray {
        val bytes = LoraSweepProto.start(seconds)
        requestedAt = now
        _status.update {
            it.copy(
                phase = SweepStatus.Phase.REQUESTED, requestedSeconds = seconds, secondsLeft = seconds,
                reason = null, frames = 0, badCrc = 0, notLoraWan = 0, recent = emptyList(),
            )
        }
        return bytes
    }

    /** STOP; the bytes to send. The radio answers with STATUS (stopped by phone). */
    @Synchronized
    fun stop(): ByteArray = LoraSweepProto.stop()

    /** A payload on the sweep port from the radio itself. Anything the contract does not allow is dropped. */
    @Synchronized
    fun onPayload(bytes: ByteArray, now: Long, fix: Fix?, travelledM: Double) {
        when (val m = LoraSweepProto.parse(bytes)) {
            is LoraSweepProto.Status -> onStatus(m, now)
            is LoraSweepProto.Frame -> onFrame(m, now, fix, travelledM)
            null -> Unit
        }
    }

    private fun onStatus(s: LoraSweepProto.Status, now: Long) {
        lastStatusAt = now
        val cur = _status.value
        val phase = when (s.state) {
            LoraSweepProto.State.SWEEPING -> SweepStatus.Phase.SWEEPING
            LoraSweepProto.State.REFUSED -> SweepStatus.Phase.REFUSED
            LoraSweepProto.State.IDLE -> idlePhase(s.reason, cur.phase)
        }
        val begun = phase == SweepStatus.Phase.SWEEPING && cur.phase != SweepStatus.Phase.SWEEPING
        if (begun) sweepId++
        _status.value = cur.copy(
            phase = phase, reason = s.reason, region = s.region, secondsLeft = s.secondsLeft,
            planCount = s.planCount, sweepsRun = cur.sweepsRun + if (begun) 1 else 0,
        )
    }

    /** What an idle STATUS means: the end of a sweep, or (unasked) nothing new. */
    private fun idlePhase(reason: LoraSweepProto.Reason, current: SweepStatus.Phase): SweepStatus.Phase = when (reason) {
        LoraSweepProto.Reason.FINISHED -> SweepStatus.Phase.FINISHED
        LoraSweepProto.Reason.STOPPED_BY_PHONE -> SweepStatus.Phase.STOPPED
        LoraSweepProto.Reason.OK -> if (current == SweepStatus.Phase.SWEEPING || current == SweepStatus.Phase.REQUESTED) SweepStatus.Phase.FINISHED else current
        else -> SweepStatus.Phase.REFUSED
    }

    private fun onFrame(f: LoraSweepProto.Frame, now: Long, fix: Fix?, travelledM: Double) {
        // A frame outside a sweep this phone knows of (a late one after STOP) still
        // counts towards the sweep that heard it, which is the last one.
        if (sweepId == 0) sweepId = 1
        val header = if (f.crcOk) LoraWanHeader.parse(f.header) else null
        val observation = header?.let {
            follow.observe(LoraWanFollow.Sighting(it, sweepId, f.rssiDbm, f.freqHz, f.sf, now, fix, travelledM))
        }
        val heard = HeardFrame(now, f.freqHz, f.sf, f.bwKhz, f.rssiDbm, f.snrDb, f.crcOk, header?.let(::summaryOf))
        _status.update {
            it.copy(
                frames = it.frames + 1,
                badCrc = it.badCrc + if (f.crcOk) 0 else 1,
                notLoraWan = it.notLoraWan + if (f.crcOk && header == null) 1 else 0,
                recent = (listOf(heard) + it.recent).take(RECENT),
                devices = if (header != null) follow.snapshot() else it.devices,
                hadPosition = it.hadPosition || fix != null,
            )
        }
        if (observation?.becameCandidate == true) onCandidate(observation.device, fix)
    }

    /**
     * The clock moving on: a START unanswered for [NO_ANSWER_MS] is a radio without
     * the sweep; a sweep silent for [SILENT_MS] (the radio sends STATUS every 30 s)
     * is lost.
     */
    @Synchronized
    fun tick(now: Long) {
        val phase = _status.value.phase
        if (phase == SweepStatus.Phase.REQUESTED && now - requestedAt >= NO_ANSWER_MS) {
            _status.update { it.copy(phase = SweepStatus.Phase.NO_ANSWER) }
        } else if (phase == SweepStatus.Phase.SWEEPING && now - lastStatusAt >= SILENT_MS) {
            _status.update { it.copy(phase = SweepStatus.Phase.LOST) }
        }
    }

    /** The radio went away. The firmware restores its mesh on a disconnect by itself. */
    @Synchronized
    fun disconnected() {
        if (_status.value.active) _status.update { it.copy(phase = SweepStatus.Phase.LOST) }
    }

    /** Forgets every device and frame ("clear all data"). */
    @Synchronized
    fun clear() {
        follow.clear()
        _status.update { SweepStatus(phase = it.phase, requestedSeconds = it.requestedSeconds, secondsLeft = it.secondsLeft) }
    }

    companion object {
        const val NO_ANSWER_MS = 15_000L
        const val SILENT_MS = 75_000L
        private const val RECENT = 30

        /** "unconfirmed uplink 26011ABC FCnt 42" and the like. */
        fun summaryOf(h: LoraWanHeader): String = when (h) {
            is LoraWanHeader.Data -> "${h.mType.label} ${h.devAddrHex} FCnt ${h.fCnt}"
            is LoraWanHeader.JoinRequest -> "join request JoinEUI ${h.joinEuiHex} DevEUI ${h.devEuiHex}"
            is LoraWanHeader.RejoinRequest -> "rejoin request DevEUI ${h.devEuiHex}"
            is LoraWanHeader.Other -> h.mType.label
        }
    }
}
