package io.greycode.vos.settings

import android.content.Context
import io.greycode.vos.host.DeviceCompat
import io.greycode.vos.host.HostInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** On-screen buttons over the guest display (from Wayondroid). */
@Serializable
enum class NavButtons(val label: String, val description: String) {
    Hidden("Hidden", "No buttons. The back gesture goes back in the guest. Tap with three fingers to minimize."),
    AutoHide("Tap to show", "A small handle at the top. Tap it to show the buttons for a few seconds."),
    Always("Always visible", "The three buttons stay below the guest screen."),
}

/** How the guest screen fits the phone screen. */
@Serializable
enum class ScreenFit(val label: String, val description: String) {
    Fill("Fill the whole screen", "The machine fills the display edge to edge. It stretches if its resolution has another shape."),
    KeepAspect("Keep the machine's shape", "No stretching: black bars appear when the machine's resolution has another shape than your phone."),
}

/** How to minimize or open quick actions from the full-screen guest view. */
@Serializable
enum class MinimizeMode(val label: String, val description: String) {
    Both("Button + Swipe", "Show a draggable quick-menu button AND accept three-finger swipe (best for phones with three-finger screenshots)."),
    Button("Floating button only", "Recommended if your phone uses three-finger swipe for screenshots."),
    Swipe("Three-finger swipe only", "Swipe down from the top (or right from the left edge in landscape)."),
}

/**
 * App-wide settings: VOS defaults and global options.
 * Per-machine options (root, preset, resolution, spoof) stay on each machine.
 */
@Serializable
data class AppSettings(
    val defaultPreset: String = "balanced",
    val keepScreenOn: Boolean = true,
    // Hidden: the guest gets the whole screen (VMOS-style).
    val navButtons: NavButtons = NavButtons.Hidden,
    val screenFit: ScreenFit = ScreenFit.Fill,
    val avoidCutout: Boolean = true,
    /** Exclude left, right and bottom edges so guest gesture navigation doesn't trigger host gestures. */
    val blockHostGestures: Boolean = true,
    /** Forward host physical buttons (volume, mute, media, camera, menu, keyboard) into the active guest. */
    val forwardHardwareKeys: Boolean = true,
    /** How the user minimizes or accesses quick controls inside a running machine. */
    val minimizeMode: MinimizeMode = MinimizeMode.Both,
    /** Floating overlay button shown while a guest machine is running. */
    val hoverButton: Boolean = true,
    /** Draggable performance HUD pill (CPU, RAM, temp, power, net) shown over running guests. */
    val perfHud: Boolean = false,
    /** Global master switch to enable/disable Vector (Xposed) across all Android guest versions. */
    val enableVector: Boolean = true,
    /** Disable the guest Android lock screen / Keyguard and keep the virtual display awake to avoid container lock-screen bugs. */
    val disableGuestLockscreen: Boolean = true,
    /** Check GitHub releases once at app startup (sends no device or user data). */
    val checkUpdates: Boolean = true,
    val guestInternet: Boolean = true,
    /** On by default: software rendering crashes on Snapdragon chips without SVE. */
    val gpuAcceleration: Boolean = true,
    /** Experimental: sets debug.hwui.renderer=skiavk (faster GPU, but A13 libhwui BlobCache can crash). */
    val skiaVulkan: Boolean = false,
    val technicalInfo: Boolean = false,
    /** Copies guest logs and crash reports to /sdcard/VOS/logs when a boot fails. */
    val saveBootLogs: Boolean = true,
    /** Android Go settings, smaller app heaps and fewer cached apps in Modern guests. */
    val lowMemory: Boolean = true,
    /** Simulate both back and front virtual cameras instead of using host device lenses. */
    val simulateBothCameras: Boolean = false,
    /** Default SIM bridge mode applied to machines ("simulated", "host_share", or "off"). */
    val defaultSimMode: String = "simulated",
    /** Default network mode applied to machines ("host_wifi", "sim_wifi", "ethernet", or "mobile"). */
    val defaultNetworkMode: String = "host_wifi",
)

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _settings = MutableStateFlow(
        prefs.getString("app", null)?.let { runCatching { json.decodeFromString(AppSettings.serializer(), it) }.getOrNull() }
            ?: HostInfo(context).let {
                AppSettings(lowMemory = it.ramGb < 10, defaultPreset = DeviceCompat.defaultPreset(it.ramGb, it.cpuCores))
            }
    )
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    fun update(change: (AppSettings) -> AppSettings) {
        val n = change(_settings.value)
        _settings.value = n
        prefs.edit().putString("app", json.encodeToString(AppSettings.serializer(), n)).apply()
    }
}

/**
 * Xiaomi setup steps the phone cannot report (autostart on some builds, Lock in Recents)
 * plus the process limit, which the pairing flow sets after it verifies the change.
 */
class SetupStore(context: Context) {
    private val prefs = context.getSharedPreferences("setup", Context.MODE_PRIVATE)
    private val _done = MutableStateFlow(read())
    val done: StateFlow<Map<String, Boolean>> = _done.asStateFlow()

    private fun read() = KEYS.associateWith { prefs.getBoolean(it, false) }

    /** Re-reads flags written elsewhere (the pairing service). */
    fun refresh() {
        _done.value = read()
    }

    var finished: Boolean
        get() = prefs.getBoolean("finished", false)
        set(v) = prefs.edit().putBoolean("finished", v).apply()

    fun mark(key: String) = markAll(listOf(key))

    fun markAll(keys: List<String> = KEYS) {
        val e = prefs.edit()
        keys.forEach { e.putBoolean(it, true) }
        e.apply()
        _done.value = _done.value + keys.associateWith { true }
    }

    companion object {
        val KEYS = listOf("autostart", "battery", "recents", "popup", "processes")
    }
}
