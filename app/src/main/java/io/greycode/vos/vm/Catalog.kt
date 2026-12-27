package io.greycode.vos.vm

/** Fixed lists from the design (design/README.md §2.3, §2.5), with the systems the engine boots. */
object Catalog {
    /** The engine: Wayondroid's rootless container (tawcroot + userspace binder + gfxstream). */
    const val MODERN = "modern"

    data class Mode(val id: String, val name: String, val sub: String)

    /** Where a ROM comes from: a direct file, Waydroid's two zips, or the user's own file. */
    sealed interface Source {
        data class File(val url: String, val sha256: String, val bytes: Long) : Source
        /** Waydroid's own release layout: a system zip and a vendor zip, each holding one .img. */
        data class Waydroid(val system: File, val vendor: File) : Source {
            val bytes get() = system.bytes + vendor.bytes
        }
        data object Import : Source
    }

    data class Rom(
        val id: String, val engine: String, val name: String, val tag: String, val short: String,
        val sub: String, val size: String, val source: Source, val gms: Boolean = false,
        /** Guest Android API level. Below 33 there is no ANGLE, so the GPU path is off. */
        val sdk: Int = 33,
        /** Extra guest properties (applied on every start through vos.prop). */
        val props: List<String> = emptyList(),
        /** Guest paths removed before boot (bloat), through vos.remove. */
        val remove: List<String> = emptyList(),
        /** Commands run in the guest after it boots (exec). */
        val afterBoot: List<List<String>> = emptyList(),
    )
    data class Preset(val id: String, val name: String, val cores: Int, val ramGb: Int, val fps: Int, val sub: String)
    data class Place(val name: String, val coords: String, val lat: Double?, val lng: Double?)
    data class Region(val code: String, val carrier: String, val mcc: String, val tz: String, val locale: String)

    val modes = listOf(
        Mode(MODERN, "Modern", "Wayondroid engine · Android 10 to 17 · several machines at once"),
    )

    /**
     * Android 16 apps a machine has no use for, deleted from its system before every boot (a no-op
     * once gone): backup, diagnostics, a second gallery, music, calendar,
     * recorder, wallpapers, webcam, wallet, screensaver, the Waydroid updater. Kept: launcher,
     * keyboard, WebView, Settings, Files, Contacts, Clock, Calculator, Glimpse, Jelly, ThemePicker.
     */
    private val A16_SLIM = listOf(
        "/system/system_ext/priv-app/Seedvault", "/system/priv-app/DeviceDiagnostics",
        "/system/system_ext/priv-app/EmergencyInfo",
        "/system/product/app/ApertureLensLauncher", "/system/product/app/Gallery2", "/system/product/app/Twelve",
        "/system/product/app/Etar", "/system/product/app/Recorder", "/system/product/app/Backgrounds",
        "/system/priv-app/DeviceAsWebcam", "/system/system_ext/priv-app/QuickAccessWallet",
        "/system/product/app/PhotoTable", "/system/app/EasterEgg", "/system/priv-app/LiveWallpapersPicker",
        "/system/priv-app/DynamicSystemInstallationService", "/system/system_ext/priv-app/WaydroidUpdater",
        // "Welcome to LineageOS", in place of which a machine has VOS's own set-up
        "/system/system_ext/priv-app/LineageSetupWizard",
    )

    /** The same for Android 10, whose apps have other names and places. */
    private val A10_SLIM = listOf(
        "/system/app/BoringdroidSystemUIApk", "/system/app/NfcNci", "/system/app/OsuLogin", "/system/app/SecureElement",
        "/system/app/SimAppDialog", "/system/app/Terminal", "/system/app/Traceur", "/system/priv-app/WaydroidUpdater",
        "/system/product/app/Email", "/system/product/app/Exchange2", "/system/product/app/GoogleCalendarSyncAdapter",
        "/system/product/app/GoogleContactsSyncAdapter", "/system/product/app/GoogleTTS",
        "/system/product/priv-app/Camera2", "/system/product/priv-app/GoogleOneTimeInitializer",
        "/system/product/priv-app/GooglePartnerSetup", "/system/product/priv-app/GoogleRestore",
        // Waydroid's desktop mode: with this feature every app opens in a small window
        "/system/etc/permissions/android.software.freeform_window_management.xml",
        // Google's own first-start screens, in place of which a machine has VOS's own set-up
        "/system/product/priv-app/SetupWizard",
    )

