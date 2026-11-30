package app.clairix.comms.lora

import java.util.Locale

/**
 * What the first bytes of a LoRaWAN PHYPayload say in the clear, as the tracker
 * sweep receives them (at most 16 bytes; see [LoraSweepProto.Frame]). Nothing here
 * decrypts anything: the FRMPayload is encrypted and never reaches the phone.
 *
 * Layouts are those of the LoRaWAN 1.0.x/1.1 specifications:
 *  - MHDR: MType (bits 7-5), RFU (4-2), Major (1-0; 0 is LoRaWAN R1).
 *  - Data frame: MHDR | DevAddr (4, LE) | FCtrl (1) | FCnt (2, LE) | FOpts (0-15) | ...
 *  - Join-request: MHDR | JoinEUI (8, LE) | DevEUI (8, LE) | DevNonce (2) | MIC (4).
 *    Sixteen bytes reach the DevEUI's first seven bytes: its last byte on air, the
 *    most significant, is past what the radio reports, so the DevEUI is shown with
 *    that byte unknown.
 *  - Rejoin-request type 0/2: MHDR | type | NetID (3, LE) | DevEUI (8, LE) | ...
 *    (Type 1, MHDR | type | JoinEUI | DevEUI, leaves too little of its DevEUI to use.)
 */
sealed interface LoraWanHeader {

    val mType: MType

    enum class MType(val label: String, val uplink: Boolean) {
        JOIN_REQUEST("join request", true),
        JOIN_ACCEPT("join accept", false),
        UNCONFIRMED_UP("unconfirmed uplink", true),
        UNCONFIRMED_DOWN("unconfirmed downlink", false),
        CONFIRMED_UP("confirmed uplink", true),
        CONFIRMED_DOWN("confirmed downlink", false),
        REJOIN_REQUEST("rejoin request", true),
        PROPRIETARY("proprietary", false),
    }

    /** An uplink or downlink data frame. [fCnt] is the counter's low 16 bits, as sent. */
    data class Data(
        override val mType: MType,
        val devAddr: Int,
        val adr: Boolean,
        val ack: Boolean,
        /** ADRACKReq on an uplink, FPending on a downlink. */
        val bit6: Boolean,
        val fOptsLen: Int,
        val fCnt: Int,
    ) : LoraWanHeader {
        /** The DevAddr as it is usually written: big-endian hex, "26011ABC". */
        val devAddrHex: String get() = String.format(Locale.US, "%08X", devAddr)
        val netId: NetIdInfo get() = NetIdInfo.of(devAddr)
    }

    /**
     * A join request. [devEuiLow] holds the DevEUI's seven least significant bytes
     * (its top byte did not fit in the sixteen the radio reports); [devEuiHex] shows
     * the missing byte as "??".
     */
    data class JoinRequest(val joinEui: Long, val devEuiLow: Long) : LoraWanHeader {
        override val mType: MType get() = MType.JOIN_REQUEST
        val joinEuiHex: String get() = String.format(Locale.US, "%016X", joinEui)
        val devEuiHex: String get() = "??" + String.format(Locale.US, "%014X", devEuiLow)
    }

    /**
     * A rejoin request of type 0 or 2, which carries the DevEUI whole within the
     * sixteen bytes. (Type 1 puts it after the JoinEUI, mostly past them: [Other].)
     */
    data class RejoinRequest(val rejoinType: Int, val devEui: Long) : LoraWanHeader {
        override val mType: MType get() = MType.REJOIN_REQUEST
        val devEuiHex: String get() = String.format(Locale.US, "%016X", devEui)
    }

    /** A frame whose clear fields are cut off, a downlink join accept, or a proprietary frame: the type only. */
    data class Other(override val mType: MType) : LoraWanHeader

