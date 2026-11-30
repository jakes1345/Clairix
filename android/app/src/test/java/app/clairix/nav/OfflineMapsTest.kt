package app.clairix.nav

import app.clairix.repositoryFile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The offline vector maps: which archives the app accepts (the same rules as
 * tools/graph-builder/pmtiles_info.py), how a download is weighed and offered, which files
 * on the phone count as installed, and the styles built from them, which must name nothing
 * outside the phone.
 */
class OfflineMapsTest {

    private val mb = 1_048_576L

    /** A PMTiles v3 header laid out as Planetiler writes one, for a file of [size] bytes. */
    private fun header(
        size: Long = 5_692_996,
        tileType: Int = 1,
        minZoom: Int = 0,
        maxZoom: Int = 14,
        compression: Int = 2,
        bounds: DoubleArray = doubleArrayOf(-71.9, 41.1, -71.1, 42.1),
        magic: String = "PMTiles",
        version: Int = 3,
    ): ByteArray {
        val b = ByteBuffer.allocate(PmtilesHeader.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        b.put(magic.toByteArray(Charsets.US_ASCII)).put(version.toByte())
        val metaLength = 890L
        val longs = longArrayOf(127, 598, size - metaLength, metaLength, size, 0, 16_384, size - metaLength - 16_384, 184, 184, 184)
        longs.forEach { b.putLong(it) }
        b.put(1).put(compression.toByte()).put(compression.toByte()).put(tileType.toByte()).put(minZoom.toByte()).put(maxZoom.toByte())
        bounds.forEach { b.putInt(Math.round(it * 1e7).toInt()) }
        b.put(10).putInt(0).putInt(0)
        return b.array()
    }

    @Test
    fun aPlanetilerArchiveIsAccepted() {
        val h = PmtilesHeader.parse(header())
        assertEquals(emptyList<String>(), h.problems(5_692_996))
        assertEquals(-71.9, h.minLon, 1e-6)
        assertEquals(42.1, h.maxLat, 1e-6)
        assertTrue(h.covers(41.8, -71.4))
        assertFalse(h.covers(40.7, -74.0))
    }

    @Test
    fun whatTheMapCannotDrawIsRefused() {
        assertTrue(PmtilesHeader.parse(header(tileType = 2)).problems(5_692_996).any { "vector" in it })
        assertTrue(PmtilesHeader.parse(header(maxZoom = 15)).problems(5_692_996).any { "zoom" in it })
        assertTrue(PmtilesHeader.parse(header(compression = 3)).problems(5_692_996).any { "compressed" in it })
        assertTrue(PmtilesHeader.parse(header(bounds = doubleArrayOf(10.0, 10.0, 10.0, 20.0))).problems(5_692_996).any { "area" in it })
        // The same header over a file cut short: its metadata would lie past the end.
        assertTrue(PmtilesHeader.parse(header()).problems(5_000_000).any { "outside the file" in it })
    }

    @Test
    fun anythingButPmtilesVersion3IsNotParsed() {
        for (raw in listOf(header(magic = "MBTiles"), header(version = 2), header().copyOf(100))) {
            try {
                PmtilesHeader.parse(raw)
                fail("parsed ${raw.size} bytes")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun aVectorMapNeedsRoomForItselfAndSomeToSpare() {
        val p = MapDownloads.vectorPlan(300 * mb, freeBytes = 1_000 * mb, metered = true, replacing = false)
        assertEquals(300 * mb, p.downloadBytes)
        assertEquals(300 * mb, p.installedBytes)
        assertEquals(300 * mb + MapDownloads.SPARE_BYTES, p.requiredFreeBytes)
        assertTrue(p.enoughSpace)
        assertTrue(p.metered)
        assertFalse(p.estimated)
        val tight = MapDownloads.vectorPlan(300 * mb, freeBytes = 350 * mb, metered = false, replacing = true)
        assertFalse(tight.enoughSpace)
        assertEquals(50 * mb, tight.missingBytes)
        // Unknown size: offered, with the free space shown, and the owner decides.
        val unknown = MapDownloads.vectorPlan(null, freeBytes = 10 * mb, metered = true, replacing = false)
        assertNull(unknown.requiredFreeBytes)
        assertTrue(unknown.enoughSpace)
    }

    @Test
    fun anUpdateIsOfferedOnlyWhenTheSignedChecksumDiffers() {
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        assertEquals(MapDownloads.VectorOffer.DOWNLOAD, MapDownloads.vectorOffer(installed = false, recorded = null, published = a))
        assertEquals(MapDownloads.VectorOffer.CURRENT, MapDownloads.vectorOffer(installed = true, recorded = a, published = a.uppercase()))
        assertEquals(MapDownloads.VectorOffer.UPDATE, MapDownloads.vectorOffer(installed = true, recorded = a, published = b))
        assertEquals(MapDownloads.VectorOffer.UPDATE, MapDownloads.vectorOffer(installed = true, recorded = null, published = b))
        // Not read yet (offline, or not checked this week): nothing offered.
        assertEquals(MapDownloads.VectorOffer.CURRENT, MapDownloads.vectorOffer(installed = true, recorded = a, published = null))
    }

    @Test
    fun installedFilesAreNamedByRegionAndChecksum() {
        val sha = "0123456789abcdef".repeat(4)
        val name = VectorMapStore.fileName("north-america-us-texas", sha)
        assertEquals("north-america-us-texas.0123456789ab.pmtiles", name)
        assertEquals("north-america-us-texas", VectorMapStore.slugOfFile(name))
        // A download in progress, its checksum record, and anything else are not maps.
        assertNull(VectorMapStore.slugOfFile("north-america-us-texas.pmtiles.tmp"))
        assertNull(VectorMapStore.slugOfFile("north-america-us-texas.pmtiles.sha256"))
        assertNull(VectorMapStore.slugOfFile("north-america-us-texas.pmtiles"))
        assertNull(VectorMapStore.slugOfFile("../x.0123456789ab.pmtiles"))
        assertNull(VectorMapStore.slugOfFile("texas.0123456789AB.pmtiles"))
        assertEquals(
            "https://github.com/jakes1345/Clairix/releases/download/maps-north-america-us-texas/map-north-america-us-texas.pmtiles",
            VectorMapStore.downloadUrl("north-america-us-texas"),
        )
    }

    @Test
    fun anyInstalledMapTakesEveryMapOffline() {
        val ri = VectorMapFile("north-america-us-rhode-island", "/data/maps/ri.pmtiles")
        val ct = VectorMapFile("north-america-us-connecticut", "/data/maps/ct.pmtiles")
        assertEquals(MapBackground.Online(TileConfig.DEFAULT), MapBackground.choose(emptyList(), TileConfig.DEFAULT))
        assertEquals(MapBackground.Offline(listOf(ct, ri)), MapBackground.choose(listOf(ri, ct), TileConfig.DEFAULT))
    }

    private fun template(): String = repositoryFile("android/app/src/main/assets/map/style.json").readText()

    @Test
    fun theOfflineStyleDrawsEveryInstalledMapFromThePhoneAlone() {
        val maps = listOf(
            VectorMapFile("north-america-us-connecticut", "/data/user/0/app.clairix/no_backup/maps/ct.0123456789ab.pmtiles"),
            VectorMapFile("north-america-us-rhode-island", "/data/user/0/app.clairix/no_backup/maps/ri.0123456789ab.pmtiles"),
        )
        val text = OfflineStyle.vector(template(), maps)
        val style = JSONObject(text)
        val sources = style.getJSONObject("sources")
        assertEquals(setOf("omt-north-america-us-connecticut", "omt-north-america-us-rhode-island"), sources.keys().asSequence().toSet())
        assertEquals(
            "pmtiles://file:///data/user/0/app.clairix/no_backup/maps/ri.0123456789ab.pmtiles",
            sources.getJSONObject("omt-north-america-us-rhode-island").getString("url"),
        )
        // Nothing in the style names an address off the phone: no tile server, no fonts, no sprite.
        val unescaped = text.replace("\\/", "/")
        assertFalse(Regex("https?://").containsMatchIn(unescaped))
        assertEquals(OfflineStyle.GLYPHS, style.getString("glyphs"))
        assertFalse(style.has("sprite"))
        // One copy of each layer per map, every one naming a source that exists, ids unique.
        val layers = style.getJSONArray("layers")
        val ids = (0 until layers.length()).map { layers.getJSONObject(it).getString("id") }
        assertEquals(ids.size, ids.toSet().size)
        val sourced = (0 until layers.length()).map { layers.getJSONObject(it) }.filter { it.has("source") }
        assertTrue(sourced.all { sources.has(it.getString("source")) })
        val templateLayers = JSONObject(template()).getJSONArray("layers")
        val templateSourced = (0 until templateLayers.length()).count { templateLayers.getJSONObject(it).has("source") }
        assertEquals(templateSourced * 2, sourced.size)
        assertEquals(templateLayers.length() - templateSourced, layers.length() - sourced.size)
    }

    @Test
    fun theTemplateDrawsOnlyFromTheOneSourceAndTheGlyphsItNeedsAreBuiltIn() {
        val style = JSONObject(template())
        assertEquals(0, style.getJSONObject("sources").length())
        assertFalse(style.has("sprite"))
        val layers = style.getJSONArray("layers")
        val fonts = mutableSetOf<String>()
        for (i in 0 until layers.length()) {
            val layer = layers.getJSONObject(i)
            if (layer.has("source")) assertEquals(OfflineStyle.TEMPLATE_SOURCE, layer.getString("source"))
            // No layer names an icon: there is no sprite to read one from.
            assertFalse(layer.optJSONObject("layout")?.has("icon-image") ?: false)
            layer.optJSONObject("layout")?.optJSONArray("text-font")?.let { f -> for (j in 0 until f.length()) fonts += f.getString(j) }
        }
        assertEquals(setOf("Noto Sans Regular", "Noto Sans Medium"), fonts)
        val glyphs = File(repositoryFile("android/app/src/main/assets/map/style.json").parentFile, "glyphs")
        for (font in fonts) {
            // Every block a label can ask for is in the APK, so no request ever fails.
            for (block in 0 until 256) {
                val start = block * 256
                assertTrue("$font $start", File(glyphs, "$font/$start-${start + 255}.pbf").isFile)
            }
        }
        assertTrue(File(glyphs, "OFL.txt").readText().contains("SIL OPEN FONT LICENSE"))
    }

    @Test
    fun theOnlineStyleDrawsTheSignedServersTilesAlone() {
        val style = JSONObject(OfflineStyle.raster(TileConfig.DEFAULT))
        val source = style.getJSONObject("sources").getJSONObject(OfflineStyle.RASTER_SOURCE)
        assertEquals("raster", source.getString("type"))
        assertEquals(TileConfig.OSM_URL, source.getJSONArray("tiles").getString(0))
        assertEquals(256, source.getInt("tileSize"))
        assertEquals(19, source.getInt("maxzoom"))
        assertEquals(1, style.getJSONObject("sources").length())
    }

    @Test
    fun aRelativePathIsNeverAMapAddress() {
        assertEquals("pmtiles://file:///a/b.pmtiles", OfflineStyle.pmtilesUrl("/a/b.pmtiles"))
        try {
            OfflineStyle.pmtilesUrl("b.pmtiles")
            fail("accepted a relative path")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }
}