    /** Google apps that run in the background and are not needed for Play Store and Play Services. */
    private val A16_GOOGLE_SLIM = listOf(
        "/system/product/priv-app/Velvet", "/system/product/app/SpeechServicesByGoogle",
        "/system/product/app/talkback", "/system/product/priv-app/Wellbeing", "/system/product/priv-app/GoogleRestore",
        "/system/product/app/MarkupGoogle_v2", "/system/product/priv-app/AndroidAutoStub",
        "/system/product/app/PrebuiltExchange3Google",
        // Google's first-start wizard, which Android 17 has here
        "/system/system_ext/priv-app/SetupWizard",
    )

    /** Android 13 with Google: its first-start wizard, and restoring from another phone. */
    private val A13_GOOGLE_SLIM = listOf(
        "/system/system_ext/priv-app/SetupWizard", "/system/product/priv-app/GoogleRestore",
    )

    /**
     * The first-start screens are removed, so Android is told that set-up is done; and USB
     * debugging is on: Android 16 only asks to allow a computer over ADB with it.
     */
    private val A16_AFTER_BOOT = listOf(
        listOf("settings", "put", "global", "device_provisioned", "1"),
        listOf("settings", "put", "secure", "user_setup_complete", "1"),
        listOf("settings", "put", "global", "adb_enabled", "1"),
    )

    private const val WAYDROID = "https://sourceforge.net/projects/waydroid/files/images"
    private const val A16 = "https://sourceforge.net/projects/waydroid-atv/files/images"
    private const val A17 = "https://github.com/webOS-ports/waydroid-images/releases/download/lineage-24.2-20261226"

