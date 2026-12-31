package io.greycode.vos.host

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Build
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.telephony.TelephonyManager
import android.view.Display
import io.greycode.vos.bridge.Spoof
import java.io.File
import kotlin.math.roundToInt

/** The phone VOS runs on, shown in the home host card and setup. */
class HostInfo(private val context: Context) {

    enum class Oem { Xiaomi, ColorOS, Samsung, Vivo, Huawei, Transsion, Asus, Other }

    val oem: Oem = DeviceCompat.detectOem(Build.MANUFACTURER.orEmpty(), Build.BRAND.orEmpty(), { prop(it) })

    /** "OnePlus 12R" / "Redmi Note 14 Pro+" from OEM market name, else the model. */
    val deviceName: String = prop("ro.oplus.market.name")
        .ifBlank { prop("ro.vendor.oplus.market.name") }
        .ifBlank { prop("ro.product.marketname") }
        .ifBlank { Build.MODEL }

    private val oplusVer: Pair<String, String>? = run {
        val disp = prop("ro.build.version.oplusrom.display")
        val raw = prop("ro.build.version.oplusrom").ifBlank { prop("ro.build.version.opporom") }
        val src = disp.ifBlank { raw }
        if (src.isBlank()) return@run null
        val brand = if (disp.contains("OxygenOS", true)) "OxygenOS" else "ColorOS"
        val m = Regex("""(\d+)(?:\.(\d+))?""").find(src) ?: return@run null
        val major = m.groupValues[1]
        val minor = m.groupValues[2].ifEmpty { "0" }
        "$brand $major" to "$brand $major.$minor"
    }

    /** "HyperOS 3" / "ColorOS 17", else "Android 17". */
    val osName: String = prop("ro.mi.os.version.name").let { v ->
        Regex("""OS(\d+)(?:\.(\d+))?""").find(v)?.let { "HyperOS " + it.groupValues[1] }
            ?: oplusVer?.first
            ?: "Android ${Build.VERSION.RELEASE}"
    }

    /** "HyperOS 3.0" / "ColorOS 17.0" for the setup check line. */
    val osVersion: String = prop("ro.mi.os.version.name").let { v ->
        Regex("""OS(\d+\.\d+)""").find(v)?.let { "HyperOS " + it.groupValues[1] }
            ?: oplusVer?.second
            ?: "Android ${Build.VERSION.RELEASE}"
    }

    val socModel: String = (if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "")
        .takeUnless { it.isBlank() || it.equals(Build.UNKNOWN, true) }
        ?: prop("ro.soc.model").ifBlank { prop("ro.board.platform") }.ifBlank { Build.HARDWARE }

    val socName: String = SOC_NAMES[socModel.uppercase()] ?: socModel

    /** The driver's own name, so any Adreno, Mali, Xclipse or PowerVR is shown correctly. */
    val gpu: String by lazy { glRendererName() ?: prop("ro.hardware.egl").ifBlank { "GPU" } }

