package io.greycode.vos.bridge.hw

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.system.Os
import androidx.core.content.ContextCompat
import io.greycode.vos.vm.HardwareProfile
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Provides Wi-Fi connection and scan state for NB_CH_WIFI and tawcroot's netemu nl80211 stub.
 * Supports:
 * - "host_mirror": shows real host Wi-Fi scan results and connects ONLY when host is connected to Wi-Fi
 * - "simulated": presents a virtual Wi-Fi access point (10.0.2.15 on wlan0)
 * - "off": reports Wi-Fi disabled
 */
class WifiBridge(private val context: Context) {

    data class WifiApSnapshot(
        val ssid: String,
        val bssid: String,
        val rssi: Int,
        val freqMhz: Int,
        val secured: Boolean,
        val connected: Boolean,
    )

    data class WifiStateSnapshot(
        val enabled: Boolean,
        val connected: Boolean,
        val mode: String,
        val activeSsid: String?,
        val activeBssid: String?,
        val rssi: Int,
        val freqMhz: Int,
        val linkSpeedMbps: Int,
        val aps: List<WifiApSnapshot>,
    )

    private val seq = AtomicInteger(0)
    @Volatile
    private var cachedHostWifi: HostWifi? = null
    @Volatile
    private var cachedWifiNetHandle: Long = -1L
    @Volatile
    private var cachedScans: List<WifiApSnapshot> = emptyList()
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    fun startMonitor() {
        if (wifiCallback != null) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        // Plain NetworkCallback (without FLAG_INCLUDE_LOCATION_INFO) avoids continuous
        // per-RSSI-change OP_FINE_LOCATION attribution in SystemUI while still detecting
        // Wi-Fi connect/switch/disconnect transitions via networkHandle changes.
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (network.networkHandle != cachedWifiNetHandle) {
                    cachedWifiNetHandle = -1L
                    cachedHostWifi = null
                }
            }