    companion object {

        private const val DATA_MIN = 8
        private const val JOIN_EUI_END = 9
        private const val JOIN_DEV_EUI_LOW_END = 16
        private const val REJOIN_02_END = 13

        /**
         * Parses [h]; null when it is not LoRaWAN R1 at all (empty, or a Major other
         * than 0), which is what most noise and other LoRa traffic on these channels is.
         */
        fun parse(h: ByteArray): LoraWanHeader? {
            if (h.isEmpty()) return null
            val mhdr = h[0].toInt() and 0xFF
            if (mhdr and 0x03 != 0) return null
            val mType = MType.entries[mhdr ushr 5]
            return when (mType) {
                MType.UNCONFIRMED_UP, MType.CONFIRMED_UP, MType.UNCONFIRMED_DOWN, MType.CONFIRMED_DOWN -> data(mType, h)
                MType.JOIN_REQUEST -> join(h)
                MType.REJOIN_REQUEST -> rejoin(h)
                else -> Other(mType)
            }
        }

        private fun data(mType: MType, h: ByteArray): LoraWanHeader {
            if (h.size < DATA_MIN) return Other(mType)
            val fctrl = u8(h, 5)
            return Data(
                mType = mType,
                devAddr = le(h, 1, 4).toInt(),
                adr = fctrl and 0x80 != 0,
                bit6 = fctrl and 0x40 != 0,
                ack = fctrl and 0x20 != 0,
                fOptsLen = fctrl and 0x0F,
                fCnt = le(h, 6, 2).toInt(),
            )
        }

        private fun join(h: ByteArray): LoraWanHeader =
            if (h.size < JOIN_DEV_EUI_LOW_END) Other(MType.JOIN_REQUEST)
            else JoinRequest(joinEui = le(h, 1, 8), devEuiLow = le(h, JOIN_EUI_END, 7))

        private fun rejoin(h: ByteArray): LoraWanHeader {
            if (h.size < 2) return Other(MType.REJOIN_REQUEST)
            return when (val type = u8(h, 1)) {
                0, 2 -> if (h.size < REJOIN_02_END) Other(MType.REJOIN_REQUEST) else RejoinRequest(type, le(h, 5, 8))
                else -> Other(MType.REJOIN_REQUEST)
            }
        }

        private fun u8(b: ByteArray, at: Int): Int = b[at].toInt() and 0xFF

        /** [n] bytes from [at], least significant first. */
        private fun le(b: ByteArray, at: Int, n: Int): Long {
            var v = 0L
            for (i in n - 1 downTo 0) v = (v shl 8) or u8(b, at + i).toLong()
            return v
        }
    }
}

/**
 * Which network a DevAddr belongs to, as far as the DevAddr can say. Per the LoRaWAN
 * Backend Interfaces specification (1.0.1 onwards), a DevAddr starts with a prefix
 * of [type] + 1 bits (type 0: "0", type 1: "10", ... type 7: "11111110"), then the
 * NwkID, the low bits of the operator's NetID: 6, 6, 9, 11, 12, 13, 15 and 17 bits
 * for types 0-7. A NetID is 24 bits, its top three the type and the rest its ID.
 *
 * For types 0-2 the NwkID is the whole ID, so the NetID is known exactly. For types
 * 3-7 the ID has 21 bits and the DevAddr carries only its low [nwkIdBits]; the NetID
 * is then known only up to its high bits, and [netId] is null. Which operator holds
 * a NetID is in the LoRa Alliance's allocation list, not in the specification; the
 * app names none, beyond the two NetIDs the specification sets aside for
 * experimental and private networks (0x000000 and 0x000001), which anyone may use.
 */
data class NetIdInfo(val type: Int, val nwkId: Int, val nwkIdBits: Int) {

    /** The full NetID when the DevAddr determines it (types 0-2), else null. */
    val netId: Int? get() = if (type <= 2) (type shl 21) or nwkId else null

    /** NetID 0x000000 or 0x000001: an experimental or private network, shared by anyone who sets one up. */
    val experimental: Boolean get() = type == 0 && nwkId <= 1

    /** "NetID 0x000013", or "NetID type 3, NwkID 0x02D" when the DevAddr does not determine it. */
    val label: String get() = netId?.let { String.format(Locale.US, "NetID 0x%06X", it) }
        ?: String.format(Locale.US, "NetID type %d, NwkID 0x%0${(nwkIdBits + 3) / 4}X", type, nwkId)

    companion object {
        private val NWK_ID_BITS = intArrayOf(6, 6, 9, 11, 12, 13, 15, 17)

        fun of(devAddr: Int): NetIdInfo {
            // The type is the number of leading ones (a DevAddr of all ones has none valid; call it type 7).
            val type = Integer.numberOfLeadingZeros(devAddr.inv()).coerceAtMost(7)
            val bits = NWK_ID_BITS[type]
            val prefix = type + 1
            val nwkId = (devAddr ushr (32 - prefix - bits)) and ((1 shl bits) - 1)
            return NetIdInfo(type, nwkId, bits)
        }
    }
}