    /** Vulkan 1.1, which the GPU path builds on. */
    val hasVulkan11: Boolean by lazy {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, 0x401000)
    }

    val softwareRenderingSafe: Boolean by lazy {
        DeviceCompat.softwareRenderingSafe(runCatching { File("/proc/cpuinfo").readText() }.getOrDefault(""))
    }

    val isArm64: Boolean = Build.SUPPORTED_ABIS.contains("arm64-v8a")

    /** Why machines cannot run on this phone, or null. */
    val blocker: String? = DeviceCompat.blocker(
        isArm64, runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(DeviceCompat.GUEST_PAGE_SIZE),
    )

    val cpuCores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    val supportedRefreshRates: List<Int> = runCatching {
        val dm = context.getSystemService(DisplayManager::class.java)
        val d = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        val rates = mutableSetOf<Int>()
        d?.supportedModes?.forEach { mode ->
            val r = mode.refreshRate.roundToInt()
            if (r >= 24) rates += r
        }
        d?.refreshRate?.let {
            val r = it.roundToInt()
            if (r >= 24) rates += r
        }
        rates.sortedDescending()
    }.getOrDefault(emptyList()).ifEmpty { listOf(60) }

    val maxRefreshHz: Int get() = supportedRefreshRates.maxOrNull() ?: 60

    val nativeResolution: String = runCatching {
        val dm = context.getSystemService(DisplayManager::class.java)
        val mode = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.mode ?: return@runCatching "1080×2400"
        val w = (minOf(mode.physicalWidth, mode.physicalHeight) and 1.inv()).coerceIn(360, 2160)
        val h = (maxOf(mode.physicalWidth, mode.physicalHeight) and 1.inv()).coerceIn(640, 4096)
        "$w×$h"
    }.getOrDefault("1080×2400")

    /** What a new machine starts with: this screen's shape, smaller on phones with little memory. */
    val defaultResolution: String by lazy {
        val (w, h) = nativeResolution.split('×').let { it[0].toInt() to it[1].toInt() }
        DeviceCompat.defaultResolution(w, h, ramGb).let { (dw, dh) -> "$dw×$dh" }
    }

    /** Marketing RAM size: 11.1 GiB of usable memory is sold as 12 GB. */
    val ramGb: Int = run {
        val mi = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(mi)
        val gib = mi.totalMem / (1024.0 * 1024 * 1024)
        listOf(2, 3, 4, 6, 8, 12, 16, 24, 32).firstOrNull { it >= gib } ?: gib.toInt()
    }

    data class BatterySnapshot(val level: Int, val tempDeciC: Int, val ac: Boolean, val usb: Boolean, val wireless: Boolean, val status: Int)

    /** Reads current host battery state from the sticky battery broadcast (no permission needed). */
    fun battery(): BatterySnapshot? {
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val rawLevel = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 85)
        val level = ((rawLevel * 100f) / scale).toInt().coerceIn(0, 100)
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 370)
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
        return BatterySnapshot(
            level = level,
            tempDeciC = temp,
            ac = (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0,
            usb = (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0,
            wireless = (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0,
            status = status,
        )
    }

    /** Reads host SIM / network operator name and MCC/MNC when available (no privileged permissions). */
    fun hostSim(): Spoof.SimInfo? = runCatching {
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return@runCatching null
        val op = tm.simOperator.ifBlank { tm.networkOperator }.filter(Char::isDigit)
        if (op.length < 5) return@runCatching null
        val mcc = op.substring(0, 3)
        val mnc = op.substring(3)
        val carrier = tm.simOperatorName.ifBlank { tm.networkOperatorName }.ifBlank { "Carrier" }
        val country = tm.simCountryIso.ifBlank { tm.networkCountryIso }.ifBlank { "in" }.lowercase()
        Spoof.SimInfo(carrier, mcc, mnc, country)
    }.getOrNull()

    /** Battery temperature, the closest phone temperature an app can read. */
    fun tempC(): Int = ((battery()?.tempDeciC ?: 370) / 10.0).toInt()

    private val powerMeter = Telemetry.PowerMeter()

    /** Cached CPU/GPU thermal zones (capped at 10 entries to keep polling cheap). */
    private val thermalZones: List<Pair<Telemetry.SensorKind, File>> by lazy {
        val dirs = File("/sys/class/thermal").listFiles().orEmpty()
        dirs.mapNotNull { dir ->
            val type = runCatching { File(dir, "type").readText().trim() }.getOrNull().orEmpty()
            val kind = Telemetry.sensorKind(type)
            if (kind == Telemetry.SensorKind.NONE) return@mapNotNull null
            val temp = File(dir, "temp")
            val ok = runCatching { temp.readText().trim().isNotEmpty() }.getOrDefault(false)
            if (ok) kind to temp else null
        }.groupBy { it.first }
            .flatMap { (_, list) ->
                val sorted = list.sortedBy { it.second.path }
                val step = (sorted.size + 4) / 5
                sorted.filterIndexed { i, _ -> i % step == 0 }
            }
    }

    /** Hottest mean CPU/GPU SoC temperature (°C), or 0 when thermal zones are inaccessible. */
    fun socTempC(): Int {
        if (thermalZones.isEmpty()) return 0
        val readings = thermalZones.mapNotNull { (kind, file) ->
            val raw = runCatching { file.readText().trim().toLong() }.getOrNull() ?: return@mapNotNull null
            kind to raw
        }
        return Telemetry.chipTempC(readings).toInt()
    }

    /** Estimated device power draw in Watts (`-1f` when charging, `0f` until unit is determined). */
    fun powerWatts(): Float {
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return 0f
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val mv = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        val bm = context.getSystemService(BatteryManager::class.java)
        val current = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
        return powerMeter.update(current, mv, plugged)
    }

    /** Cumulative `(rxBytes, txBytes)` for this app UID (includes guest traffic). */
    fun uidNetBytes(): Pair<Long, Long> {
        val uid = Process.myUid()
        val rx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
        val tx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
        return rx to tx
    }

    companion object {
        /**
         * The real engines need a native arm64 phone. x86_64 emulators also list arm64 (through
         * translation), so only the primary ABI counts; everything else uses the demo engine.
         */
        val realEngines: Boolean = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

        private val SOC_NAMES = mapOf(
            "SDM845" to "Snapdragon 845",
            "SM7635" to "Snapdragon 7s Gen 3",
            "SM8475" to "Snapdragon 8+ Gen 1",
            "SM8550" to "Snapdragon 8 Gen 2",
            "SM8650" to "Snapdragon 8 Gen 3",
            "SM8750" to "Snapdragon 8 Elite",
            "SM8635" to "Snapdragon 8s Gen 3",
            "SM7675" to "Snapdragon 7+ Gen 3",
        )

        @SuppressLint("PrivateApi")
        fun prop(key: String): String = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, key) as String
        }.getOrDefault("")
    }
}
