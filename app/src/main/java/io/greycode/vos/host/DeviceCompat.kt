package io.greycode.vos.host

/**
 * Decisions that differ from phone to phone, kept free of Android classes so they can be unit tested.
 * [HostInfo] reads the raw values.
 */
object DeviceCompat {

    /** The guest's Android 13 libraries are 4 KB aligned: a 16 KB page kernel cannot load them. */
    const val GUEST_PAGE_SIZE = 4096L

    /** Android 12 (API 31) introduced the 32 child process limit; Wireless debugging needs Android 11. */
    const val PROCESS_LIMIT_SDK = 31

    /** Android 14 added "Disable child process restrictions" to Developer options. */
    const val PROCESS_LIMIT_TOGGLE_SDK = 34

    fun hasProcessLimit(sdk: Int) = sdk >= PROCESS_LIMIT_SDK

    /** [prop] reads a system property ("" when unset). OEM system properties win over the manufacturer. */
    fun detectOem(manufacturer: String, brand: String, prop: (String) -> String): HostInfo.Oem {
        fun has(vararg keys: String) = keys.any { prop(it).isNotBlank() }
        if (has("ro.mi.os.version.name", "ro.miui.ui.version.name")) return HostInfo.Oem.Xiaomi
        if (has("ro.build.version.oplusrom", "ro.build.version.oplusrom.display", "ro.build.version.opporom")) {
            return HostInfo.Oem.ColorOS
        }
        val names = listOf(manufacturer.lowercase(), brand.lowercase())
        fun made(vararg n: String) = names.any { it in n }
        return when {
            made("samsung") -> HostInfo.Oem.Samsung
            made("vivo", "iqoo") -> HostInfo.Oem.Vivo
            made("huawei", "honor") -> HostInfo.Oem.Huawei
            made("tecno", "infinix", "itel", "transsion") ||
                names.any { it.startsWith("tecno") || it.startsWith("infinix") || it.startsWith("itel") } -> HostInfo.Oem.Transsion
            made("asus") -> HostInfo.Oem.Asus
            else -> HostInfo.Oem.Other
        }
    }

    /** Why no machine can run on this phone, or null when it can. */
    fun blocker(isArm64: Boolean, pageSize: Long): String? = when {
        !isArm64 -> "Not supported · needs a 64-bit ARM (arm64) phone"
        pageSize > GUEST_PAGE_SIZE ->
            "Not supported with ${pageSize / 1024} KB memory pages · turn off \"Boot with 16KB page size\" in Developer options"
        else -> null
    }

    /**
     * Memory a preset may give the guest. A 3 GB guest on a 4 GB phone makes Android kill VOS,
     * so small phones get about half. An amount the user chose for a machine is not changed.
     */
    fun presetRamCapGb(hostRamGb: Int): Int = when {
        hostRamGb <= 3 -> 1
        hostRamGb <= 4 -> 2
        hostRamGb <= 6 -> 3
        else -> Int.MAX_VALUE
    }

    fun defaultPreset(hostRamGb: Int, cores: Int): String = if (hostRamGb <= 4 || cores <= 4) "battery" else "balanced"

    /** Default guest size in this screen's own shape: 720 wide on phones with little memory, otherwise up to 1080. */
    fun defaultResolution(nativeW: Int, nativeH: Int, hostRamGb: Int): Pair<Int, Int> {
        if (nativeW <= 0 || nativeH <= 0) return if (hostRamGb <= 6) 720 to 1600 else 1080 to 2400
        val short = minOf(nativeW, nativeH)
        val long = maxOf(nativeW, nativeH)
        val w = short.coerceAtMost(if (hostRamGb <= 6) 720 else 1080).coerceAtLeast(360) and 1.inv()
        val h = (w.toLong() * long / short).toInt().coerceIn(640, 4096) and 1.inv()
        return w to h
    }

    /** First boots compile every app: slow phones and software rendering get twice the time. */
    fun bootLimitSeconds(gpu: Boolean, hostRamGb: Int, cores: Int): Int =
        if (!gpu || hostRamGb <= 6 || cores < 8) 1800 else 900

    // ---- Renderer

