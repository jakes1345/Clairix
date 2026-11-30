package app.clairix.nav

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The header of a PMTiles (version 3) archive: a state's offline vector map, map-<slug>.pmtiles,
 * which MapLibre reads in place on the phone. What the app accepts is what the Maps workflow
 * checks before it signs one (tools/graph-builder/pmtiles_info.py): vector tiles from zoom 0 to
 * 14, gzip-compressed, a real area, and directories and tile data inside the file. A download is
 * held to these before it is installed, after its signed checksum has matched.
 */
data class PmtilesHeader(
    val rootOffset: Long,
    val rootLength: Long,
    val metadataOffset: Long,
    val metadataLength: Long,
    val leafOffset: Long,
    val leafLength: Long,
    val dataOffset: Long,
    val dataLength: Long,
    val addressedTiles: Long,
    val internalCompression: Int,
    val tileCompression: Int,
    val tileType: Int,
    val minZoom: Int,
    val maxZoom: Int,
    val minLon: Double,
    val minLat: Double,
    val maxLon: Double,
    val maxLat: Double,
) {
    /** Whether ([lat], [lon]) lies in the archive's area. */
    fun covers(lat: Double, lon: Double): Boolean = lat in minLat..maxLat && lon in minLon..maxLon

    /** Why the app refuses an archive of [fileBytes] bytes with this header; empty when it does not. */
    fun problems(fileBytes: Long): List<String> = buildList {
        if (tileType != TILE_TYPE_MVT) add("it does not hold vector tiles")
        if (minZoom != MIN_ZOOM || maxZoom != MAX_ZOOM) add("it covers zoom $minZoom to $maxZoom, not $MIN_ZOOM to $MAX_ZOOM")
        if (internalCompression !in READABLE || tileCompression !in READABLE) add("it is compressed in a way the map cannot read")
        if (!areaValid()) add("its area is empty")
        val parts = listOf(rootOffset to rootLength, metadataOffset to metadataLength, leafOffset to leafLength, dataOffset to dataLength)
        if (parts.any { (offset, length) -> !inside(offset, length, fileBytes) }) add("part of it lies outside the file")
        if (rootLength == 0L || dataLength == 0L || addressedTiles == 0L) add("it holds no tiles")
    }

    private fun areaValid(): Boolean {
        val lonValid = minLon >= -180.0 && minLon < maxLon && maxLon <= 180.0
        val latValid = minLat >= -90.0 && minLat < maxLat && maxLat <= 90.0
        return lonValid && latValid
    }

    private fun inside(offset: Long, length: Long, fileBytes: Long): Boolean =
        offset >= 0 && length >= 0 && (length == 0L || offset >= HEADER_BYTES) && offset <= fileBytes - length

    companion object {
        const val HEADER_BYTES = 127
        const val VERSION = 3
        const val TILE_TYPE_MVT = 1
        const val MIN_ZOOM = 0
        const val MAX_ZOOM = 14

        /** No compression, or gzip: what MapLibre reads. */
        private val READABLE = setOf(1, 2)
        private val MAGIC = "PMTiles".toByteArray(Charsets.US_ASCII)
        private const val E7 = 1e-7

        /** The header at the start of [raw], or an [IllegalArgumentException] when it is not a PMTiles v3 archive. */
        fun parse(raw: ByteArray): PmtilesHeader {
            require(raw.size >= HEADER_BYTES) { "too short to be a map" }
            require(raw.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) { "not a PMTiles map" }
            require(raw[7].toInt() == VERSION) { "PMTiles version ${raw[7]}, not $VERSION" }
            val b = ByteBuffer.wrap(raw, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            val q = LongArray(11) { b.getLong(8 + it * 8) }
            fun u8(at: Int) = raw[at].toInt() and 0xFF
            fun deg(at: Int) = b.getInt(at) * E7
            return PmtilesHeader(
                rootOffset = q[0], rootLength = q[1], metadataOffset = q[2], metadataLength = q[3],
                leafOffset = q[4], leafLength = q[5], dataOffset = q[6], dataLength = q[7], addressedTiles = q[8],
                internalCompression = u8(97), tileCompression = u8(98), tileType = u8(99),
                minZoom = u8(100), maxZoom = u8(101),
                minLon = deg(102), minLat = deg(106), maxLon = deg(110), maxLat = deg(114),
            )
        }
    }
}
