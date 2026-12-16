package io.greycode.vos.bridge.hw

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import io.greycode.vos.vm.HardwareProfile
import io.greycode.vos.vm.SpoofProfile
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/**
 * Provides GNSS fixes and NMEA sentences for NB_CH_GNSS.
 * Supports:
 * - "auto": uses spoofed pin if SpoofProfile has lat/lng, otherwise host GPS
 * - "host_gps": forwards real host LocationManager GPS fixes
 * - "spoof": uses SpoofProfile coordinates (without Android test-provider mock flags)
 * - "off": disables GNSS fixes
 */
class GnssBridge(private val context: Context) {
    private var thread: HandlerThread? = null
    private var listener: LocationListener? = null
    private var cancelSignal: CancellationSignal? = null
    @Volatile
    private var lastHostLocation: Location? = null

    private fun hasLocationPermission(): Pair<Boolean, Boolean> {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return fine to coarse
    }

    private fun candidateProviders(lm: LocationManager, hasFine: Boolean): List<String> {
        val out = LinkedHashSet<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            if (runCatching { lm.hasProvider(LocationManager.FUSED_PROVIDER) && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false)) {
                out += LocationManager.FUSED_PROVIDER
            }
        }
        if (hasFine && runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
            out += LocationManager.GPS_PROVIDER
        }
        if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
            out += LocationManager.NETWORK_PROVIDER
        }
        if (runCatching { lm.isProviderEnabled(LocationManager.PASSIVE_PROVIDER) }.getOrDefault(false)) {
            out += LocationManager.PASSIVE_PROVIDER
        }
        return out.toList()
    }

    @Synchronized
    fun startHostUpdates() {
        val (hasFine, hasCoarse) = hasLocationPermission()
        if (!hasFine && !hasCoarse) return
        if (thread != null) return
        val lm = context.getSystemService(LocationManager::class.java) ?: return
        val t = HandlerThread("vos-gnss").apply { start() }
        thread = t
        val handler = Handler(t.looper)
        val l = LocationListener { loc -> updateBestHostLocation(loc) }
        listener = l
        @SuppressLint("MissingPermission")
        runCatching {
            val providers = candidateProviders(lm, hasFine)
            for (p in providers) {
                runCatching { lm.getLastKnownLocation(p) }.getOrNull()?.let { updateBestHostLocation(it) }
                runCatching { lm.requestLocationUpdates(p, 1000L, 0f, l, t.looper) }
            }
            if (Build.VERSION.SDK_INT >= 30) {
                val cur = lastHostLocation
                val stale = cur == null || (System.currentTimeMillis() - cur.time > 60_000L)
                if (stale) {
                    val sig = CancellationSignal()
                    cancelSignal = sig
                    val activeProvider = providers.firstOrNull { it != LocationManager.PASSIVE_PROVIDER }
                    if (activeProvider != null) {
                        runCatching {
                            lm.getCurrentLocation(activeProvider, sig, { r -> handler.post(r) }) { loc ->
                                if (loc != null) updateBestHostLocation(loc)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun refreshLastKnownFallback(): Location? {
        val (hasFine, hasCoarse) = hasLocationPermission()
        if (!hasFine && !hasCoarse) return null
        val lm = context.getSystemService(LocationManager::class.java) ?: return lastHostLocation
        @SuppressLint("MissingPermission")
        for (p in candidateProviders(lm, hasFine)) {
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()?.let { updateBestHostLocation(it) }
        }
        return lastHostLocation
    }

    private fun updateBestHostLocation(candidate: Location) {
        val cur = lastHostLocation
        if (cur == null) {
            lastHostLocation = candidate
            return
        }
        val dt = candidate.time - cur.time
        val nearSimultaneous = dt >= -2_000L
        val candidateIsGps = candidate.provider == LocationManager.GPS_PROVIDER
        val candidateIsFused = Build.VERSION.SDK_INT >= 31 && candidate.provider == LocationManager.FUSED_PROVIDER
        val curIsGps = cur.provider == LocationManager.GPS_PROVIDER
        val betterAccuracy = candidate.hasAccuracy() && (!cur.hasAccuracy() || candidate.accuracy <= cur.accuracy)
        if (dt > 15_000L || (nearSimultaneous && (candidateIsGps || !curIsGps || candidateIsFused || betterAccuracy))) {
            lastHostLocation = candidate
        }
    }

    fun hostCoordinates(): Pair<Double, Double>? = (lastHostLocation ?: refreshLastKnownFallback())?.let { it.latitude to it.longitude }

    fun isHostPollingActive(): Boolean = listener != null

    @Synchronized
    fun stop() {
        runCatching { cancelSignal?.cancel() }
        cancelSignal = null
        val l = listener
        listener = null
        if (l != null) {
            runCatching { context.getSystemService(LocationManager::class.java)?.removeUpdates(l) }
        }
        thread?.quitSafely()
        thread = null
        lastHostLocation = null
    }

    fun fixJson(spoof: SpoofProfile, hw: HardwareProfile): String {
        val effective = when (hw.locationMode) {
            "off" -> "off"
            "spoof" -> "spoof"
            "host_gps" -> "host_gps"
            else -> if (spoof.lat != null && spoof.lng != null) "spoof" else "host_gps"
        }
        if (effective == "off") {
            return buildJsonObject { put("mode", "off") }.toString()
        }
        val (lat, lng, alt, speed, bearing, acc, timeMs) = if (effective == "spoof") {
            val sLat = spoof.lat ?: 35.6812
            val sLng = spoof.lng ?: 139.7671
            Fix(sLat, sLng, 35.0, 0f, 0f, 5f, System.currentTimeMillis())
        } else {
            val loc = lastHostLocation ?: refreshLastKnownFallback()
            if (loc == null) {
                return buildJsonObject { put("mode", "wait") }.toString()
            }
            Fix(
                lat = loc.latitude,
                lng = loc.longitude,
                alt = if (loc.hasAltitude()) loc.altitude else 35.0,
                speed = if (loc.hasSpeed()) loc.speed else 0f,
                bearing = if (loc.hasBearing()) loc.bearing else 0f,
                acc = if (loc.hasAccuracy()) loc.accuracy else 8f,
                timeMs = loc.time.takeIf { it > 0 } ?: System.currentTimeMillis(),
            )
        }
        val nmea = formatGpgga(lat, lng, alt, timeMs)
        return buildJsonObject {
            put("mode", effective)
            put("lat", lat)
            put("lng", lng)
            put("alt", alt)
            put("speed", speed)
            put("bearing", bearing)
            put("accuracy", acc)
            put("timeMs", timeMs)
            put("nmea", nmea)
        }.toString()
    }

    private data class Fix(
        val lat: Double,
        val lng: Double,
        val alt: Double,
        val speed: Float,
        val bearing: Float,
        val acc: Float,
        val timeMs: Long,
    )

    companion object {
        fun formatGpgga(lat: Double, lng: Double, alt: Double, timeMs: Long): String {
            val fmt = SimpleDateFormat("HHmmss.SS", Locale.ROOT).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val utc = fmt.format(Date(timeMs))
            val latDm = toDegMin(abs(lat), 2)
            val latNs = if (lat >= 0) "N" else "S"
            val lngDm = toDegMin(abs(lng), 3)
            val lngEw = if (lng >= 0) "E" else "W"
            val body = String.format(
                Locale.ROOT,
                "GPGGA,%s,%s,%s,%s,%s,1,08,1.0,%.1f,M,0.0,M,,",
                utc, latDm, latNs, lngDm, lngEw, alt,
            )
            var csum = 0
            for (ch in body) csum = csum xor ch.code
            return String.format(Locale.ROOT, "\$%s*%02X", body, csum and 0xFF)
        }

        private fun toDegMin(deg: Double, degDigits: Int): String {
            val d = deg.toInt()
            val m = (deg - d) * 60.0
            val fmt = if (degDigits == 2) "%02d%07.4f" else "%03d%07.4f"
            return String.format(Locale.ROOT, fmt, d, m)
        }
    }
}
