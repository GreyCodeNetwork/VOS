package io.greycode.vos.ui.components

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Looper
import android.util.LruCache
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import io.greycode.vos.vm.SpoofProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sinh
import kotlin.math.tan

data class MapSearchResult(
    val label: String,
    val subtitle: String,
    val lat: Double,
    val lng: Double,
)

/** Pure Web Mercator projection & geocoding parsers, also unit-tested cleanly on JVM. */
object MapGeoUtil {
    private val json = Json { ignoreUnknownKeys = true }

    fun lngToWorldX(lng: Double, worldPx: Double): Double = ((lng + 180.0) / 360.0) * worldPx

    fun latToWorldY(lat: Double, worldPx: Double): Double {
        val clamped = lat.coerceIn(-85.05112878, 85.05112878)
        val rad = Math.toRadians(clamped)
        return (1.0 - ln(tan(rad) + 1.0 / cos(rad)) / PI) / 2.0 * worldPx
    }

    fun worldXToLng(wx: Double, worldPx: Double): Double {
        var lng = (wx / worldPx) * 360.0 - 180.0
        while (lng < -180.0) lng += 360.0
        while (lng > 180.0) lng -= 360.0
        return lng
    }

    fun worldYToLat(wy: Double, worldPx: Double): Double {
        val yNorm = (wy / worldPx).coerceIn(0.0, 1.0)
        val n = PI - 2.0 * PI * yNorm
        return Math.toDegrees(atan(sinh(n))).coerceIn(-85.05112878, 85.05112878)
    }

    /** Parses `"lat, lng"` or `"lat lng"` coordinate strings directly without network calls. */
    fun parseCoordinateQuery(query: String): MapSearchResult? {
        val parts = query.trim().split(Regex("[,\\s]+")).filter { it.isNotBlank() }
        if (parts.size != 2) return null
        val lat = parts[0].toDoubleOrNull() ?: return null
        val lng = parts[1].toDoubleOrNull() ?: return null
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
        val coords = String.format(Locale.ROOT, "%.4f, %.4f", lat, lng)
        return MapSearchResult(label = "Pin $coords", subtitle = coords, lat = lat, lng = lng)
    }

    /** Parses Nominatim `/search?format=json` output into concise selectable rows. */
    fun parseNominatimJson(raw: String): List<MapSearchResult> = runCatching {
        val arr = json.parseToJsonElement(raw).jsonArray
        arr.mapNotNull { el ->
            val obj = el.jsonObject
            val lat = obj["lat"]?.jsonPrimitive?.content?.toDoubleOrNull()
                ?: obj["lat"]?.jsonPrimitive?.doubleOrNull
                ?: return@mapNotNull null
            val lng = obj["lon"]?.jsonPrimitive?.content?.toDoubleOrNull()
                ?: obj["lon"]?.jsonPrimitive?.doubleOrNull
                ?: return@mapNotNull null
            val display = obj["display_name"]?.jsonPrimitive?.content.orEmpty().trim()
            val shortLabel = display.split(',').firstOrNull()?.trim().orEmpty().ifBlank {
                String.format(Locale.ROOT, "%.4f, %.4f", lat, lng)
            }
            MapSearchResult(
                label = shortLabel.take(36),
                subtitle = display.ifBlank { String.format(Locale.ROOT, "%.4f, %.4f", lat, lng) },
                lat = lat,
                lng = lng,
            )
        }
    }.getOrDefault(emptyList())
}

private object OsmTileStore {
    private val mem = object : LruCache<String, ImageBitmap>(120) {}
    private val inflight = HashSet<String>()
    private val lock = Any()

    fun getCached(key: String): ImageBitmap? = synchronized(lock) { mem.get(key) }

    fun markInflight(key: String): Boolean = synchronized(lock) {
        if (mem.get(key) != null || inflight.contains(key)) return false
        inflight.add(key)
        true
    }