    val roms = listOf(
        Rom(
            "a13gapps", MODERN, "Android 13 + Google", "BETA", "13 GApps",
            "LineageOS 20 · Play Store · 1.2 GB download", "1.2 GB",
            Source.File(
                "https://github.com/yoro1836/wayondroid/releases/download/rom-GAPPS/waydroid-lineage20-gapps.vrom",
                "2c5fed8e18a9c8b5857c12bc4f0b564a7501df1ba02163c7cd052bbe6a48cc57", 1_157_079_790,
            ),
            gms = true,
        ),
        // Built by .github/workflows/build-rom.yml (source: waydroid-arm64-vanilla).
        Rom(
            "a13vanilla", MODERN, "Android 13", "NEW", "13 Light",
            "LineageOS 20 · no Google apps, uses less memory · 746 MB download", "746 MB",
            Source.File("https://github.com/GreyCodeNetwork/VOS/releases/download/rom-vanilla/waydroid-lineage20-vanilla.vrom", "c3472800dad8a91eb57bf001e89b362c3a1854042c9cbe10a40866bf497d1dfa", 745_868_272),
        ),
        // Not yet started by VOS on a phone: tagged TEST until they are. The list and the sums are
        // NestBox's (roms/catalog.json there); the files come from the people who built them.
        Rom(
            "a17gapps", MODERN, "Android 17 + Google", "TEST", "17 GApps",
            "LineageOS 24.2 · Play Store · 64-bit apps only · 1.4 GB download", "1.4 GB",
            Source.Waydroid(
                Source.File("$A17-gapps-r2/lineage-24.2-20261226-r2-GAPPS-waydroid_arm64_only-system.zip", "e4317af98b3706830fd6a1bab253bb561046bfe3c473a001d30624b298ab856f", 1_311_485_888),
                Source.File("$A17/lineage-24.2-20261226-waydroid_arm64_only-vendor.zip", "6cc4eefa77edf787a444075f611e09e9bbb740285ef79840e65db94f27e72210", 96_216_059),
            ),
            gms = true, sdk = 37, remove = A16_SLIM + A16_GOOGLE_SLIM, afterBoot = A16_AFTER_BOOT,
        ),
        Rom(
            "a17lite", MODERN, "Android 17 Lite", "TEST", "17 Lite",
            "LineageOS 24.2 · no Google apps · 64-bit apps only · 1.1 GB download", "1.1 GB",
            Source.Waydroid(
                Source.File("$A17/lineage-24.2-20261226-VANILLA-waydroid_arm64_only-system.zip", "de6f74b8cab8413b741f878a3536f6c7a85d08d61894f8eaccb35b79668ae4c5", 979_363_914),
                Source.File("$A17/lineage-24.2-20261226-waydroid_arm64_only-vendor.zip", "6cc4eefa77edf787a444075f611e09e9bbb740285ef79840e65db94f27e72210", 96_216_059),
            ),
            sdk = 37, remove = A16_SLIM, afterBoot = A16_AFTER_BOOT,
        ),
        Rom(
            "a16gapps", MODERN, "Android 16 + Google", "TEST", "16 GApps",
            "LineageOS 23.2 · Play Store · 1.4 GB download", "1.4 GB",
            Source.Waydroid(
                Source.File("$A16/system/waydroid_arm64/lineage-23.2-20260313-GAPPS-waydroid_arm64-system.zip/download", "d1a408e13f90b4d7c1ca952c542144ee89180c8e2e3ad0fad4a5dc6e2fd19b17", 1_236_307_076),
                Source.File("$A16/vendor/waydroid_arm64/lineage-23.2-20260313-MAINLINE-waydroid_arm64-vendor.zip/download", "8b942dffd8531ccdeccedd64b5dafa6e11074ac44b428b5afcf0aa02d9d11822", 154_046_093),
            ),
            gms = true, sdk = 36, remove = A16_SLIM + A16_GOOGLE_SLIM, afterBoot = A16_AFTER_BOOT,
        ),
        Rom(
            "a16lite", MODERN, "Android 16 Lite", "TEST", "16 Lite",
            "LineageOS 23.2 · no Google apps · 1.1 GB download", "1.1 GB",
            Source.Waydroid(
                Source.File("$A16/system/waydroid_arm64/lineage-23.2-20260313-VANILLA-waydroid_arm64-system.zip/download", "7f6e0c1143f5360251992bf97521b0fdb7381f7cc2d1b326bd93f30ae7f3ddd5", 927_771_924),
                Source.File("$A16/vendor/waydroid_arm64/lineage-23.2-20260313-MAINLINE-waydroid_arm64-vendor.zip/download", "8b942dffd8531ccdeccedd64b5dafa6e11074ac44b428b5afcf0aa02d9d11822", 154_046_093),
            ),
            sdk = 36, remove = A16_SLIM, afterBoot = A16_AFTER_BOOT,
        ),
        Rom(
            "a13gapps64", MODERN, "Android 13 + Google, 64-bit", "TEST", "13 GApps 64",
            "LineageOS 20, September 2026 · Play Store · 64-bit apps only · 1.3 GB download", "1.3 GB",
            Source.Waydroid(
                Source.File("$WAYDROID/system/lineage/waydroid_arm64_only/lineage-20.0-20260927-GAPPS-waydroid_arm64_only-system.zip/download", "29bf7d8b0a795f2b6972acc6bebb3607afc357b8d91a5e95310335bda87a728d", 1_176_311_793),
                Source.File("$WAYDROID/vendor/waydroid_arm64_only/lineage-20.0-20260927-MAINLINE-waydroid_arm64_only-vendor.zip/download", "bd502c53ada5019e0fad3beb6feb248ce45c9ea500870f4725e0d12624baef0a", 77_357_342),
            ),
            gms = true, remove = A13_GOOGLE_SLIM,
        ),
        Rom(
            "a13lite64", MODERN, "Android 13 Lite, 64-bit", "TEST", "13 Lite 64",
            "LineageOS 20, September 2026 · no Google apps · 64-bit apps only · 0.8 GB download", "0.8 GB",
            Source.Waydroid(
                Source.File("$WAYDROID/system/lineage/waydroid_arm64_only/lineage-20.0-20260927-VANILLA-waydroid_arm64_only-system.zip/download", "a7806741ea8ca5be917d0c66b031d97a60abb7a95031ca5b35c40620b6273ccd", 733_009_660),
                Source.File("$WAYDROID/vendor/waydroid_arm64_only/lineage-20.0-20260927-MAINLINE-waydroid_arm64_only-vendor.zip/download", "bd502c53ada5019e0fad3beb6feb248ce45c9ea500870f4725e0d12624baef0a", 77_357_342),
            ),
        ),
        Rom(
            "a10gapps", MODERN, "Android 10 + Google", "TEST", "10 GApps",
            "LineageOS 17.1 · Play Store · for older apps · software rendering, no camera · 1.0 GB download", "1.0 GB",
            Source.Waydroid(
                Source.File("$WAYDROID/system/lineage/waydroid_arm64/lineage-17.1-20220723-GAPPS-waydroid_arm64-system.zip/download", "c8f01418cd6c7bfa3fd0f55a72a2da1225626e79b331f11dad2f0c86e63355f3", 908_680_142),
                Source.File("$WAYDROID/vendor/waydroid_arm64/lineage-17.1-20220723-MAINLINE-waydroid_arm64-vendor.zip/download", "4a40747f9a9a5ecdc7d881cf546232a9a8ff68b90ecd489a90f6d6499175da21", 79_475_718),
            ),
            gms = true, sdk = 29, remove = A10_SLIM,
        ),
        Rom("a13imp", MODERN, "Import ROM", "FILE", "13 Custom", ".vrom file for Wayondroid", "local file", Source.Import),
    )

