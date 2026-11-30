package app.clairix.nav

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.RectF
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.clairix.comms.RelayDirectory
import app.clairix.ui.components.ClairixShapes
import app.clairix.ui.theme.ClairixTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

/** A feature property: the line a tap on it shows. */
const val FEATURE_TITLE = "title"

/** A feature property: the second line a tap on it shows. */
const val FEATURE_SNIPPET = "snippet"

/** A point on the map as a GeoJSON feature, with the tap text and any other properties. */
fun pointFeature(lat: Double, lon: Double, title: String? = null, snippet: String? = null, props: Map<String, Any> = emptyMap()): Feature =
    Feature.fromGeometry(Point.fromLngLat(lon, lat)).also { withProperties(it, title, snippet, props) }

/** A line on the map as a GeoJSON feature; null for fewer than two points. */
fun lineFeature(points: List<LatLon>, title: String? = null, snippet: String? = null, props: Map<String, Any> = emptyMap()): Feature? {
    if (points.size < 2) return null
    return Feature.fromGeometry(LineString.fromLngLats(points.map { Point.fromLngLat(it.lon, it.lat) })).also { withProperties(it, title, snippet, props) }
}

private fun withProperties(f: Feature, title: String?, snippet: String?, props: Map<String, Any>) {
    title?.let { f.addStringProperty(FEATURE_TITLE, it) }
    snippet?.let { f.addStringProperty(FEATURE_SNIPPET, it) }
    for ((k, v) in props) {
        when (v) {
            is String -> f.addStringProperty(k, v)
            is Number -> f.addNumberProperty(k, v)
            is Boolean -> f.addBooleanProperty(k, v)
            else -> f.addStringProperty(k, v.toString())
        }
    }
}

/** An ARGB colour as the "rgba(...)" text a style expression reads. */
fun cssColor(argb: Int): String {
    val a = (argb ushr 24) and 0xFF
    return "rgba(${(argb shr 16) and 0xFF},${(argb shr 8) and 0xFF},${argb and 0xFF},${"%.3f".format(java.util.Locale.US, a / 255.0)})"
}

/**
 * What one screen draws over the map: GeoJSON sources it fills ([set]), the layers that draw
 * them and the icons they use. The map's style is replaced whenever its background changes
 * (an offline map installed or removed, a new tile server), which drops every source and
 * layer; [attach] puts them back with the data last set, so a screen never has to know.
 */
class MapOverlays(
    private val sourceIds: List<String>,
    /** The icons the layers name, by id. */
    private val images: () -> Map<String, Bitmap> = { emptyMap() },
    /** Adds the layers over the background, once the sources exist. */
    private val layers: (Style) -> Unit,
) {
    private val data = HashMap<String, FeatureCollection>()
    private var style: Style? = null

    /** Replaces what source [id] draws. Main thread. */
    fun set(id: String, features: List<Feature>) {
        require(id in sourceIds) { "unknown overlay source $id" }
        val fc = FeatureCollection.fromFeatures(features)
        data[id] = fc
        style?.takeIf { it.isFullyLoaded }?.getSourceAs<GeoJsonSource>(id)?.setGeoJson(fc)
    }

    /** Puts the sources, icons and layers on a freshly loaded [style]. Main thread. */
    fun attach(style: Style) {
        this.style = style
        for ((name, bitmap) in images()) style.addImage(name, bitmap)
        for (id in sourceIds) style.addSource(GeoJsonSource(id, data[id] ?: FeatureCollection.fromFeatures(emptyList())))
        layers(style)
    }

    fun detach() {
        style = null
    }
}

/** The style template, read from the app's assets once per process. */
private object StyleTemplate {
    @Volatile private var text: String? = null

    fun read(context: Context): String =
        text ?: context.assets.open(OfflineStyle.TEMPLATE_ASSET).bufferedReader().use { it.readText() }.also { text = it }
}

/**
 * A MapLibre map for a Compose screen: drawn from the offline vector maps on the phone when
 * there are any, from the signed tile setting's server otherwise ([MapBackground]), with
 * [overlays] on top. Nothing is drawn, and nothing requested, until the phone's maps have
 * been listed, so a phone with an offline map never asks a tile server for the first screen.
 *
 * A tap on a feature of [tappable] layers is offered to [onTap] first; when it does not take
 * it, the feature's [FEATURE_TITLE] and [FEATURE_SNIPPET] show in a card over the map, as a
 * marker's bubble did. [onReady] gets the map once, for the screen's own camera and listeners.
 */