    suspend fun fetchTile(context: Context, z: Int, x: Int, y: Int, key: String): ImageBitmap? = withContext(Dispatchers.IO) {
        try {
            val diskDir = File(context.cacheDir, "osm_tiles_v2/$z/$x")
            val diskFile = File(diskDir, "$y.png")
            val bytes = if (diskFile.exists() && diskFile.length() > 100) {
                runCatching { diskFile.readBytes() }.getOrNull()
            } else {
                null
            } ?: run {
                val urls = listOf(
                    "https://tile.openstreetmap.org/$z/$x/$y.png",
                    "https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/$z/$y/$x",
                )
                var downloaded: ByteArray? = null
                for (u in urls) {
                    val b = runCatching {
                        val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 5000
                            readTimeout = 5000
                            setRequestProperty("User-Agent", "VOS/0.8.0 (Android)")
                        }
                        conn.inputStream.use { it.readBytes() }.takeIf { conn.responseCode in 200..299 && it.size > 100 }
                    }.getOrNull()
                    if (b != null) {
                        downloaded = b
                        runCatching {
                            diskDir.mkdirs()
                            diskFile.writeBytes(b)
                        }
                        break
                    }
                }
                downloaded
            }
            val bmp = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
            if (bmp != null) {
                synchronized(lock) { mem.put(key, bmp) }
            }
            bmp
        } finally {
            synchronized(lock) { inflight.remove(key) }
        }
    }
}

private suspend fun searchPlaces(context: Context, query: String): List<MapSearchResult> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return emptyList()
    MapGeoUtil.parseCoordinateQuery(trimmed)?.let { return listOf(it) }

    val nominatim = withContext(Dispatchers.IO) {
        runCatching {
            val q = URLEncoder.encode(trimmed, "UTF-8")
            val conn = (URL("https://nominatim.openstreetmap.org/search?format=json&limit=5&q=$q")
                .openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("User-Agent", "VOS/0.8.0 (Android)")
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode in 200..299) {
                MapGeoUtil.parseNominatimJson(conn.inputStream.bufferedReader().readText())
            } else {
                emptyList()
            }
        }.getOrDefault(emptyList())
    }
    if (nominatim.isNotEmpty()) return nominatim

    return withContext(Dispatchers.IO) {
        runCatching {
            @Suppress("DEPRECATION")
            val addrs = Geocoder(context, Locale.getDefault()).getFromLocationName(trimmed, 5).orEmpty()
            addrs.mapNotNull { a ->
                val label = listOfNotNull(a.locality, a.adminArea, a.countryName).firstOrNull()
                    ?: String.format(Locale.ROOT, "%.4f, %.4f", a.latitude, a.longitude)
                val sub = (0..a.maxAddressLineIndex).mapNotNull { a.getAddressLine(it) }.joinToString(", ")
                    .ifBlank { label }
                MapSearchResult(label.take(36), sub, a.latitude, a.longitude)
            }
        }.getOrDefault(emptyList())
    }
}

/**
 * Interactive OpenStreetMap slippy-tile map with place/coordinate search, drag-to-pan,
 * zoom controls, and tap / long-press to drop a spoof GPS pin.
 */
