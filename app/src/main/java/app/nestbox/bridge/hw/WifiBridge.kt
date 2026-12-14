package app.nestbox.bridge.hw

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import app.nestbox.vm.HardwareProfile
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Provides Wi-Fi connection and scan state for NB_CH_WIFI.
 * Supports:
 * - "host_mirror": mirrors host phone's active Wi-Fi SSID/BSSID/RSSI/frequency when available
 * - "simulated": presents a virtual Wi-Fi access point (10.0.2.15 on wlan0)
 * - "off": reports Wi-Fi disabled
 */
class WifiBridge(private val context: Context) {

    fun stateJson(hw: HardwareProfile): String {
        if (hw.wifiMode == "off") {
            return buildJsonObject {
                put("enabled", false)
                put("connected", false)
                put("mode", "off")
            }.toString()
        }
        val mirrored = if (hw.wifiMode == "host_mirror") readHostWifi() else null
        val ssid = mirrored?.ssid ?: hw.wifiSsid
        val bssid = mirrored?.bssid ?: hw.wifiBssid
        val rssi = mirrored?.rssi ?: hw.wifiRssi
        val freq = mirrored?.freqMhz ?: hw.wifiFreqMhz
        val linkSpeed = mirrored?.linkSpeedMbps ?: 433
        return buildJsonObject {
            put("enabled", true)
            put("connected", true)
            put("mode", hw.wifiMode)
            put("iface", "wlan0")
            put("ssid", ssid)
            put("bssid", bssid)
            put("rssi", rssi)
            put("freqMhz", freq)
            put("linkSpeedMbps", linkSpeed)
            put("ip", "10.0.2.15")
            put("gateway", "10.0.2.2")
            put("dns", "8.8.8.8")
        }.toString()
    }

    fun scanJson(hw: HardwareProfile): String {
        if (hw.wifiMode == "off") return """{"aps":[]}"""
        val cur = if (hw.wifiMode == "host_mirror") readHostWifi() else null
        return buildJsonObject {
            put("aps", buildJsonArray {
                add(buildJsonObject {
                    put("ssid", cur?.ssid ?: hw.wifiSsid)
                    put("bssid", cur?.bssid ?: hw.wifiBssid)
                    put("rssi", cur?.rssi ?: hw.wifiRssi)
                    put("freqMhz", cur?.freqMhz ?: hw.wifiFreqMhz)
                    put("security", "WPA2")
                })
                add(buildJsonObject {
                    put("ssid", "NestBox-5G")
                    put("bssid", "02:00:00:57:44:20")
                    put("rssi", -58)
                    put("freqMhz", 5745)
                    put("security", "WPA2")
                })
            })
        }.toString()
    }

    private data class HostWifi(val ssid: String, val bssid: String, val rssi: Int, val freqMhz: Int, val linkSpeedMbps: Int)

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun readHostWifi(): HostWifi? = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
        val net = cm.activeNetwork ?: return@runCatching null
        val caps = cm.getNetworkCapabilities(net) ?: return@runCatching null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@runCatching null

        val info: WifiInfo? = if (Build.VERSION.SDK_INT >= 29 && caps.transportInfo is WifiInfo) {
            caps.transportInfo as WifiInfo
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(WifiManager::class.java)?.connectionInfo
        }
        info ?: return@runCatching null

        val canReadSsid = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val rawSsid = if (canReadSsid) info.ssid.orEmpty().trim('"') else ""
        val ssid = rawSsid.takeIf { it.isNotBlank() && it != "<unknown ssid>" } ?: "Wi-Fi"
        val bssid = info.bssid?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" } ?: "02:00:00:57:44:10"
        HostWifi(
            ssid = ssid,
            bssid = bssid,
            rssi = info.rssi.coerceIn(-100, -20),
            freqMhz = info.frequency.takeIf { it > 2400 } ?: 5180,
            linkSpeedMbps = info.linkSpeed.takeIf { it > 0 } ?: 433,
        )
    }.getOrNull()
}
