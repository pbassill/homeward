package io.github.pbassill.homeward.parent.place

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.ColorInt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.parent.agoText
import io.github.pbassill.homeward.parent.rememberNow
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.SecondaryButton
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.log.Logger
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.Polygon
import org.maplibre.geojson.Point as MapPoint

/** One phone on the map. [name] and the age of the place are shown under it, beside a dot of the same colour. */
data class MapPlace(val id: String, val name: String, val loc: Loc, @param:ColorInt val colour: Int) {
    /** An old place must not look like where the child is now. */
    fun strength(now: Long): Float = if (now - loc.at > OLD_MILLIS) 0.35f else 1f

    private companion object {
        const val OLD_MILLIS = 15 * 60_000L
    }
}

/**
 * The live map. It only ever adds to the text beneath it: if it cannot start, or its pictures cannot be
 * fetched, it says so and the text still stands.
 *
 * @param focus whose position the map follows, until the parent moves it.
 */
@Composable
fun FamilyMap(places: List<MapPlace>, focus: String?) {
    var attempt by remember { mutableIntStateOf(0) }
    key(attempt) { OneMap(places, focus) { attempt++ } }
}

@Composable
private fun OneMap(places: List<MapPlace>, focus: String?, onRetry: () -> Unit) {
    val context = LocalContext.current
    val map = remember { MapHolder.create(context) }
    if (map == null) {
        Notice(stringResource(R.string.parent_map_failed), NoticeKind.PROBLEM)
        SecondaryButton(stringResource(R.string.parent_try_again), onRetry)
        return
    }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(map, owner) {
        val observer = LifecycleEventObserver { _, event -> map.follow(event) }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            map.close()
        }
    }
    val now by rememberNow()
    val faded = places.map { it.strength(now) }
    LaunchedEffect(map, places, focus, faded) { map.show(places, focus, now) }
    val description = stringResource(R.string.parent_map_description)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AndroidView({ map.view }, Modifier.fillMaxWidth().height(320.dp).semantics { contentDescription = description })
        places.forEach { Legend(it, now) }
        if (map.tilesFailed) {
            Notice(stringResource(R.string.parent_map_no_tiles), NoticeKind.PROBLEM)
            SecondaryButton(stringResource(R.string.parent_try_again), onRetry)
        }
        if (map.moved) SecondaryButton(stringResource(R.string.parent_map_follow), map::followAgain)
    }
}

/** Which dot is whose, and how old it is. The name is written out, because a colour alone is not enough for everybody. */
@Composable
private fun Legend(place: MapPlace, now: Long) {
    Row(Modifier.semantics(mergeDescendants = true) {}, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Box(Modifier.size(14.dp).alpha(place.strength(now)).background(Color(place.colour), CircleShape))
        Text(stringResource(R.string.parent_map_legend, place.name, agoText(place.loc.at, now)), style = MaterialTheme.typography.bodyLarge)
    }
}

/** Keeps every call into MapLibre in one place, where a failure is caught and noted. */
private class MapHolder(val view: MapView) {
    var tilesFailed by mutableStateOf(false)
        private set

    /** The parent has dragged the map, so it no longer moves by itself. */
    var moved by mutableStateOf(false)
        private set

    private var map: MapLibreMap? = null
    private var style: Style? = null
    private var places = emptyList<MapPlace>()
    private var now = 0L
    private var focus: String? = null
    private var centred: String? = null
    private var level = Lifecycle.Event.ON_DESTROY