@Composable
fun LocationMapCard(
    placeLabel: String,
    coordsLabel: String,
    selectedLat: Double?,
    selectedLng: Double?,
    onSelectLocation: (label: String, lat: Double, lng: Double) -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()

    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<MapSearchResult>>(emptyList()) }

    var centerLat by remember { mutableDoubleStateOf(selectedLat ?: 20.5937) }
    var centerLng by remember { mutableDoubleStateOf(selectedLng ?: 78.9629) }
    var zoom by remember { mutableIntStateOf(if (selectedLat != null) 11 else 3) }
    var mapSize by remember { mutableStateOf(IntSize.Zero) }
    var tileTick by remember { mutableIntStateOf(0) }
    var skipNextRecenter by remember { mutableStateOf(false) }

    var myLat by remember { mutableStateOf<Double?>(null) }
    var myLng by remember { mutableStateOf<Double?>(null) }
    var locating by remember { mutableStateOf(false) }

    val locateHostNow: () -> Unit = {
        if (!locating) {
            locating = true
            searchError = null
            scope.launch {
                val loc = fetchHostCurrentLocation(context)
                locating = false
                if (loc != null) {
                    myLat = loc.first
                    myLng = loc.second
                    centerLat = loc.first
                    centerLng = loc.second
                    if (zoom < 13) zoom = 14
                } else {
                    searchError = "Turn on device Location (GPS) to show current position"
                }
            }
        }
    }

    // Only an activity can ask for a permission. The floating window belongs to a service, and
    // creating the launcher there crashes the app.
    val permLauncher = if (LocalActivityResultRegistryOwner.current != null) {
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            if (granted) locateHostNow()
            else searchError = "Location permission is required to show your current position"
        }
    } else {
        null
    }

    val onLocateClick: () -> Unit = {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (hasFine || hasCoarse) {
            locateHostNow()
        } else if (permLauncher == null) {
            searchError = "Open Spoof in the VOS app and tap this button there to allow location"
        } else {
            permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }

    // Keep map synced when user picks a city chip or search result externally.
    LaunchedEffect(selectedLat, selectedLng) {
        if (skipNextRecenter) {
            skipNextRecenter = false
            return@LaunchedEffect
        }
        if (selectedLat != null && selectedLng != null) {
            centerLat = selectedLat
            centerLng = selectedLng
            if (zoom < 10) zoom = 11
        } else {
            zoom = 3
        }
    }

    val runSearch = {
        if (query.isNotBlank() && !searching) {
            keyboard?.hide()
            searching = true
            searchError = null
            scope.launch {
                val found = searchPlaces(context, query)
                searching = false
                if (found.isEmpty()) {
                    results = emptyList()
                    searchError = "No places found"
                } else if (found.size == 1 && MapGeoUtil.parseCoordinateQuery(query) != null) {
                    val item = found.first()
                    results = emptyList()
                    centerLat = item.lat
                    centerLng = item.lng
                    zoom = 13
                    onSelectLocation(item.label, item.lat, item.lng)
                } else {
                    results = found
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Search bar + submit button
        Row(
            Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Rounded.Search, contentDescription = null, tint = Nb.Text3, modifier = Modifier.size(18.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text("Search place, address, or lat, lng", style = ui(Nb.T12, 400, Nb.Text4), maxLines = 1)
                }
                BasicTextField(
                    value = query,
                    onValueChange = {
                        query = it
                        searchError = null
                        if (it.isBlank()) results = emptyList()
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { runSearch() }),
                    textStyle = ui(Nb.T13, 400, Nb.Text),
                    cursorBrush = SolidColor(Nb.Accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = "Clear search",
                    tint = Nb.Text3,
                    modifier = Modifier.size(18.dp).clip(CircleShape).clickable {
                        query = ""
                        results = emptyList()
                        searchError = null
                    },
                )
            }
            Text(
                if (searching) "…" else "Search",
                style = ui(Nb.T12, 600, Nb.Accent),
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !searching) { runSearch() }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
        }

        if (searchError != null) {
            Text(searchError!!, style = ui(Nb.T11, 400, Nb.Text3), modifier = Modifier.padding(horizontal = 4.dp))
        }

        if (results.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface)
                    .heightIn(max = 210.dp),
            ) {
                results.forEachIndexed { idx, item ->
                    if (idx > 0) HorizontalDivider(color = Nb.MapLine, thickness = 0.75.dp)
                    Column(
                        Modifier.fillMaxWidth().clickable {
                            results = emptyList()
                            query = item.label
                            centerLat = item.lat
                            centerLng = item.lng
                            zoom = 13
                            onSelectLocation(item.label, item.lat, item.lng)
                        }.padding(horizontal = 12.dp, vertical = 9.dp),
                    ) {
                        Text(item.label, style = ui(Nb.T13, 500, Nb.Text), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(item.subtitle, style = ui(Nb.T11, 400, Nb.Text3), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        // Interactive Slippy-Tile Map
        val tilePx = with(density) { 256.dp.toPx() }
        val nInt = 1 shl zoom
        val worldPx = tilePx.toDouble() * nInt

        val dropPinAt: (Offset) -> Unit = { pos ->
            if (mapSize.width > 0 && mapSize.height > 0) {
                val cwx = MapGeoUtil.lngToWorldX(centerLng, worldPx)
                val cwy = MapGeoUtil.latToWorldY(centerLat, worldPx)
                val wx = cwx + (pos.x - mapSize.width / 2.0)
                val wy = cwy + (pos.y - mapSize.height / 2.0)
                val lat = MapGeoUtil.worldYToLat(wy, worldPx)
                val lng = MapGeoUtil.worldXToLng(wx, worldPx)
                skipNextRecenter = true
                onSelectLocation(SpoofProfile.CUSTOM_PIN, lat, lng)
            }
        }

        Box(
            Modifier.fillMaxWidth().height(248.dp).clip(RoundedCornerShape(Nb.R24)).background(Nb.MapBg)
                .onSizeChanged { mapSize = it }
                .pointerInput(zoom, mapSize) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        val w = tilePx.toDouble() * (1 shl zoom)
                        val cwx = MapGeoUtil.lngToWorldX(centerLng, w) - dragAmount.x
                        val cwy = MapGeoUtil.latToWorldY(centerLat, w) - dragAmount.y
                        centerLng = MapGeoUtil.worldXToLng(cwx, w)
                        centerLat = MapGeoUtil.worldYToLat(cwy, w)
                    }
                }
                .pointerInput(zoom, centerLat, centerLng, mapSize) {
                    detectTapGestures(
                        onTap = dropPinAt,
                        onLongPress = dropPinAt,
                    )
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val unusedTick = tileTick
                if (unusedTick < 0) return@Canvas

                // Subtle grid base so pan/tile-load never flickers
                val step = 28.dp.toPx()
                var gy = step - 1f
                while (gy < size.height) { drawLine(Nb.MapLine, Offset(0f, gy), Offset(size.width, gy), 1.dp.toPx()); gy += step }
                var gx = step - 1f
                while (gx < size.width) { drawLine(Nb.MapLine, Offset(gx, 0f), Offset(gx, size.height), 1.dp.toPx()); gx += step }

                val cwx = MapGeoUtil.lngToWorldX(centerLng, worldPx)
                val cwy = MapGeoUtil.latToWorldY(centerLat, worldPx)
                val leftPx = cwx - size.width / 2.0
                val topPx = cwy - size.height / 2.0

                val minTx = floor(leftPx / tilePx).toInt()
                val maxTx = ceil((leftPx + size.width) / tilePx).toInt()
                val minTy = floor(topPx / tilePx).toInt().coerceIn(0, nInt - 1)
                val maxTy = ceil((topPx + size.height) / tilePx).toInt().coerceIn(0, nInt - 1)

                val tilePxCeil = ceil(tilePx).toInt()
                for (ty in minTy..maxTy) {
                    for (txRaw in minTx..maxTx) {
                        val tx = ((txRaw % nInt) + nInt) % nInt
                        val key = "$zoom/$tx/$ty"
                        val bmp = OsmTileStore.getCached(key)
                        if (bmp != null) {
                            val drawX = (txRaw * tilePx.toDouble() - leftPx).roundToInt()
                            val drawY = (ty * tilePx.toDouble() - topPx).roundToInt()
                            drawImage(
                                image = bmp,
                                dstOffset = IntOffset(drawX, drawY),
                                dstSize = IntSize(tilePxCeil, tilePxCeil),
                            )
                        } else if (OsmTileStore.markInflight(key)) {
                            scope.launch {
                                if (OsmTileStore.fetchTile(context, zoom, tx, ty, key) != null) {
                                    tileTick++
                                }
                            }
                        }
                    }
                }
            }

            // Current host device location indicator (blue dot when Locate was tapped)
            val hostLat = myLat
            val hostLng = myLng
            if (hostLat != null && hostLng != null && mapSize.width > 0 && mapSize.height > 0) {
                val cwx = MapGeoUtil.lngToWorldX(centerLng, worldPx)
                val cwy = MapGeoUtil.latToWorldY(centerLat, worldPx)
                val hwx = MapGeoUtil.lngToWorldX(hostLng, worldPx)
                val hwy = MapGeoUtil.latToWorldY(hostLat, worldPx)
                var hdx = hwx - cwx
                if (hdx > worldPx / 2.0) hdx -= worldPx
                if (hdx < -worldPx / 2.0) hdx += worldPx
                val hx = (mapSize.width / 2.0 + hdx).roundToInt()
                val hy = (mapSize.height / 2.0 + (hwy - cwy)).roundToInt()
                val dotHalf = with(density) { 12.dp.roundToPx() }
                Box(
                    Modifier.offset { IntOffset(hx - dotHalf, hy - dotHalf) }
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(Color(0x382979FF)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(12.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF2979FF))
                            .border(2.dp, Color.White, CircleShape),
                    )
                }
            }

            // Projected spoof pin marker (tracks its real coordinate as map pans/zooms)
            if (selectedLat != null && selectedLng != null && mapSize.width > 0 && mapSize.height > 0) {
                val cwx = MapGeoUtil.lngToWorldX(centerLng, worldPx)
                val cwy = MapGeoUtil.latToWorldY(centerLat, worldPx)
                val pwx = MapGeoUtil.lngToWorldX(selectedLng, worldPx)
                val pwy = MapGeoUtil.latToWorldY(selectedLat, worldPx)
                var dx = (pwx - cwx)
                if (dx > worldPx / 2.0) dx -= worldPx
                if (dx < -worldPx / 2.0) dx += worldPx
                val sx = (mapSize.width / 2.0 + dx).roundToInt()
                val sy = (mapSize.height / 2.0 + (pwy - cwy)).roundToInt()
                val pinHalf = with(density) { 20.dp.roundToPx() }
                val pinHeight = with(density) { 40.dp.roundToPx() }
                Box(Modifier.offset { IntOffset(sx - pinHalf, sy - pinHeight) }) {
                    NbIcon(NbIcons.Pin, 40.dp, Nb.Accent)
                }
            }

            // Active location chip bottom-left
            val chipText = when {
                selectedLat != null && selectedLng != null -> "$placeLabel · $coordsLabel"
                hostLat != null && hostLng != null -> String.format(Locale.ROOT, "Current · %.4f, %.4f", hostLat, hostLng)
                else -> "Real location · tap map to pin"
            }
            Text(
                chipText,
                style = mono(Nb.T11_5, 400, Nb.Text),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.BottomStart)
                    .padding(start = 12.dp, bottom = 12.dp, end = 58.dp).clip(RoundedCornerShape(10.dp))
                    .background(Nb.CoordsChip).padding(horizontal = 10.dp, vertical = 6.dp),
            )

            // Zoom & recenter controls bottom-right
            Column(
                Modifier.align(Alignment.BottomEnd).padding(10.dp)
                    .clip(RoundedCornerShape(12.dp)).background(Nb.CoordsChip),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                MapControlButton(Icons.Rounded.Add, "Zoom in") { zoom = (zoom + 1).coerceAtMost(17) }
                HorizontalDivider(color = Nb.MapLine, thickness = 0.75.dp, modifier = Modifier.size(width = 28.dp, height = 0.75.dp))
                MapControlButton(Icons.Rounded.Remove, "Zoom out") { zoom = (zoom - 1).coerceAtLeast(2) }
                HorizontalDivider(color = Nb.MapLine, thickness = 0.75.dp, modifier = Modifier.size(width = 28.dp, height = 0.75.dp))
                MapControlButton(Icons.Rounded.MyLocation, "Show current location") {
                    onLocateClick()
                }
            }
        }
    }
}

@SuppressLint("MissingPermission")
internal suspend fun fetchHostCurrentLocation(context: Context): Pair<Double, Double>? {
    val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    if (!hasFine && !hasCoarse) return null

    val lm = context.getSystemService(LocationManager::class.java) ?: return null
    val providers = buildList {
        if (Build.VERSION.SDK_INT >= 31 && runCatching { lm.hasProvider(LocationManager.FUSED_PROVIDER) && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false)) {
            add(LocationManager.FUSED_PROVIDER)
        }
        if (hasFine && runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
            add(LocationManager.GPS_PROVIDER)
        }
        if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
            add(LocationManager.NETWORK_PROVIDER)
        }
        if (runCatching { lm.isProviderEnabled(LocationManager.PASSIVE_PROVIDER) }.getOrDefault(false)) {
            add(LocationManager.PASSIVE_PROVIDER)
        }
    }

    val bestCached = withContext(Dispatchers.IO) {
        var best: Location? = null
        for (p in providers) {
            val l = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (best == null || l.time > best.time) best = l
        }
        best
    }
    // Return recent (< 2 min) fix quickly while still trying a fresh fix when stale/absent.
    if (bestCached != null && System.currentTimeMillis() - bestCached.time < 120_000L) {
        return bestCached.latitude to bestCached.longitude
    }

    val primary = providers.firstOrNull { it != LocationManager.PASSIVE_PROVIDER }
    if (primary != null) {
        val fresh = withTimeoutOrNull(3_000L) {
            suspendCancellableCoroutine<Location?> { cont ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val sig = CancellationSignal()
                    cont.invokeOnCancellation { sig.cancel() }
                    runCatching {
                        lm.getCurrentLocation(primary, sig, ContextCompat.getMainExecutor(context)) { loc ->
                            if (cont.isActive) cont.resumeWith(Result.success(loc))
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resumeWith(Result.success(null))
                    }
                } else {
                    @Suppress("DEPRECATION")
                    runCatching {
                        val listener = object : android.location.LocationListener {
                            override fun onLocationChanged(loc: Location) {
                                if (cont.isActive) cont.resumeWith(Result.success(loc))
                            }
                            override fun onProviderEnabled(p: String) {}
                            override fun onProviderDisabled(p: String) {}
                            @Deprecated("Deprecated in Java")
                            override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}
                        }
                        lm.requestSingleUpdate(primary, listener, Looper.getMainLooper())
                        cont.invokeOnCancellation { runCatching { lm.removeUpdates(listener) } }
                    }.onFailure {
                        if (cont.isActive) cont.resumeWith(Result.success(null))
                    }
                }
            }
        }
        if (fresh != null) return fresh.latitude to fresh.longitude
    }
    return bestCached?.let { it.latitude to it.longitude }
}

@Composable
private fun MapControlButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: () -> Unit,
) {
    Box(
        Modifier.size(34.dp).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, tint = Nb.Text, modifier = Modifier.size(18.dp))
    }
}