@Composable
fun ClairixMapView(
    overlays: MapOverlays,
    camera: CameraPosition,
    modifier: Modifier = Modifier,
    minZoom: Double? = null,
    tappable: List<String> = emptyList(),
    onTap: (Feature) -> Boolean = { false },
    onLongPress: ((LatLng) -> Unit)? = null,
    onReady: (MapLibreMap) -> Unit = {},
) {
    val context = LocalContext.current
    val tap by rememberUpdatedState(onTap)
    val longPress by rememberUpdatedState(onLongPress)
    var info by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }

    val mapView = remember {
        MapTiles.configure(context)
        val options = MapLibreMapOptions.createFromAttributes(context)
            .camera(camera)
            // A TextureView: the map sits in Compose layouts and dialogs, under other views.
            .textureMode(true)
            .logoEnabled(false)
            .attributionEnabled(false)
            .compassEnabled(false)
            .tiltGesturesEnabled(false)
        minZoom?.let { options.minZoomPreference(it) }
        MapView(context, options).apply { onCreate(null) }
    }

    val installed by OfflineMaps.installed.collectAsStateWithLifecycle()
    val config by MapTiles.config.collectAsStateWithLifecycle()
    val listed by produceState(false) {
        withContext(Dispatchers.IO) { OfflineMaps.load(context.applicationContext) }
        value = true
    }
    val background = if (listed) MapBackground.choose(installed, config) else null

    LaunchedEffect(mapView) {
        mapView.getMapAsync { m ->
            m.uiSettings.isAttributionEnabled = false
            m.uiSettings.isLogoEnabled = false
            m.addOnMapClickListener { point ->
                val found = featureAt(m, point, tappable, context)
                when {
                    found != null && tap(found) -> { info = null; true }
                    found?.hasProperty(FEATURE_TITLE) == true -> {
                        info = found.getStringProperty(FEATURE_TITLE) to found.takeIf { it.hasProperty(FEATURE_SNIPPET) }?.getStringProperty(FEATURE_SNIPPET)
                        true
                    }
                    else -> { info = null; false }
                }
            }
            m.addOnMapLongClickListener { point ->
                val handler = longPress ?: return@addOnMapLongClickListener false
                handler(point)
                true
            }
            map = m
            onReady(m)
        }
    }

    LaunchedEffect(map, background) {
        val m = map ?: return@LaunchedEffect
        val bg = background ?: return@LaunchedEffect
        val json = withContext(Dispatchers.IO) { OfflineStyle.forBackground(bg) { StyleTemplate.read(context) } }
        overlays.detach()
        m.setStyle(Style.Builder().fromJson(json)) { style -> overlays.attach(style) }
    }
    // A newer signed tile setting is asked for at most once a day while a map is shown.
    LaunchedEffect(Unit) { RelayDirectory.refreshTilesIfStale(context) }

    MapLifecycle(mapView)

    Box(modifier) {
        AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())
        info?.let { (title, snippet) -> MapInfoCard(title, snippet, Modifier.align(Alignment.BottomCenter)) { info = null } }
    }
}

/** The feature under [point], within a fingertip of it, of the first of [layers] that has one there; null when none has. */
private fun featureAt(map: MapLibreMap, point: LatLng, layers: List<String>, context: Context): Feature? {
    if (layers.isEmpty() || map.style?.isFullyLoaded != true) return null
    val at = map.projection.toScreenLocation(point)
    val r = TAP_RADIUS_DP * context.resources.displayMetrics.density
    val box = RectF(at.x - r, at.y - r, at.x + r, at.y + r)
    // In the order given: the first layer with a feature there wins.
    return layers.asSequence()
        .filter { map.style?.getLayer(it) != null }
        .mapNotNull { map.queryRenderedFeatures(box, it).firstOrNull() }
        .firstOrNull()
}

private const val TAP_RADIUS_DP = 14f

/** What a tapped marker or line is, over the bottom of the map; a tap closes it. */
@Composable
private fun MapInfoCard(title: String, snippet: String?, modifier: Modifier, onDismiss: () -> Unit) {
    val c = ClairixTheme.colors
    Column(
        modifier
            .padding(start = 12.dp, end = 88.dp, bottom = 96.dp)
            .fillMaxWidth()
            .background(c.surfaceRaised.copy(alpha = 0.97f), ClairixShapes.Card)
            .border(1.dp, c.border, ClairixShapes.Card)
            .clickable(onClick = onDismiss)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = c.text)
        snippet?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.textSubtle) }
    }
}

/**
 * The MapView follows the Activity's lifecycle, not just composition: started and resumed
 * with it, paused and stopped when the app goes to the background, and destroyed when the
 * screen leaves, so its render thread and memory go with it. Decoded tiles held in memory
 * go when the system asks for memory back ([NavMemory]); they are read again from the
 * offline map or the tile cache when the map is next seen.
 */
@Composable
private fun MapLifecycle(mapView: MapView) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, mapView) {
        var started = false
        var resumed = false
        fun start() { if (!started) { mapView.onStart(); started = true } }
        fun resume() { start(); if (!resumed) { mapView.onResume(); resumed = true } }
        fun pause() { if (resumed) { mapView.onPause(); resumed = false } }
        fun stop() { pause(); if (started) { mapView.onStop(); started = false } }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> start()
                Lifecycle.Event.ON_RESUME -> resume()
                Lifecycle.Event.ON_PAUSE -> pause()
                Lifecycle.Event.ON_STOP -> stop()
                else -> Unit
            }
        }
        // Registering on an already-resumed lifecycle replays ON_START and ON_RESUME.
        lifecycleOwner.lifecycle.addObserver(observer)
        val app = mapView.context.applicationContext
        val callbacks = object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                if (NavMemory.plan(level, navigating = false).tiles) mapView.onLowMemory()
            }
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            override fun onLowMemory() = mapView.onLowMemory()
        }
        app.registerComponentCallbacks(callbacks)
        onDispose {
            app.unregisterComponentCallbacks(callbacks)
            lifecycleOwner.lifecycle.removeObserver(observer)
            stop()
            mapView.onDestroy()
        }
    }
}
