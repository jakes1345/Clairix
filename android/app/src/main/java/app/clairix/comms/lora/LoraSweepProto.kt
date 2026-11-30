package app.clairix.comms.lora

/**
 * The tracker sweep's messages between the phone and a radio running the Clairix
 * firmware, carried as the payload of a Meshtastic Data on [SWEEP_PORT]. The
 * contract is docs/LORA-SWEEP.md (v1); this follows it to the byte and refuses
 * anything that does not: a wrong version, an unknown type, a length other than the
 * one the type has, or a field outside the values the contract allows. A refused
 * message is dropped, never guessed at.
 *
 * All multi-byte integers are little-endian. Every message starts with
 * [VERSION] (u8) and its type (u8).
 */
object LoraSweepProto {

    /** CLAIRIX_SWEEP_PORT: next to the bundles' port, in the 256-511 private-app range. */
    const val SWEEP_PORT = 401

    const val VERSION = 1

    const val TYPE_START = 1
    const val TYPE_STOP = 2
    const val TYPE_STATUS = 16
    const val TYPE_FRAME = 17

    /** The shortest and longest sweep START may ask for, in seconds. */
    const val MIN_SECONDS = 30
    const val MAX_SECONDS = 1800

    /** The most header bytes a FRAME carries. */
    const val MAX_HEADER = 16

    private const val STATUS_LEN = 8
    private const val FRAME_FIXED_LEN = 14

    /** STATUS.state. */
    enum class State { IDLE, SWEEPING, REFUSED }

    /** STATUS.reason. */
    enum class Reason { OK, REGION_NOT_SUPPORTED, RADIO_BUSY, BAD_REQUEST, FINISHED, STOPPED_BY_PHONE }

    sealed interface Message

    /**
     * Where the sweep stands. [region] is the radio's Meshtastic
     * Config.LoRaConfig.RegionCode value; [planCount] how many (frequency, SF) slots
     * it cycles through.
     */
    data class Status(
        val state: State,
        val reason: Reason,
        val region: Int,
        val secondsLeft: Int,
        val planCount: Int,
    ) : Message

    /**
     * One packet the radio heard on a LoRaWAN channel: where and how, and the first
     * bytes (at most [MAX_HEADER]) of its PHYPayload. [snrQ4] is the SNR times four.
     */
    class Frame(
        val freqHz: Long,
        val sf: Int,
        val bwKhz: Int,
        val rssiDbm: Int,
        val snrQ4: Int,
        val crcOk: Boolean,
        val header: ByteArray,
    ) : Message {
        val snrDb: Double get() = snrQ4 / 4.0

        override fun equals(other: Any?): Boolean = other is Frame && freqHz == other.freqHz && sf == other.sf &&
            bwKhz == other.bwKhz && rssiDbm == other.rssiDbm && snrQ4 == other.snrQ4 && crcOk == other.crcOk &&
            header.contentEquals(other.header)

        override fun hashCode(): Int = ((freqHz.hashCode() * 31 + sf) * 31 + rssiDbm) * 31 + header.contentHashCode()

        override fun toString(): String = "Frame(${freqHz}Hz SF$sf ${bwKhz}kHz ${rssiDbm}dBm crc=$crcOk ${header.size}B)"
    }

    /**
     * START: sweep for [seconds] (30-1800). [includeDownlink] asks the radio to listen
     * on the channels the region uses for downlinks too (flags bit 0).
     */
    fun start(seconds: Int, includeDownlink: Boolean = false): ByteArray {
        require(seconds in MIN_SECONDS..MAX_SECONDS) { "a sweep lasts $MIN_SECONDS-$MAX_SECONDS s" }
        return byteArrayOf(
            VERSION.toByte(), TYPE_START.toByte(),
            (seconds and 0xFF).toByte(), (seconds ushr 8).toByte(),
            (if (includeDownlink) 1 else 0).toByte(),
        )
    }

    /** STOP: end the sweep now and give the radio back to the mesh. */
    fun stop(): ByteArray = byteArrayOf(VERSION.toByte(), TYPE_STOP.toByte())

    /**
     * A message from the radio, or null for anything the contract does not allow,
     * including the phone-to-radio types (a radio that echoes them is not answering).
     */
    fun parse(b: ByteArray): Message? {
        if (b.size < 2 || u8(b, 0) != VERSION) return null
        return when (u8(b, 1)) {
            TYPE_STATUS -> parseStatus(b)
            TYPE_FRAME -> parseFrame(b)
            else -> null
        }
    }

    private fun parseStatus(b: ByteArray): Status? {
        if (b.size != STATUS_LEN) return null
        val state = State.entries.getOrNull(u8(b, 2)) ?: return null
        val reason = Reason.entries.getOrNull(u8(b, 3)) ?: return null
        return Status(state, reason, region = u8(b, 4), secondsLeft = u16(b, 5), planCount = u8(b, 7))
    }

    private fun parseFrame(b: ByteArray): Frame? {
        if (b.size < FRAME_FIXED_LEN) return null
        val len = u8(b, 13)
        if (len > MAX_HEADER || b.size != FRAME_FIXED_LEN + len) return null
        val sf = u8(b, 6)
        val bw = u16(b, 7)
        val crc = u8(b, 12)
        if (sf !in 7..12 || bw !in BANDWIDTHS || crc > 1) return null
        val freq = u16(b, 2).toLong() or (u16(b, 4).toLong() shl 16)
        if (freq == 0L) return null
        return Frame(
            freqHz = freq, sf = sf, bwKhz = bw,
            rssiDbm = i16(b, 9), snrQ4 = b[11].toInt(), crcOk = crc == 1,
            header = b.copyOfRange(FRAME_FIXED_LEN, b.size),
        )
    }

    private val BANDWIDTHS = setOf(125, 250, 500)

    private fun u8(b: ByteArray, at: Int): Int = b[at].toInt() and 0xFF
    private fun u16(b: ByteArray, at: Int): Int = u8(b, at) or (u8(b, at + 1) shl 8)
    private fun i16(b: ByteArray, at: Int): Int = u16(b, at).toShort().toInt()
}