    @SuppressLint("ClickableViewAccessibility") // Nothing is clicked: this stops the page scrolling under the map.
    private fun begin() {
        view.onCreate(null)
        view.addOnDidFailLoadingMapListener {
            if (!tilesFailed) {
                tilesFailed = true
                // Without the pictures, the dot and its circle still show how accurate the fix is.
                load(Style.Builder().fromJson(EMPTY_STYLE))
            }
        }
        view.setOnTouchListener { v, _ ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            false
        }
        view.getMapAsync { ready ->
            map = ready
            ready.addOnCameraMoveStartedListener { reason ->
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) moved = true
            }
            load(Style.Builder().fromUri(STYLE))
        }
    }

    private fun load(builder: Style.Builder) = quietly("load the map") {
        map?.setStyle(builder) { loaded ->
            style = loaded
            draw()
        }
    }

    fun show(places: List<MapPlace>, focus: String?, now: Long) {
        if (focus != this.focus) moved = false
        this.places = places
        this.now = now
        this.focus = focus
        draw()
    }

    fun followAgain() {
        moved = false
        centred = null
        draw()
    }

    private fun draw() = quietly("draw on the map") {
        val style = style?.takeIf { it.isFullyLoaded } ?: return@quietly
        places.forEach { place -> drawPlace(style, place) }
        val middle = places.firstOrNull { it.id == focus } ?: places.firstOrNull() ?: return@quietly
        val at = LatLng(middle.loc.lat, middle.loc.lon)
        if (centred != middle.id) {
            map?.moveCamera(CameraUpdateFactory.newLatLngZoom(at, zoomFor(middle.loc.acc)))
            centred = middle.id
        } else if (!moved) {
            map?.animateCamera(CameraUpdateFactory.newLatLng(at))
        }
    }

    private fun drawPlace(style: Style, place: MapPlace) {
        val ring = Geo.circle(place.loc.point, place.loc.acc.coerceAtLeast(1.0)).map { MapPoint.fromLngLat(it.lon, it.lat) }
        val circle = Feature.fromGeometry(Polygon.fromLngLats(listOf(ring)))
        val dot = Feature.fromGeometry(MapPoint.fromLngLat(place.loc.lon, place.loc.lat))
        val area = "area-${place.id}"
        val spot = "spot-${place.id}"
        style.getSourceAs<GeoJsonSource>(area)?.setGeoJson(circle) ?: run {
            style.addSource(GeoJsonSource(area, circle))
            style.addLayer(
                FillLayer(area, area).withProperties(
                    PropertyFactory.fillColor(place.colour), PropertyFactory.fillOpacity(0.2f), PropertyFactory.fillOutlineColor(place.colour),
                ),
            )
        }
        style.getSourceAs<GeoJsonSource>(spot)?.setGeoJson(dot) ?: run {
            style.addSource(GeoJsonSource(spot, dot))
            style.addLayer(
                CircleLayer(spot, spot).withProperties(
                    PropertyFactory.circleColor(place.colour), PropertyFactory.circleRadius(8f),
                    PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(3f),
                ),
            )
        }
        style.getLayerAs<CircleLayer>(spot)?.setProperties(PropertyFactory.circleOpacity(place.strength(now)))
    }

    fun follow(event: Lifecycle.Event) = quietly("follow the screen") {
        level = event
        when (event) {
            Lifecycle.Event.ON_START -> view.onStart()
            Lifecycle.Event.ON_RESUME -> view.onResume()
            Lifecycle.Event.ON_PAUSE -> view.onPause()
            Lifecycle.Event.ON_STOP -> view.onStop()
            else -> Unit
        }
    }

    /** The map may leave the screen while the app stays, so it is taken down through each stage in turn. */
    fun close() = quietly("close the map") {
        if (level == Lifecycle.Event.ON_RESUME) view.onPause()
        if (level in setOf(Lifecycle.Event.ON_RESUME, Lifecycle.Event.ON_START, Lifecycle.Event.ON_PAUSE)) view.onStop()
        style = null
        map = null
        view.onDestroy()
    }

    companion object {
        private const val STYLE = "https://tiles.openfreemap.org/styles/liberty"
        private const val EMPTY_STYLE =
            """{"version":8,"sources":{},"layers":[{"id":"paper","type":"background","paint":{"background-color":"#e8ece9"}}]}"""

        fun create(context: Context): MapHolder? {
            var holder: MapHolder? = null
            val started = quietly("start the map") {
                // Requests for tiles and their errors say where the child is.
                Logger.setVerbosity(Logger.NONE)
                HttpRequestUtil.setLogEnabled(false)
                HttpRequestUtil.setPrintRequestUrlOnFailure(false)
                MapLibre.getInstance(context.applicationContext)
                holder = MapHolder(MapView(context)).also { it.begin() }
            }
            return holder.takeIf { started }
        }

        private fun zoomFor(accuracy: Double): Double = when {
            accuracy <= 50 -> 16.0
            accuracy <= 300 -> 14.0
            accuracy <= 2_000 -> 12.0
            else -> 10.0
        }

        private fun quietly(what: String, act: () -> Unit): Boolean = try {
            act()
            true
        } catch (e: RuntimeException) {
            Logs.warn("could not $what", e)
            false
        } catch (e: LinkageError) {
            // The native library is missing or does not suit this phone.
            Logs.warn("could not $what", e)
            false
        }
    }
}
