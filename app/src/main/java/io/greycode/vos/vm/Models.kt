package io.greycode.vos.vm

import io.greycode.vos.host.DeviceCompat
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class VmStatus { Stopped, Booting, Running, Killed }

@Serializable
data class SpoofProfile(
    val place: String = "Real location",
    val lat: Double? = null,
    val lng: Double? = null,
    val region: String = "Off", // Off | IN | JP | US | GB | BD | Custom
    val device: String = "Real device",
    val joystick: Boolean = false,
    val simulateSim: Boolean = true,
    val customCarrier: String = "Jio 4G",
    val customMcc: String = "405",
    val customMnc: String = "872",
    val customCountry: String = "in",
) {
    /** The pin after it was moved by hand: no longer the city it may have started from. */
    fun movedTo(lat: Double, lng: Double) = copy(place = CUSTOM_PIN, lat = lat, lng = lng)

    companion object {
        const val CUSTOM_PIN = "Custom pin"
    }
}

@Serializable
data class HardwareProfile(
    /** "simulated" | "host_share" | "off" */
    val simMode: String = "simulated",
    val simPhoneNumber: String = "+919876500001",
    val simIccid: String = "8991872000000000001",
    val simImsi: String = "405872000000001",
    val simImei: String = "358240051111110",
    val simNetworkType: String = "LTE",
    val simSignalDbm: Int = -75,
    /** "host_both" | "host_back" | "host_front" | "simulated" | "stream" | "off" */
    val cameraMode: String = "host_both",
    val cameraStreamUri: String = "",
    val cameraWidth: Int = 1280,
    val cameraHeight: Int = 720,
    val cameraFps: Int = 30,
    /** "host_mirror" | "simulated" | "off" */
    val wifiMode: String = "host_mirror",
    /** True when virtual Ethernet (eth0) should be active instead of Wi-Fi; if both are off, mobile data connects. */
    val ethernetEnabled: Boolean = false,
    val wifiSsid: String = "VOS-WiFi",
    val wifiBssid: String = "02:00:00:57:44:10",
    val wifiRssi: Int = -48,
    val wifiFreqMhz: Int = 5180,
    /** "auto" | "host_gps" | "spoof" | "off" */
    val locationMode: String = "auto",
    /** "host" | "simulated" | "off" */
    val sensorMode: String = "host",
    val bluetoothEnabled: Boolean = false,
    val bluetoothName: String = "VOS",
    val clipboardSync: Boolean = true,
    /** Forward notifications from allowlisted guest apps to the host notification shade. */
    val notificationForwarding: Boolean = true,
    /** Guest package names permitted to push notifications to the host system. */
    val notificationAllowedApps: List<String> = emptyList(),
    /** Guest package names synced to the host phone app list via dynamic mini stub APKs. */
    val hostAppDrawerApps: List<String> = emptyList(),
    /** When true, dynamic stub APKs are installed on VM start and uninstalled on VM stop (via ADB). */
    val hostAppDrawerOnlyWhileRunning: Boolean = true,
)

/** Launchable app installed inside a guest VM. */
@Serializable
data class GuestApp(
    val pkg: String,
    val label: String,
    val isSystem: Boolean = false,
)

/** Notification event pushed from a running guest VM's VosBridge service. */
@Serializable
data class GuestNotificationEvent(
    val action: String, // "post" | "remove"
    val key: String,
    val pkg: String,
    val appName: String = "",
    val id: Int = 0,
    val tag: String = "",
    val title: String = "",
    val text: String = "",
    val subText: String = "",
    val whenMs: Long = 0L,
    val ongoing: Boolean = false,
    val iconPng: String? = null,
)

@Serializable
data class Snapshot(
    val name: String,
    @SerialName("when") val time: String,
    val size: String,
    val id: String = "",
)

/** Stored as filesDir/vms/<id>/config.json. */
@Serializable
data class VmConfig(
    val id: String,
    val name: String,
    /** Engine mode: [Catalog.MODERN] (machines from the removed Classic mode are dropped on load). */
    val engine: String = Catalog.MODERN,
    val romId: String,
    /** content:// URI of an imported ROM file (import ROM entries only). */
    val importUri: String? = null,
    val preset: String,
    val res: String,
    /** Optional overrides for [Catalog.preset] CPU, RAM, and refresh rate (`null` = preset, `0` = host max). */
    val cpuCores: Int? = null,
    val ramGb: Int? = null,
    val refreshHz: Int? = null,
    val root: Boolean,
    val xposed: Boolean,
    val gms: Boolean,
    val keepAlive: Boolean,
    val shared: Boolean = true,
    val spoof: SpoofProfile = SpoofProfile(),
    val hardware: HardwareProfile = HardwareProfile(),
    val snapshots: List<Snapshot> = emptyList(),
    /** Last status the app saw. Running here at app start means the machine was alive before. */
    val lastStatus: VmStatus = VmStatus.Stopped,
    /** When a machine the system stopped was last known alive (for "Last state saved N min ago"). */
    val lastSeenMs: Long? = null,
) {
    /** Effective CPU core cap, clamped to at most [maxCores]. */
    fun effectiveCores(maxCores: Int = Int.MAX_VALUE): Int =
        (cpuCores ?: Catalog.preset(preset).cores).coerceIn(1, maxCores.coerceAtLeast(1))

    /** Effective RAM cap in GB, clamped to at most [maxRamGb]. Presets take less on phones with little memory. */
    fun effectiveRamGb(maxRamGb: Int = Int.MAX_VALUE): Int =
        (ramGb ?: minOf(Catalog.preset(preset).ramGb, DeviceCompat.presetRamCapGb(maxRamGb))).coerceIn(1, maxRamGb.coerceAtLeast(1))

    /** Effective refresh rate in Hz (`null` = preset fps, `0` = match host max, `> 0` = custom Hz). */
    fun effectiveRefreshHz(maxHostHz: Int = 240): Int {
        val ceiling = maxHostHz.coerceIn(60, 240)
        return when {
            refreshHz == null -> Catalog.preset(preset).fps
            refreshHz <= 0 -> maxHostHz.coerceIn(24, 240)
            else -> refreshHz.coerceIn(24, ceiling)
        }
    }

    fun refreshLabel(maxHostHz: Int): String = when {
        refreshHz == null -> "${Catalog.preset(preset).fps} fps"
        refreshHz <= 0 -> "${maxHostHz.coerceIn(24, 240)} fps (Max)"
        else -> "${effectiveRefreshHz(maxHostHz)} fps"
    }
}

data class Health(val fps: Int, val tempC: Int, val ramBytes: Long, val throttled: Boolean)
