package app.clairix

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.clairix.nav.ClairixMapView
import app.clairix.nav.MapAttribution
import app.clairix.nav.MapOverlays
import app.clairix.nav.TilesUnavailableNotice
import app.clairix.nav.cssColor
import app.clairix.nav.pointFeature
import app.clairix.ui.components.ClairixTopBar
import app.clairix.ui.theme.ClairixTheme
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory

/**
 * One of the owner's places on the map, full screen, when she asks to see it.
 * The Places cards on the Patterns page name a place and no longer print its
 * coordinates; this is where she sees where it is. The map is drawn from the
 * offline vector maps on the phone when there are any, and then nothing is
 * fetched; otherwise its tiles come from the maps' tile server, as on the Map
 * tab (OpenStreetMap's unless the signed tile setting names another, see
 * MapTiles), which sees this phone's IP address and the area shown, and only
 * once she opens it.
 */
@Composable
internal fun PlaceMapDialog(label: String, lat: Double, lon: Double, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val c = ClairixTheme.colors
        Column(Modifier.fillMaxSize().background(c.base)) {
            ClairixTopBar(title = label, onBack = onDismiss)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                PlaceMapView(label = label, lat = lat, lon = lon)
                TilesUnavailableNotice(
                    stringResource(R.string.scan_the_place_is_still_marked_where),
                    Modifier.align(Alignment.TopCenter).padding(12.dp)
                )
            }
            // The tile server's data credit, opening the licence page when tapped.
            MapAttribution(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }
    }
}

@Composable
private fun PlaceMapView(label: String, lat: Double, lon: Double) {
    val fill = cssColor(ClairixTheme.colors.accent.toArgb())
    val ring = cssColor(ClairixTheme.colors.text.toArgb())
    val overlays = remember(fill, ring) {
        MapOverlays(listOf(PLACE_SOURCE)) { style ->
            // A filled dot with a ring: the Map tab's marker style.
            style.addLayer(
                CircleLayer(PLACE_SOURCE, PLACE_SOURCE).withProperties(
                    PropertyFactory.circleRadius(9f),
                    PropertyFactory.circleColor(fill),
                    PropertyFactory.circleStrokeColor(ring),
                    PropertyFactory.circleStrokeWidth(3.5f),
                ),
            )
        }
    }
    LaunchedEffect(overlays, label, lat, lon) { overlays.set(PLACE_SOURCE, listOf(pointFeature(lat, lon, title = label))) }
    // Zoom 15 here is what zoom 16 was on the old tile map: MapLibre's tiles are twice the size.
    ClairixMapView(
        overlays = overlays,
        camera = CameraPosition.Builder().target(LatLng(lat, lon)).zoom(15.0).build(),
        modifier = Modifier.fillMaxSize(),
        tappable = listOf(PLACE_SOURCE),
    )
}

private const val PLACE_SOURCE = "place"