            override fun onLost(network: Network) {
                val net = cm.activeNetwork
                val caps = net?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) {
                    cachedWifiNetHandle = -1L
                    cachedHostWifi = null
                }
            }
        }
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        if (runCatching { cm.registerNetworkCallback(req, cb) }.isSuccess) {
            wifiCallback = cb
        }
    }

    fun stopMonitor() {
        val cb = wifiCallback ?: return
        wifiCallback = null
        cachedWifiNetHandle = -1L
        cachedHostWifi = null
        cachedScans = emptyList()
        runCatching { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
    }

    fun snapshot(hw: HardwareProfile, refreshScans: Boolean = true): WifiStateSnapshot {
        return when (hw.wifiMode) {
            "off" -> WifiStateSnapshot(
                enabled = false,
                connected = false,
                mode = "off",
                activeSsid = null,
                activeBssid = null,
                rssi = -127,
                freqMhz = 2412,
                linkSpeedMbps = 0,
                aps = emptyList(),
            )
            "simulated" -> {
                val aps = listOf(
                    WifiApSnapshot(
                        ssid = hw.wifiSsid,
                        bssid = hw.wifiBssid,
                        rssi = hw.wifiRssi.coerceIn(-100, -20),
                        freqMhz = hw.wifiFreqMhz,
                        secured = false,
                        connected = true,
                    ),
                    WifiApSnapshot(
                        ssid = "VOS-5G",
                        bssid = "02:00:00:57:44:20",
                        rssi = -58,
                        freqMhz = 5745,
                        secured = true,
                        connected = false,
                    ),
                )
                WifiStateSnapshot(
                    enabled = true,
                    connected = true,
                    mode = "simulated",
                    activeSsid = hw.wifiSsid,
                    activeBssid = hw.wifiBssid,
                    rssi = hw.wifiRssi.coerceIn(-100, -20),
                    freqMhz = hw.wifiFreqMhz,
                    linkSpeedMbps = 433,
                    aps = aps,
                )
            }
            else -> {
                val cur = readHostWifi()
                val scanned = if (refreshScans) {
                    readHostScanResults().also { cachedScans = it }
                } else {
                    cachedScans
                }
                val combined = ArrayList<WifiApSnapshot>(16)
                if (cur != null) {
                    // Mark host's currently-connected AP open inside the guest bridge so Android can
                    // auto-associate without requiring the router's raw PSK.
                    combined.add(
                        WifiApSnapshot(
                            ssid = cur.ssid,
                            bssid = cur.bssid,
                            rssi = cur.rssi,
                            freqMhz = cur.freqMhz,
                            secured = false,
                            connected = true,
                        ),
                    )
                }
                for (ap in scanned) {
                    if (combined.size >= 16) break
                    if (cur != null && ap.ssid == cur.ssid) continue
                    combined.add(ap)
                }
                WifiStateSnapshot(
                    enabled = true,
                    connected = cur != null,
                    mode = "host_mirror",
                    activeSsid = cur?.ssid,
                    activeBssid = cur?.bssid,
                    rssi = cur?.rssi ?: -127,
                    freqMhz = cur?.freqMhz ?: 5180,
                    linkSpeedMbps = cur?.linkSpeedMbps ?: 0,
                    aps = combined,
                )
            }
        }
    }

    fun stateJson(hw: HardwareProfile): String = stateJson(snapshot(hw))

    fun stateJson(s: WifiStateSnapshot): String {
        if (!s.enabled) {
            return buildJsonObject {
                put("enabled", false)
                put("connected", false)
                put("mode", s.mode)
            }.toString()
        }
        return buildJsonObject {
            put("enabled", true)
            put("connected", s.connected)
            put("mode", s.mode)
            put("iface", "wlan0")
            put("ssid", s.activeSsid.orEmpty())
            put("bssid", s.activeBssid ?: "00:00:00:00:00:00")
            put("rssi", s.rssi)
            put("freqMhz", s.freqMhz)
            put("linkSpeedMbps", s.linkSpeedMbps)
            put("ip", if (s.connected) "10.0.2.15" else "")
            put("gateway", if (s.connected) "10.0.2.2" else "")
            put("dns", "8.8.8.8")
        }.toString()
    }

    fun scanJson(hw: HardwareProfile, refreshScans: Boolean = true): String {
        val s = snapshot(hw, refreshScans = refreshScans)
        if (!s.enabled) return """{"aps":[]}"""
        return buildJsonObject {
            put("aps", buildJsonArray {
                for (ap in s.aps) {
                    add(buildJsonObject {
                        put("ssid", ap.ssid)
                        put("bssid", ap.bssid)
                        put("rssi", ap.rssi)
                        put("freqMhz", ap.freqMhz)
                        put("security", if (ap.secured) "WPA2" else "OPEN")
                        put("connected", ap.connected)
                    })
                }
            })
        }.toString()
    }

    /** Writes <tawcroot>/vos-wifi.dat so tawcroot netemu nl80211 reflects live scan/connection state. */
    fun writeNetemuState(tawcrootDir: File?, hw: HardwareProfile, refreshScans: Boolean = true): WifiStateSnapshot {
        val s = snapshot(hw, refreshScans = refreshScans)
        val dir = tawcrootDir ?: return s
        runCatching {
            dir.mkdirs()
            val maxAps = 16
            val aps = s.aps.take(maxAps)
            val buf = ByteBuffer.allocate(16 + maxAps * 48).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(0x4e425746) // NE_WIFI_MAGIC ("NBWF")
            val modeCode = when (s.mode) {
                "off" -> 0
                "host_mirror" -> 1
                else -> 2
            }.toShort()
            buf.putShort(modeCode)
            buf.putShort(if (s.connected) 1 else 0)
            buf.putInt(aps.size)
            buf.putInt(seq.incrementAndGet())
            for (i in 0 until maxAps) {
                if (i < aps.size) {
                    val ap = aps[i]
                    val mac = parseMac(ap.bssid)
                    val ssidBytes = ap.ssid.toByteArray(Charsets.UTF_8)
                    val len = ssidBytes.size.coerceAtMost(32)
                    val flags = (if (ap.connected) 1 else 0) or (if (ap.secured) 2 else 0)
                    buf.put(mac)
                    buf.put(len.toByte())
                    buf.put(flags.toByte())
                    buf.putInt(ap.freqMhz)
                    buf.putInt(ap.rssi)
                    val padded = ByteArray(32)
                    System.arraycopy(ssidBytes, 0, padded, 0, len)
                    buf.put(padded)
                } else {
                    buf.put(ByteArray(48))
                }
            }
            val tmp = File(dir, "vos-wifi.dat.tmp")
            val dst = File(dir, "vos-wifi.dat")
            tmp.writeBytes(buf.array())
            runCatching { Os.chmod(tmp.path, 0b110_100_100) }
            tmp.renameTo(dst)
        }
        return s
    }

    private fun parseMac(bssid: String): ByteArray {
        val parts = bssid.split(':')
        if (parts.size == 6) {
            val out = ByteArray(6)
            var ok = true
            for (i in 0 until 6) {
                val v = parts[i].toIntOrNull(16)
                if (v == null || v !in 0..255) {
                    ok = false
                    break
                }
                out[i] = v.toByte()
            }
            if (ok) return out
        }
        return byteArrayOf(0x02, 0x00, 0x00, 0x57, 0x44, 0x10)
    }

    private data class HostWifi(val ssid: String, val bssid: String, val rssi: Int, val freqMhz: Int, val linkSpeedMbps: Int)

    private fun validRssi(rssi: Int?): Int = rssi?.takeIf { it in -95..-1 } ?: -50

    private fun extractHostWifi(info: WifiInfo?): HostWifi? {
        info ?: return null
        val canReadSsid = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val rawSsid = if (canReadSsid) info.ssid.orEmpty().trim('"') else ""
        val validSsid = rawSsid.takeIf { it.isNotBlank() && it != "<unknown ssid>" } ?: return null
        val bssid = info.bssid?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" } ?: "02:00:00:57:44:10"
        return HostWifi(
            ssid = validSsid,
            bssid = bssid,
            rssi = validRssi(info.rssi),
            freqMhz = info.frequency.takeIf { it > 2400 } ?: 5180,
            linkSpeedMbps = info.linkSpeed.takeIf { it > 0 } ?: 433,
        )
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun readHostWifi(): HostWifi? = runCatching {
        val wm = context.getSystemService(WifiManager::class.java)
        val cm = context.getSystemService(ConnectivityManager::class.java)
        var wifiConnected = false
        var wifiHandle = -1L

        if (cm != null) {
            val nets = buildList {
                cm.activeNetwork?.let(::add)
                @Suppress("DEPRECATION")
                addAll(cm.allNetworks.toList())
            }.distinct()
            for (net in nets) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    wifiConnected = true
                    wifiHandle = net.networkHandle
                    break
                }
            }
        }

        if (!wifiConnected) {
            cachedWifiNetHandle = -1L
            cachedHostWifi = null
            return@runCatching null
        }

        // Reuse cached SSID/BSSID while on the same host Wi-Fi networkHandle so we do NOT
        // call wm.connectionInfo every 4s (which triggers host OP_FINE_LOCATION indicator).
        if (wifiHandle != -1L && wifiHandle == cachedWifiNetHandle && cachedHostWifi != null) {
            return@runCatching cachedHostWifi
        }

        @Suppress("DEPRECATION")
        val wmInfo = wm?.connectionInfo
        val direct = extractHostWifi(wmInfo)
        val resolved = direct ?: HostWifi(
            ssid = "Host-WiFi",
            bssid = wmInfo?.bssid?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" } ?: "02:00:00:57:44:10",
            rssi = validRssi(wmInfo?.rssi),
            freqMhz = wmInfo?.frequency?.takeIf { it > 2400 } ?: 5180,
            linkSpeedMbps = wmInfo?.linkSpeed?.takeIf { it > 0 } ?: 433,
        )
        if (wifiHandle != -1L) {
            cachedWifiNetHandle = wifiHandle
            cachedHostWifi = resolved
        }
        resolved
    }.getOrNull()

    @SuppressLint("MissingPermission")
    private fun readHostScanResults(): List<WifiApSnapshot> = runCatching {
        val wm = context.getSystemService(WifiManager::class.java) ?: return@runCatching emptyList()
        if (!wm.isWifiEnabled) return@runCatching emptyList()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return@runCatching emptyList()
        }
        @Suppress("DEPRECATION")
        val raw = wm.scanResults ?: return@runCatching emptyList()
        val bestBySsid = LinkedHashMap<String, WifiApSnapshot>()
        for (sr in raw) {
            @Suppress("DEPRECATION")
            val ssid = (if (Build.VERSION.SDK_INT >= 33) sr.wifiSsid?.toString() else sr.SSID)
                .orEmpty()
                .trim('"')
                .trim()
            if (ssid.isBlank() || ssid == "<unknown ssid>" || ssid.toByteArray(Charsets.UTF_8).size > 32) continue
            val bssid = sr.BSSID?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }
                ?: "02:00:00:57:44:%02x".format((ssid.hashCode() and 0xff))
            val caps = sr.capabilities.orEmpty()
            val secured = caps.contains("WPA") || caps.contains("RSN") || caps.contains("SAE") || caps.contains("WEP")
            val ap = WifiApSnapshot(
                ssid = ssid,
                bssid = bssid,
                rssi = sr.level.coerceIn(-100, -25),
                freqMhz = sr.frequency.takeIf { it > 2400 } ?: 2412,
                secured = secured,
                connected = false,
            )
            val prev = bestBySsid[ssid]
            if (prev == null || ap.rssi > prev.rssi) {
                bestBySsid[ssid] = ap
            }
        }
        bestBySsid.values.sortedByDescending { it.rssi }.take(15)
    }.getOrDefault(emptyList())
}