    /**
     * Software rendering compiles shaders for the CPU core it finds. On Armv9 cores whose SVE the
     * phone maker switched off (many Snapdragon chips) that code uses SVE and crashes. Older
     * (Armv8) cores and phones that do report SVE are fine.
     */
    fun softwareRenderingSafe(cpuInfo: String): Boolean {
        val lines = cpuInfo.lines()
        fun values(key: String) = lines.filter { it.substringBefore(':').trim().equals(key, true) }
            .map { it.substringAfter(':', "").trim().lowercase() }
        val parts = values("CPU implementer").zip(values("CPU part"))
        if (parts.isEmpty()) return false
        val hasSveCore = parts.any { (vendor, part) -> vendor == "0x41" && part in ARMV9_PARTS }
        if (!hasSveCore) return true
        val features = values("Features")
        return features.isNotEmpty() && features.all { "sve" in it.split(' ') }
    }

    private val ARMV9_PARTS = setOf(
        "0xd46", "0xd47", "0xd48", // Cortex-A510, A710, X2
        "0xd4d", "0xd4e", // A715, X3
        "0xd80", "0xd81", "0xd82", // A520, A720, X4
        "0xd85", "0xd87", // X925, A725
        "0xd88", "0xd89", // A520AE, A720AE
    )

    enum class Renderer { Gpu, SoftwareChosen, SoftwareNoVulkan, SoftwareGpuFailed }

    /** Software rendering replaces the GPU only where it can work; otherwise the GPU is still the best try. */
    fun chooseRenderer(wantGpu: Boolean, vulkan11: Boolean, gpuFailedBefore: Boolean, softwareSafe: Boolean): Renderer = when {
        !wantGpu -> Renderer.SoftwareChosen
        !softwareSafe -> Renderer.Gpu
        gpuFailedBefore -> Renderer.SoftwareGpuFailed
        !vulkan11 -> Renderer.SoftwareNoVulkan
        else -> Renderer.Gpu
    }

    /** Boot failures a phone's GPU driver can cause: the GPU server dying, or the guest's UI crash looping or hanging. */
    fun mayBeGpuFailure(message: String): Boolean =
        message.startsWith("The GPU server exited") ||
            message.startsWith("The guest keeps restarting") || message.startsWith("The guest stopped making progress")

    // ---- Multi-GPU family classification (inspired by Droidmony docs/mali.md)

    enum class GpuFamily(val label: String, val note: String) {
        ADRENO("Qualcomm Adreno", "Hardware GPU acceleration with AHB-import & queueSubmit2 shim"),
        MALI_CSF("ARM Mali / Immortalis (CSF)", "Supported via host Vulkan + synchronization2/EXT polyfill"),
        MALI_JM("ARM Mali (Bifrost / Valhall JM)", "Uses host Vulkan; falls back to software rendering if driver rejects export"),
        XCLIPSE("Samsung Xclipse (RDNA)", "Uses host Vulkan + nb_vk compatibility layer; experimental"),
        POWERVR("Imagination PowerVR", "Uses host Vulkan + nb_vk compatibility layer; experimental"),
        SOFTWARE("Software (CPU)", "No hardware GPU detected"),
        UNKNOWN("Other GPU", "Uses host Vulkan with automatic software fallback if boot fails"),
    }

    private val MALI_CSF_RE = Regex("""\b(g710|g610|g715|g615|g720|g620|g725|g625|g925|g1|immortalis)\b""", RegexOption.IGNORE_CASE)

    fun gpuFamily(renderer: String): GpuFamily {
        val r = renderer.trim().lowercase()
        return when {
            r.isEmpty() -> GpuFamily.UNKNOWN
            "adreno" in r -> GpuFamily.ADRENO
            "immortalis" in r || ("mali" in r && MALI_CSF_RE.containsMatchIn(r)) -> GpuFamily.MALI_CSF
            "mali" in r -> GpuFamily.MALI_JM
            "xclipse" in r || "amd" in r -> GpuFamily.XCLIPSE
            "powervr" in r || "imgtec" in r || "rogue" in r -> GpuFamily.POWERVR
            "swiftshader" in r || "llvmpipe" in r -> GpuFamily.SOFTWARE
            else -> GpuFamily.UNKNOWN
        }
    }
}
