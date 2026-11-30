package app.clairix.nav

import org.json.JSONArray
import org.json.JSONObject

/** An offline vector map installed on the phone: its region and the absolute path of its PMTiles file. */
data class VectorMapFile(val slug: String, val path: String)

/**
 * What every map in the app draws its background from: the offline vector maps on the phone
 * when there are any, otherwise the signed tile setting's server.
 */
sealed interface MapBackground {
    /** The installed vector maps, read from the phone's storage; nothing is fetched. */
    data class Offline(val maps: List<VectorMapFile>) : MapBackground

    /** Raster tiles from [config]'s server, while no vector map is installed. */
    data class Online(val config: TileConfig) : MapBackground

    companion object {
        /**
         * Offline as soon as one vector map is installed: from then on no map asks a tile
         * server for anything, so no server learns where the owner looks. Outside the
         * installed states the map is blank (the route, the position and the markers are
         * still drawn), as it is offline without one.
         */
        fun choose(installed: List<VectorMapFile>, config: TileConfig): MapBackground =
            if (installed.isNotEmpty()) Offline(installed.sortedBy { it.slug }) else Online(config)
    }
}

/**
 * The map styles MapLibre draws, built from the style template in the app's assets
 * (assets/map/style.json, OpenMapTiles schema) and the backgrounds above. Pure: no Android, so
 * the JVM tests check that an offline style names nothing outside the phone.
 */
object OfflineStyle {

    /** The template, in the app's assets. */
    const val TEMPLATE_ASSET = "map/style.json"

    /** The source the template's layers name, renamed for each installed map. */
    const val TEMPLATE_SOURCE = "openmaptiles"

    /** The label glyphs, in the app's assets (written by tools/graph-builder/map_glyphs.py). */
    const val GLYPHS = "asset://map/glyphs/{fontstack}/{range}.pbf"

    /** The credit the OpenMapTiles schema's licence (CC-BY 4.0) and OpenStreetMap's (ODbL) ask for. */
    const val CREDIT = "© OpenMapTiles © OpenStreetMap contributors"

    /** The land colour under everything, which is also what shows where no map covers. */
    const val BACKGROUND = "#f2efe9"

    /** The id of the source a raster style draws from. */
    const val RASTER_SOURCE = "tiles"

    fun sourceId(slug: String): String = "omt-$slug"

    /** MapLibre's address for a PMTiles file on the phone. */
    fun pmtilesUrl(path: String): String {
        require(path.startsWith("/")) { "not an absolute path: $path" }
        return "pmtiles://file://$path"
    }

    /**
     * The template with one source for each of [maps] and, for each of its layers, one copy
     * per map, in the template's order, so a road of one state is never drawn under the land
     * of the next where two maps overlap at a border. Layers without a source (the
     * background) appear once.
     */
    fun vector(template: String, maps: List<VectorMapFile>): String {
        require(maps.isNotEmpty()) { "no offline map to draw" }
        val style = JSONObject(template)
        val sources = JSONObject()
        for (m in maps) {
            sources.put(
                sourceId(m.slug),
                JSONObject().put("type", "vector").put("url", pmtilesUrl(m.path)).put("attribution", CREDIT),
            )
        }
        val layers = JSONArray()
        val template = style.getJSONArray("layers")
        for (i in 0 until template.length()) {
            val layer = template.getJSONObject(i)
            if (layer.optString("source") != TEMPLATE_SOURCE) {
                layers.put(layer)
                continue
            }
            for (m in maps) {
                val copy = JSONObject(layer.toString())
                copy.put("id", layer.getString("id") + "~" + m.slug)
                copy.put("source", sourceId(m.slug))
                layers.put(copy)
            }
        }
        style.put("glyphs", GLYPHS)
        style.put("sources", sources)
        style.put("layers", layers)
        style.remove("sprite")
        return style.toString()
    }

    /** A style of [config]'s raster tiles over the land colour. */
    fun raster(config: TileConfig): String {
        val source = JSONObject()
            .put("type", "raster")
            .put("tiles", JSONArray().put(config.url))
            .put("tileSize", config.tileSize)
            .put("minzoom", config.minZoom)
            .put("maxzoom", config.maxZoom)
            .put("attribution", config.attribution)
        return JSONObject()
            .put("version", 8)
            .put("name", "Clairix online")
            .put("glyphs", GLYPHS)
            .put("sources", JSONObject().put(RASTER_SOURCE, source))
            .put(
                "layers",
                JSONArray()
                    .put(JSONObject().put("id", "background").put("type", "background").put("paint", JSONObject().put("background-color", BACKGROUND)))
                    .put(JSONObject().put("id", RASTER_SOURCE).put("type", "raster").put("source", RASTER_SOURCE)),
            )
            .toString()
    }

    /** The style for [background], given the template's text. */
    fun forBackground(background: MapBackground, template: () -> String): String = when (background) {
        is MapBackground.Offline -> vector(template(), background.maps)
        is MapBackground.Online -> raster(background.config)
    }
}