    val presets = listOf(
        Preset("battery", "Battery", 2, 2, 30, "2 cores · 2 GB cap · 30 fps · pauses when hidden"),
        Preset("balanced", "Balanced", 4, 3, 60, "4 cores · 3 GB cap · 60 fps"),
        Preset("perf", "Performance", 6, 4, 90, "6 cores · 4 GB cap · 90 fps · runs warmer"),
    )

    val resolutions = listOf("720×1600", "900×2000", "1080×2400")

    fun parseResolution(raw: String): Pair<Int, Int>? {
        val parts = raw.trim().split('×', 'x', 'X')
        if (parts.size != 2) return null
        val w = parts[0].trim().toIntOrNull() ?: return null
        val h = parts[1].trim().toIntOrNull() ?: return null
        if (w !in 360..2160 || h !in 640..4096) return null
        return (w and 1.inv()) to (h and 1.inv())
    }

    fun formatResolution(w: Int, h: Int): String {
        val cw = (w.coerceIn(360, 2160) and 1.inv())
        val ch = (h.coerceIn(640, 4096) and 1.inv())
        return "$cw×$ch"
    }

    val places = listOf(
        Place("Real location", "device GPS", null, null),
        Place("Tokyo", "35.6812, 139.7671", 35.6812, 139.7671),
        Place("London", "51.5072, -0.1276", 51.5072, -0.1276),
        Place("New York", "40.7128, -74.0060", 40.7128, -74.0060),
        Place("Dhaka", "23.8103, 90.4125", 23.8103, 90.4125),
    )

    val regions = listOf(
        Region("Off", "Real SIM", "—", "Device", "Device"),
        Region("IN", "Jio 4G", "405 / 872", "Asia/Kolkata", "en-IN"),
        Region("JP", "NTT docomo", "440 / 10", "Asia/Tokyo", "ja-JP"),
        Region("US", "T-Mobile", "310 / 260", "America/New_York", "en-US"),
        Region("GB", "EE", "234 / 30", "Europe/London", "en-GB"),
        Region("BD", "Grameenphone", "470 / 01", "Asia/Dhaka", "bn-BD"),
        Region("Custom", "Custom", "Custom", "Device", "Device"),
    )

    val devices = listOf("Real device", "Xiaomi 14", "Pixel 8", "Galaxy S24")

    /** What a spoofed device reports (ro.product.*). */
    data class Identity(val brand: String, val manufacturer: String, val model: String, val device: String, val product: String)

    fun identity(device: String): Identity? = when (device) {
        "Xiaomi 14" -> Identity("Xiaomi", "Xiaomi", "23127PN0CG", "houji", "houji_global")
        "Pixel 8" -> Identity("google", "Google", "Pixel 8", "shiba", "shiba")
        "Galaxy S24" -> Identity("samsung", "samsung", "SM-S921B", "e1s", "e1sxxx")
        else -> null
    }

    /** MCC+MNC as one number ("440 / 10" -> "44010") and the SIM country for a region. */
    fun numeric(r: Region) = r.mcc.filter { it.isDigit() }
    fun country(r: Region) = r.code.lowercase(java.util.Locale.ROOT)

    /**
     * Copies of the downloads on VOS's GitHub (release "roms", uploaded with
     * scripts/rom/mirror_roms.sh). Used when the original host fails; same SHA-256 checks.
     */
    private const val MIRROR = "https://github.com/GreyCodeNetwork/VOS/releases/download/roms/"
    private val MIRRORS = mapOf(
        "https://github.com/yoro1836/wayondroid/releases/download/rom-GAPPS/waydroid-lineage20-gapps.vrom" to "a13gapps-system.vrom",
    )

    fun mirrorOf(url: String): String? = MIRRORS[url]?.let { MIRROR + it }

    /** Old ROM ids from phase 1–2 builds map onto what exists now. */
    /** Systems that no longer exist (Classic 8.1, the Pixel Experience port) map onto Android 13. */
    fun rom(id: String) = roms.firstOrNull { it.id == id } ?: roms.first()

    fun romsFor(engine: String) = roms.filter { it.engine == engine }
    fun mode(id: String) = modes.firstOrNull { it.id == id } ?: modes.first()
    fun preset(id: String) = presets.firstOrNull { it.id == id } ?: presets[1]
    fun place(name: String) = places.firstOrNull { it.name == name } ?: places.first()
    fun region(code: String) = regions.firstOrNull { it.code == code } ?: regions.first()
}
